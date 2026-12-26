package io.internetdata;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.internetdata.internal.ApiException;
import io.internetdata.model.ClientRegistration;
import io.internetdata.model.DeviceAuthorization;
import io.internetdata.model.OauthMetadata;
import io.internetdata.model.TokenResponse;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Sign a person in with OAuth, reached through {@link InternetData#oauth()}.
 *
 * <p>The device flow: a program running on the person's own machine has them approve it in a
 * browser and pick one of their API keys, instead of asking them to paste one. Only a client
 * InternetData registered, such as its CLI, can use it.
 *
 * <p>The authorization code flow, for any other app: one that can take a browser redirect sends the
 * person to {@link #authorizationUrl} with a {@link #createPkce()} pair, then trades the code that
 * comes back with {@link #exchangeAuthorizationCode}. Its client ID is the https URL of a client
 * metadata document it serves, or the ID that {@link #register} returns.
 *
 * <p>No request here carries the client's API key, and none needs one, so a client built without a
 * key works the same. A refusal from the authorization server is an {@link OauthException}; every
 * other failure is the ordinary {@link InternetDataException}.
 */
public final class OauthApi {
    private static final String DEVICE_CODE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final Pattern LOGIN = Pattern.compile("(?i)^(https?://)[^/?#]*@");

    private static final List<String> METADATA_REQUIRED =
            List.of("issuer", "authorization_endpoint", "token_endpoint");
    private static final List<String> DEVICE_REQUIRED =
            List.of("device_code", "user_code", "verification_uri", "expires_in", "interval");
    private static final List<String> TOKEN_REQUIRED = List.of("access_token", "token_type", "expires_in");
    private static final List<String> REGISTER_REQUIRED = List.of("client_id", "client_id_issued_at", "client_name",
            "redirect_uris", "token_endpoint_auth_method");

    // The generated model starts every list empty, which would read a member the server left out
    // as present.
    private static final Map<String, BiConsumer<OauthMetadata, List<String>>> METADATA_LISTS = Map.of(
            OauthMetadata.JSON_PROPERTY_SCOPES_SUPPORTED, OauthMetadata::setScopesSupported,
            OauthMetadata.JSON_PROPERTY_RESPONSE_TYPES_SUPPORTED, OauthMetadata::setResponseTypesSupported,
            OauthMetadata.JSON_PROPERTY_GRANT_TYPES_SUPPORTED, OauthMetadata::setGrantTypesSupported,
            OauthMetadata.JSON_PROPERTY_CODE_CHALLENGE_METHODS_SUPPORTED,
            OauthMetadata::setCodeChallengeMethodsSupported,
            OauthMetadata.JSON_PROPERTY_TOKEN_ENDPOINT_AUTH_METHODS_SUPPORTED,
            OauthMetadata::setTokenEndpointAuthMethodsSupported);
    private static final Map<String, BiConsumer<ClientRegistration, List<String>>> REGISTER_LISTS = Map.of(
            ClientRegistration.JSON_PROPERTY_GRANT_TYPES, ClientRegistration::setGrantTypes,
            ClientRegistration.JSON_PROPERTY_RESPONSE_TYPES, ClientRegistration::setResponseTypes);

    static final Ticker SYSTEM = new Ticker() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }

        @Override
        public void sleep(Duration wait) throws InterruptedException {
            // The nanoseconds too, so a sleep cut to the deadline does not wake short of it.
            Thread.sleep(wait.toMillis(), wait.toNanosPart() % 1_000_000);
        }
    };

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final int retries;
    private final Duration requestTimeout;
    private final Ticker ticker;

    OauthApi(HttpClient http, ObjectMapper mapper, String baseUrl, int retries, Duration requestTimeout,
            Ticker ticker) {
        this.http = http;
        this.mapper = mapper;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.retries = retries;
        this.requestTimeout = requestTimeout;
        this.ticker = ticker;
    }

    public OauthMetadata metadata() {
        return metadata(new OauthOptions());
    }

    /**
     * The authorization server's discovery document. Nothing here needs it first: every call is
     * built on the client's base URL.
     */
    public OauthMetadata metadata(OauthOptions options) {
        Objects.requireNonNull(options, "options");
        HttpRequest request = request("/.well-known/oauth-authorization-server", options).GET().build();
        return Wire.retrying(retries, () -> {
            HttpResponse<byte[]> response = send(request);
            JsonNode wire = answer(response, METADATA_REQUIRED);
            OauthMetadata metadata = read(wire, OauthMetadata.class, response.statusCode());
            METADATA_LISTS.forEach((member, set) -> {
                if (!wire.hasNonNull(member)) {
                    set.accept(metadata, null);
                }
            });
            return metadata;
        });
    }

    public DeviceAuthorization deviceAuthorization(String clientId) {
        return deviceAuthorization(clientId, new DeviceAuthorizationOptions());
    }

    /**
     * Start a device sign-in: show the person {@code user_code} and {@code verification_uri}, then
     * hand the answer to {@link #pollDeviceToken}.
     *
     * <p>It spends nothing, so it is retried like a lookup. The server allows 30 a minute per source
     * address and answers past that with an {@link OauthException} coded {@code slow_down}.
     */
    public DeviceAuthorization deviceAuthorization(String clientId, DeviceAuthorizationOptions options) {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(options, "options");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", clientId);
        putIfGiven(form, "scope", options.scopeOrNull());
        putIfGiven(form, "resource", options.resourceOrNull());
        HttpRequest request = post("/oauth/device_authorization", form, options);
        return Wire.retrying(retries,
                () -> decode(send(request), DeviceAuthorization.class, DEVICE_REQUIRED));
    }

    public TokenResponse exchangeDeviceCode(String clientId, String deviceCode) {
        return exchangeDeviceCode(clientId, deviceCode, new OauthOptions());
    }

    /**
     * Ask once whether the person has approved a device sign-in. Until they do, it throws an
     * {@link OauthException} coded {@code authorization_pending}; {@link #pollDeviceToken} is the
     * loop around it.
     *
     * <p>Never retried: an approved code is spent by the answer carrying the tokens, so a retry after
     * a lost response could only lose them.
     */
    public TokenResponse exchangeDeviceCode(String clientId, String deviceCode, OauthOptions options) {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(deviceCode, "deviceCode");
        Objects.requireNonNull(options, "options");
        return decode(send(post("/oauth/token", deviceCodeForm(clientId, deviceCode), options)),
                TokenResponse.class, TOKEN_REQUIRED);
    }

    public TokenResponse exchangeRefreshToken(String clientId, String refreshToken) {
        return exchangeRefreshToken(clientId, refreshToken, new OauthOptions());
    }

    /**
     * Trade a refresh token for a new pair.
     *
     * <p>The old refresh token is spent whatever happens next, so this is never retried. A refresh
     * names the key the person picked ({@link TokenResponse#getApikeyId()}) but never hands it over
     * again ({@link TokenResponse#getApikey()} is null).
     */
    public TokenResponse exchangeRefreshToken(String clientId, String refreshToken, OauthOptions options) {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(refreshToken, "refreshToken");
        Objects.requireNonNull(options, "options");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        form.put("client_id", clientId);
        return decode(send(post("/oauth/token", form, options)), TokenResponse.class, TOKEN_REQUIRED);
    }

    public TokenResponse exchangeAuthorizationCode(String clientId, String code, String codeVerifier,
            String redirectUri) {
        return exchangeAuthorizationCode(clientId, code, codeVerifier, redirectUri, new OauthOptions());
    }

    /**
     * Trade the code a sign-in's redirect brought back for tokens. {@code codeVerifier} is the PKCE
     * verifier whose challenge went into the authorization URL, and {@code redirectUri} that URL's,
     * exactly.
     *
     * <p>Never retried: the server spends the code on first read, before it checks the verifier, so a
     * retry could only be refused.
     */
    public TokenResponse exchangeAuthorizationCode(String clientId, String code, String codeVerifier,
            String redirectUri, OauthOptions options) {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(codeVerifier, "codeVerifier");
        Objects.requireNonNull(redirectUri, "redirectUri");
        Objects.requireNonNull(options, "options");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        form.put("client_id", clientId);
        form.put("code_verifier", codeVerifier);
        return decode(send(post("/oauth/token", form, options)), TokenResponse.class, TOKEN_REQUIRED);
    }

    public String authorizationUrl(String clientId, String redirectUri, String codeChallenge) {
        return authorizationUrl(clientId, redirectUri, codeChallenge, new AuthorizationUrlOptions());
    }

    /**
     * The URL to open in the person's browser for the authorization code flow. Makes no request. Once
     * they decide, the server redirects to {@code redirectUri} with a {@code code} for
     * {@link #exchangeAuthorizationCode} (and the {@code state}, when one was given), or with an
     * {@code error}.
     *
     * <p>Every value is percent-encoded over UTF-8 with only A-Z a-z 0-9 - . _ ~ left literal, so a
     * space is %20 and never +. A user and password in the base URL are left out.
     *
     * @throws IllegalArgumentException for a required value that is empty, or not valid UTF-16
     */
    public String authorizationUrl(String clientId, String redirectUri, String codeChallenge,
            AuthorizationUrlOptions options) {
        Objects.requireNonNull(options, "options");
        Map<String, String> params = new LinkedHashMap<>();
        params.put("response_type", "code");
        params.put("client_id", required("clientId", clientId));
        params.put("redirect_uri", required("redirectUri", redirectUri));
        params.put("code_challenge", required("codeChallenge", codeChallenge));
        params.put("code_challenge_method", "S256");
        putIfGiven(params, "scope", options.scopeOrNull());
        putIfGiven(params, "state", options.stateOrNull());
        putIfGiven(params, "resource", options.resourceOrNull());
        StringJoiner query = new StringJoiner("&");
        params.forEach((name, value) -> query.add(name + "=" + percentEncode(name, value)));
        // A login in the base URL is this program's, never for a link a browser opens.
        return LOGIN.matcher(baseUrl).replaceFirst("$1") + "/oauth/authorize?" + query;
    }

    /** A fresh PKCE pair for one sign-in, from 32 bytes of {@link SecureRandom}. */
    public Pkce createPkce() {
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String verifier = BASE64URL.encodeToString(raw);
        return new Pkce(verifier, pkceChallenge(verifier), "S256");
    }

    /** The {@code S256} challenge for a PKCE verifier: its SHA-256, as unpadded base64url. */
    public String pkceChallenge(String verifier) {
        Objects.requireNonNull(verifier, "verifier");
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return BASE64URL.encodeToString(sha256.digest(verifier.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("this Java platform has no SHA-256", e);
        }
    }

    public ClientRegistration register(List<String> redirectUris) {
        return register(redirectUris, new RegisterOptions());
    }

    /**
     * Register a client for the authorization code flow, for an app that cannot serve a Client ID
     * Metadata Document, and get its {@code client_id}.
     *
     * <p>Each redirect URI must be https on a public host name, or http on a loopback address, which
     * then matches on any port; the server refuses any other with an {@link OauthException} coded
     * {@code invalid_redirect_uri}. Nothing is kept until a person approves the client, so
     * registering again costs nothing, and this is retried like a lookup.
     *
     * @throws IllegalArgumentException for no redirect URI, or one that is empty or not valid UTF-16
     */
    public ClientRegistration register(List<String> redirectUris, RegisterOptions options) {
        Objects.requireNonNull(redirectUris, "redirectUris");
        Objects.requireNonNull(options, "options");
        if (redirectUris.isEmpty()) {
            throw new IllegalArgumentException("redirectUris must list at least one URI");
        }
        ObjectNode body = mapper.createObjectNode();
        ArrayNode uris = body.putArray("redirect_uris");
        for (int i = 0; i < redirectUris.size(); i++) {
            String name = "redirectUris[" + i + "]";
            uris.add(utf8(name, required(name, redirectUris.get(i))));
        }
        String clientName = options.clientNameOrNull();
        if (clientName != null && !clientName.isEmpty()) {
            body.put("client_name", utf8("clientName", clientName));
        }
        HttpRequest request = request("/oauth/register", options)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        return Wire.retrying(retries, () -> {
            HttpResponse<byte[]> response = send(request);
            JsonNode wire = answer(response, REGISTER_REQUIRED);
            ClientRegistration registration = read(wire, ClientRegistration.class, response.statusCode());
            REGISTER_LISTS.forEach((member, set) -> {
                if (!wire.hasNonNull(member)) {
                    set.accept(registration, null);
                }
            });
            return registration;
        });
    }

    public void revoke(String clientId, String token) {
        revoke(clientId, token, new OauthOptions());
    }

    /**
     * End a token. A refresh token ends the whole sign-in and every token it issued, which is how a
     * program signs the machine out; an access token ends only itself. The server answers the same
     * for any token, known or not.
     */
    public void revoke(String clientId, String token, OauthOptions options) {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(options, "options");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("token", token);
        form.put("client_id", clientId);
        HttpRequest request = post("/oauth/revoke", form, options);
        Wire.retrying(retries, () -> {
            succeeded(send(request));
            return null;
        });
    }

    public TokenResponse pollDeviceToken(String clientId, DeviceAuthorization device) {
        return pollDeviceToken(clientId, device, new OauthOptions());
    }

    /**
     * Wait for the person to approve a device sign-in, and return its tokens.
     *
     * <p>Waits {@code device.interval} seconds (5 when that is below 1) before EVERY request, the
     * first included, and 5 more for the rest of the call each time the server answers
     * {@code slow_down}; a wait that would end past {@code device.expires_in} ends at it instead.
     * Ends at the first answer that is neither that nor {@code authorization_pending}: a denial
     * throws {@link OauthAccessDeniedException}, a code that ran out
     * {@link OauthExpiredTokenException} - as does outliving {@code device.expires_in}, counted from
     * this call, with no status - and any other failure throws as it came. Calling it again with the
     * same device authorization is safe until the code expires.
     *
     * <p>Interrupting the calling thread stops the wait and any request in flight, and throws a
     * {@link ErrorKind#NETWORK} failure with the thread's interrupt flag restored.
     *
     * @param options its request timeout bounds each request, never the poll as a whole.
     */
    public TokenResponse pollDeviceToken(String clientId, DeviceAuthorization device, OauthOptions options) {
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(options, "options");
        String deviceCode = Objects.requireNonNull(device.getDeviceCode(), "device.device_code");
        Integer expiresIn = Objects.requireNonNull(device.getExpiresIn(), "device.expires_in");
        long lifetime = TimeUnit.SECONDS.toNanos(expiresIn);
        long interval = device.getInterval() != null && device.getInterval() >= 1 ? device.getInterval() : 5;
        HttpRequest request = post("/oauth/token", deviceCodeForm(clientId, deviceCode), options);
        long started = ticker.nanoTime();
        while (true) {
            // No sleep runs past the deadline: an interval that would end after it sleeps only until
            // it, and the local expiry follows with no request sent. Slept in full, an interval of
            // 2147483647 held a call whose code expired in 2 s (measured 2026-10-01).
            long left = lifetime - (ticker.nanoTime() - started);
            long wait = TimeUnit.SECONDS.toNanos(interval);
            boolean toDeadline = left <= wait;
            pause(toDeadline ? Math.max(left, 0) : wait);
            // A wait that ran to the deadline ends the poll without reading the clock again: a timer
            // that wakes before the clock has moved its delay would otherwise ask once more at it.
            if (toDeadline || ticker.nanoTime() - started >= lifetime) {
                throw new OauthExpiredTokenException(null, null);
            }
            try {
                return decode(send(request), TokenResponse.class, TOKEN_REQUIRED);
            } catch (OauthException e) {
                // RFC 8628: slow_down widens the interval for every later request, not just the next.
                if ("slow_down".equals(e.errorCode())) {
                    interval += 5;
                } else if (!"authorization_pending".equals(e.errorCode())) {
                    throw e;
                }
            }
        }
    }

    /** The same calls on another clock, so a test can take both the sleep and the time. */
    OauthApi ticking(Ticker other) {
        return new OauthApi(http, mapper, baseUrl, retries, requestTimeout, other);
    }

    private static Map<String, String> deviceCodeForm(String clientId, String deviceCode) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", DEVICE_CODE_GRANT);
        form.put("device_code", deviceCode);
        form.put("client_id", clientId);
        return form;
    }

    private static String required(String name, String value) {
        Objects.requireNonNull(value, name);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return value;
    }

    // URLEncoder sends a space as + and leaves * literal, and a lone surrogate would go out as ?, so
    // the encoding is spelled out.
    static String percentEncode(String name, String value) {
        ByteBuffer bytes = utf8Bytes(name, value);
        StringBuilder out = new StringBuilder();
        while (bytes.hasRemaining()) {
            int b = bytes.get() & 0xff;
            if ((b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')
                    || b == '-' || b == '.' || b == '_' || b == '~') {
                out.append((char) b);
            } else {
                out.append('%').append(HEX[b >> 4]).append(HEX[b & 0xf]);
            }
        }
        return out.toString();
    }

    private static String utf8(String name, String value) {
        utf8Bytes(name, value);
        return value;
    }

    // The encoder REPORTS malformed input, where String.getBytes would send a lone surrogate as ?.
    private static ByteBuffer utf8Bytes(String name, String value) {
        try {
            return StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(name + " is not valid UTF-16, so it has no UTF-8", e);
        }
    }

    private static void putIfGiven(Map<String, String> form, String name, String value) {
        if (value != null && !value.isEmpty()) {
            form.put(name, value);
        }
    }

    // Built by hand rather than through the generated AuthorizationWireApi, which would put the API
    // key on the request through the client's interceptor.
    private HttpRequest.Builder request(String path, OauthOptions options) {
        Duration perCall = options.requestTimeoutOrNull();
        return HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(perCall != null ? perCall : requestTimeout)
                .header("Accept", "application/json");
    }

    // URLEncoder sends a + in a value as %2B, which the server must read back as a +.
    private HttpRequest post(String path, Map<String, String> form, OauthOptions options) {
        StringJoiner body = new StringJoiner("&");
        form.forEach((name, value) -> body.add(
                name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8)));
        return request(path, options)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
    }

    private HttpResponse<byte[]> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new InternetDataException(ErrorKind.NETWORK,
                    e.getMessage() != null ? e.getMessage() : "request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InternetDataException(ErrorKind.NETWORK, "interrupted during a request", e);
        }
    }

    private void pause(long nanos) {
        try {
            ticker.sleep(Duration.ofNanos(nanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InternetDataException(ErrorKind.NETWORK, "interrupted while waiting to poll", e);
        }
    }

    // Only a 4xx whose body is a JSON object with a STRING error is an OAuth refusal. Every 5xx,
    // whatever it says, is the server failing, and is retried wherever the operation retries.
    private void succeeded(HttpResponse<byte[]> response) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return;
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        JsonNode wire = status >= 400 && status < 500 ? parse(body) : null;
        if (wire != null && wire.isObject() && wire.path("error").isTextual()) {
            JsonNode description = wire.path("error_description");
            throw OauthException.of(wire.get("error").asText(),
                    description.isTextual() ? description.asText() : null, status);
        }
        throw Wire.translate(new ApiException(status, "request failed", response.headers(), body));
    }

    private <T> T decode(HttpResponse<byte[]> response, Class<T> type, List<String> required) {
        return read(answer(response, required), type, response.statusCode());
    }

    // A 2xx that is not the documented shape is the server failing, as an unreadable lookup is, and
    // never an OAuth refusal.
    private JsonNode answer(HttpResponse<byte[]> response, List<String> required) {
        succeeded(response);
        JsonNode wire = parse(new String(response.body(), StandardCharsets.UTF_8));
        if (wire == null || !wire.isObject()) {
            throw malformed("the answer was not a JSON object", response.statusCode(), null);
        }
        for (String member : required) {
            if (!wire.hasNonNull(member)) {
                throw malformed("the answer carried no " + member, response.statusCode(), null);
            }
        }
        return wire;
    }

    private <T> T read(JsonNode wire, Class<T> type, int status) {
        try {
            return mapper.treeToValue(wire, type);
        } catch (JsonProcessingException e) {
            throw malformed("the answer could not be read: " + e.getOriginalMessage(), status, e);
        }
    }

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static InternetDataException malformed(String message, int status, Throwable cause) {
        return new InternetDataException(ErrorKind.SERVER_ERROR, message, status, null, cause);
    }

    /** The clock and the sleep a poll runs on. */
    interface Ticker {
        long nanoTime();

        void sleep(Duration wait) throws InterruptedException;
    }
}
