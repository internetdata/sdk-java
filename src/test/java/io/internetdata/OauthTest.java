package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.internetdata.OauthStub.Answer;
import io.internetdata.OauthStub.Sent;
import io.internetdata.internal.ApiClient;
import io.internetdata.model.ClientRegistration;
import io.internetdata.model.DeviceAuthorization;
import io.internetdata.model.OauthMetadata;
import io.internetdata.model.TokenResponse;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

/**
 * The {@code oauth} accessor against the corpus's {@code oauth} vectors, plus what the corpus cannot
 * say: timeouts, interruption, and a 2xx that is not the documented shape, and the authorization
 * code flow's vectors under {@code oauth.deferred}.
 */
class OauthTest {
    private static final ObjectMapper MAPPER = ApiClient.createDefaultObjectMapper();
    private static final String CLIENT_ID = "sdk-java-test";
    // Longer than any poll here takes on the fake clock, short enough that a loop fails the test.
    private static final Duration OUTSIDE = Duration.ofSeconds(10);
    private static final Map<String, Class<?>> TYPES = Map.of(
            "oauth", OauthException.class,
            "accessDenied", OauthAccessDeniedException.class,
            "expiredToken", OauthExpiredTokenException.class,
            "client", InternetDataException.class);

    private static JsonNode oauth;

    @BeforeAll
    static void loadCorpus() throws IOException {
        oauth = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile()).get("oauth");
    }

    @Test
    void everyOperationRequestsItsEndpoint() {
        JsonNode endpoints = oauth.get("endpoints");
        OauthStub http = OauthStub.answering(success("metadata"));
        // One trailing slash on the base URL is dropped, not doubled into the path.
        clientOn(http).baseUrl("http://oauth.test/").build().oauth().metadata();
        assertEndpoint(endpoints.get("metadata"), only(http), "metadata");

        for (JsonNode c : concat(oauth.get("forms").get("cases"), oauth.get("deferred").get("forms"))) {
            String name = c.get("name").asText();
            OauthStub each = OauthStub.answering(success(c.get("operation").asText()));
            invoke(clientOn(each).baseUrl("http://oauth.test/").build().oauth(), c.get("operation").asText(),
                    c.get("args"));
            assertEndpoint(endpoints.get(c.get("endpoint").asText()), only(each), name);
        }
    }

    // Every case runs on a client with NO key, which is what a device sign-in starts from.
    @Test
    void everyFormCarriesExactlyItsFields() {
        JsonNode forms = oauth.get("forms");
        for (JsonNode c : concat(forms.get("cases"), oauth.get("deferred").get("forms"))) {
            String name = c.get("name").asText();
            OauthStub http = OauthStub.answering(success(c.get("operation").asText()));
            invoke(clientOn(http).build().oauth(), c.get("operation").asText(), c.get("args"));
            Sent sent = only(http);
            assertTrue(sent.headers().firstValue("content-type").orElse("")
                    .startsWith(forms.get("contentType").asText()), name + ": content type");
            Map<String, String> want = new HashMap<>();
            c.get("fields").fields().forEachRemaining(f -> want.put(f.getKey(), f.getValue().asText()));
            assertEquals(want, OauthStub.formFields(sent.body()), name + ": fields");
        }
    }

    @Test
    void anOptionLeftEmptyIsLeftOut() {
        OauthStub http = OauthStub.answering(success("deviceAuthorization"));
        InternetData client = clientOn(http).build();
        client.oauth().deviceAuthorization(CLIENT_ID,
                new DeviceAuthorizationOptions().scope("").resource(""));
        assertEquals(Map.of("client_id", CLIENT_ID), OauthStub.formFields(only(http).body()));
    }

    @Test
    void noOauthRequestCarriesTheApiKey() {
        JsonNode rule = oauth.get("noCredential");
        String key = rule.get("apiKey").asText();
        OauthStub http = OauthStub.answering(success("metadata"), success("deviceAuthorization"),
                success("exchangeDeviceCode"), success("exchangeRefreshToken"),
                success("exchangeAuthorizationCode"), success("revoke"),
                success("exchangeDeviceCode"), Answer.of(200, "{\"databases\": []}"));
        InternetData client = clientOn(http).apiKey(key).build();
        OauthApi api = client.oauth().ticking(new FakeTicker());
        api.metadata();
        api.deviceAuthorization(CLIENT_ID, new DeviceAuthorizationOptions().scope("account.read"));
        api.exchangeDeviceCode(CLIENT_ID, "mo_dc_nokey");
        api.exchangeRefreshToken(CLIENT_ID, "mo_rt_nokey");
        api.exchangeAuthorizationCode(CLIENT_ID, "mo_ac_nokey", "v".repeat(43), "http://127.0.0.1/cb");
        api.revoke(CLIENT_ID, "mo_rt_nokey");
        assertTimeoutPreemptively(OUTSIDE, () -> api.pollDeviceToken(CLIENT_ID, device(1, 900)));
        // The same client does send the key where it belongs, so the checks below are not vacuous.
        client.database().list();

        assertEquals(8, http.sent.size());
        List<Sent> oauthRequests = http.sent.subList(0, 7);
        assertFalse(api.authorizationUrl(CLIENT_ID, "http://127.0.0.1/cb", "c".repeat(43)).contains(key),
                "the authorization URL carried the API key");
        for (Sent sent : oauthRequests) {
            String where = sent.method() + " " + sent.uri();
            for (JsonNode header : rule.get("forbiddenHeaders")) {
                assertTrue(sent.headers().firstValue(header.asText()).isEmpty(), where + " carried " + header);
            }
            for (String query : queryKeys(sent)) {
                for (JsonNode forbidden : rule.get("forbiddenQuery")) {
                    assertFalse(query.equalsIgnoreCase(forbidden.asText()), where + " carried ?" + query);
                }
            }
            assertFalse(sent.uri().toString().contains(key), where + ": the key is in the URL");
            sent.headers().map().forEach((name, values) -> values.forEach(
                    value -> assertFalse(value.contains(key), where + ": the key is in " + name)));
            assertFalse(sent.body() != null && sent.body().contains(key), where + ": the key is in the body");
        }
        assertEquals(Optional.of("Bearer " + key), http.sent.get(7).headers().firstValue("authorization"));
    }

    @Test
    void aServedAnswerKeepsAbsentMembersAbsent() {
        JsonNode responses = oauth.get("responses");
        for (JsonNode c : responses.get("metadata")) {
            OauthStub http = OauthStub.answering(answer(c));
            InternetData client = clientOn(http).build();
            OauthMetadata got = client.oauth().metadata();
            assertMembers(c, wire -> metadataMember(got, wire));
        }
        for (JsonNode c : responses.get("deviceAuthorization")) {
            OauthStub http = OauthStub.answering(answer(c));
            InternetData client = clientOn(http).build();
            DeviceAuthorization got = client.oauth().deviceAuthorization(CLIENT_ID);
            assertMembers(c, wire -> deviceMember(got, wire));
        }
        for (JsonNode c : responses.get("token")) {
            OauthStub http = OauthStub.answering(answer(c));
            InternetData client = clientOn(http).build();
            TokenResponse got = client.oauth().exchangeDeviceCode(CLIENT_ID, "mo_dc_decode");
            assertMembers(c, wire -> tokenMember(got, wire));
        }
        for (JsonNode c : responses.get("revoke")) {
            OauthStub http = OauthStub.answering(answer(c));
            clientOn(http).build().oauth().revoke(CLIENT_ID, "mo_rt_decode");
            assertEquals(1, http.sent.size(), c.get("name").asText());
        }
    }

    // A logged token answer must hold neither token nor the API key.
    @Test
    void printingATokenResponseShowsNoTokenAndNoApiKey() {
        OauthStub http = OauthStub.answering(Answer.of(200, "{\"access_token\": \"mo_at_printed\", "
                + "\"token_type\": \"Bearer\", \"expires_in\": 3600, \"refresh_token\": \"mo_rt_printed\", "
                + "\"scope\": \"apikeys.use\", \"mslm:apikey_id\": \"k1\", \"mslm:apikey\": \"mk_printed\"}"),
                Answer.of(200, "{\"access_token\": \"mo_at_2\", \"token_type\": \"Bearer\", \"expires_in\": 3600}"));
        try (InternetData client = clientOn(http).build()) {
            TokenResponse token = client.oauth().exchangeDeviceCode(CLIENT_ID, "mo_dc_print");

            String printed = token.toString();
            assertFalse(printed.contains("printed"), printed);
            assertTrue(printed.contains("accessToken: [hidden]") && printed.contains("refreshToken: [hidden]")
                    && printed.contains("apikey: [hidden]"), printed);
            assertTrue(printed.contains("scope: apikeys.use") && printed.contains("apikeyId: k1"), printed);
            assertEquals("mk_printed", token.getApikey(), "the value is still read");
            // One the answer left out reads as absent, not as hidden.
            assertTrue(client.oauth().exchangeRefreshToken(CLIENT_ID, "mo_rt_print").toString()
                    .contains("apikey: null"));
        }
    }

    // Whoever holds the device code collects the tokens once the person approves.
    @Test
    void printingADeviceAuthorizationShowsNoDeviceCode() {
        DeviceAuthorization device = new DeviceAuthorization().deviceCode("mo_dc_printed").userCode("BCDF-GHJK");

        String printed = device.toString();
        assertFalse(printed.contains("printed"), printed);
        assertTrue(printed.contains("deviceCode: [hidden]") && printed.contains("userCode: BCDF-GHJK"), printed);
        assertEquals("mo_dc_printed", device.getDeviceCode(), "the value is still read");
    }

    // The generated model starts a list empty; a list the server left out must still read as absent.
    @Test
    void aMetadataListTheServerLeftOutIsAbsentNotEmpty() {
        OauthStub http = OauthStub.answering(Answer.of(200, "{\"issuer\": \"https://internetdata.io\", "
                + "\"authorization_endpoint\": \"https://internetdata.io/oauth/authorize\", "
                + "\"token_endpoint\": \"https://internetdata.io/oauth/token\"}"));
        InternetData client = clientOn(http).build();
        OauthMetadata got = client.oauth().metadata();
        for (String wire : List.of("device_authorization_endpoint", "revocation_endpoint",
                "scopes_supported", "response_types_supported", "grant_types_supported",
                "code_challenge_methods_supported", "token_endpoint_auth_methods_supported",
                "authorization_response_iss_parameter_supported", "service_documentation")) {
            assertNull(metadataMember(got, wire), wire + " must be absent");
        }
    }

    @Test
    void aRefusalIsAnOauthErrorOnlyWhenA4xxNamesOne() {
        for (JsonNode c : oauth.get("errors").get("cases")) {
            String name = c.get("name").asText();
            OauthStub http = OauthStub.answering(answer(c));
            InternetData client = clientOn(http).build();
            InternetDataException e = assertThrows(InternetDataException.class,
                    () -> client.oauth().exchangeDeviceCode(CLIENT_ID, "mo_dc_errors"), name);
            JsonNode expect = c.get("expect");
            assertError(name, expect.get("type").asText(), expect, e);
        }
    }

    @Test
    void onlyTheOperationsThatSpendNothingAreRetried() {
        for (JsonNode c : concat(oauth.get("retries").get("cases"), oauth.get("deferred").get("retries"))) {
            String name = c.get("name").asText();
            JsonNode expect = c.get("expect");
            OauthStub http = OauthStub.answering(answers(c.get("responses")));
            InternetDataException failure = null;
            InternetData client = clientOn(http).build();
            try {
                invoke(client.oauth(), c.get("operation").asText(), c.get("args"));
            } catch (InternetDataException e) {
                failure = e;
            }
            // First, so a retry is reported as one rather than as whatever the extra request drew.
            assertEquals(expect.get("requests").asInt(), http.sent.size(), name + ": requests");
            String outcome = expect.get("outcome").asText();
            if (outcome.equals("ok")) {
                assertNull(failure, name + ": " + failure);
            } else {
                assertError(name, outcome, expect, assertInstanceOf(InternetDataException.class, failure, name));
            }
        }
    }

    @Test
    void thePollWaitsWidensAndEndsAsTheCorpusSays() throws JsonProcessingException {
        for (JsonNode c : oauth.get("poll").get("cases")) {
            String name = c.get("name").asText();
            JsonNode expect = c.get("expect");
            DeviceAuthorization device = MAPPER.treeToValue(c.get("device"), DeviceAuthorization.class);
            OauthStub http = OauthStub.answering(answers(c.get("responses")));
            FakeTicker ticker = new FakeTicker();
            OauthApi api = clientOn(http).build().oauth().ticking(ticker);
            Object ended = assertTimeoutPreemptively(OUTSIDE, () -> {
                try {
                    return api.pollDeviceToken(c.get("clientId").asText(), device);
                } catch (InternetDataException e) {
                    return e;
                }
            }, name + ": the poll never ended");

            String outcome = expect.get("outcome").asText();
            if (outcome.equals("token")) {
                TokenResponse token = assertInstanceOf(TokenResponse.class, ended, name);
                if (expect.has("token")) {
                    expect.get("token").fields().forEachRemaining(
                            f -> assertEquals(value(f.getValue()), tokenMember(token, f.getKey()), name));
                }
            } else {
                assertError(name, outcome, expect, assertInstanceOf(InternetDataException.class, ended, name));
            }
            assertEquals(expect.get("requests").asInt(), http.sent.size(), name + ": requests");
            Map<String, String> form = Map.of("grant_type", "urn:ietf:params:oauth:grant-type:device_code",
                    "device_code", device.getDeviceCode(), "client_id", c.get("clientId").asText());
            for (Sent sent : http.sent) {
                assertEquals("/oauth/token", sent.uri().getPath(), name);
                assertEquals(form, OauthStub.formFields(sent.body()), name);
            }
            List<Long> waits = new ArrayList<>();
            expect.get("waits").forEach(w -> waits.add(w.asLong()));
            assertEquals(waits, ticker.waits, name + ": waits, in seconds");
        }
    }

    // On the real clock: the first wait is 5 s, so a poll that ignored the interrupt would still be
    // sleeping at the assertion.
    @Test
    void interruptingAPollEndsItAtOnceAsANetworkFailure() throws InterruptedException {
        OauthStub http = OauthStub.answering(Answer.of(400, "{\"error\": \"authorization_pending\"}"));
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean flagRestored = new AtomicBoolean();
        CountDownLatch ended = new CountDownLatch(1);
        InternetData client = clientOn(http).build();
        Thread poller = new Thread(() -> {
            try {
                client.oauth().pollDeviceToken(CLIENT_ID, device(5, 900));
            } catch (Throwable e) {
                thrown.set(e);
                flagRestored.set(Thread.currentThread().isInterrupted());
            } finally {
                ended.countDown();
            }
        }, "poller");
        poller.setDaemon(true);
        poller.start();
        Thread.sleep(200);
        poller.interrupt();

        assertTrue(ended.await(1, TimeUnit.SECONDS), "the poll outlived its interrupt");
        InternetDataException e = assertInstanceOf(InternetDataException.class, thrown.get());
        assertEquals(ErrorKind.NETWORK, e.kind());
        assertTrue(flagRestored.get(), "the interrupt flag was swallowed");
        assertEquals(0, http.sent.size(), "a request went out after the interrupt");
    }

    // On the real clock too: the corpus pins the cut on a fake one, and this pins that the system
    // sleep wakes at the deadline rather than short of it, where a request would still go out.
    @Test
    void anIntervalPastTheDeadlineEndsThePollAtTheDeadline() {
        // Pending however often it is asked, so a request sent short of the deadline fails the count.
        OauthStub http = OauthStub.answering(
                Collections.nCopies(OauthStub.CAP, Answer.of(400, "{\"error\": \"authorization_pending\"}")));
        InternetData client = clientOn(http).build();

        OauthExpiredTokenException ended = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(
                OauthExpiredTokenException.class,
                () -> client.oauth().pollDeviceToken(CLIENT_ID, device(Integer.MAX_VALUE, 1))));

        assertTrue(ended.statusCode().isEmpty(), "a local expiry carries no status");
        assertEquals(0, http.sent.size(), "a request went out at the deadline");
    }

    // No corpus case, whose clock spends exactly what each wait asks. The system sleep never woke
    // short in 240 real-clock polls on 2.6.3, but a wait cut to the deadline, or ending at it, read
    // the clock again, so a timer waking short of it would have asked once more.
    @Test
    void aWaitThatRunsToTheDeadlineIsFollowedByNoRequestWheneverTheTimerWakes() {
        for (int interval : new int[] {5, 3}) {
            OauthStub http = OauthStub.answering(
                    Collections.nCopies(OauthStub.CAP, Answer.of(400, "{\"error\": \"authorization_pending\"}")));
            FakeTicker ticker = new FakeTicker(Duration.ofNanos(500_000));
            OauthApi api = clientOn(http).build().oauth().ticking(ticker);

            OauthExpiredTokenException ended = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(
                    OauthExpiredTokenException.class, () -> api.pollDeviceToken(CLIENT_ID, device(interval, 3))));

            assertTrue(ended.statusCode().isEmpty(), "a local expiry carries no status");
            assertEquals(0, http.sent.size(), "interval " + interval + ": a request went out at the deadline");
            assertEquals(List.of(3L), ticker.waits, "interval " + interval);
        }
    }

    @Test
    void aPerCallTimeoutBelowTheClientsBoundsEveryOauthRequest() {
        OauthStub http = OauthStub.hanging();
        Duration fast = Duration.ofMillis(200);
        OauthOptions options = new OauthOptions().requestTimeout(fast);
        InternetData client = clientOn(http).retries(0).requestTimeout(Duration.ofSeconds(10)).build();
        OauthApi api = client.oauth().ticking(new FakeTicker());
        assertTimesOut(() -> api.metadata(options));
        assertTimesOut(() -> api.deviceAuthorization(CLIENT_ID,
                new DeviceAuthorizationOptions().requestTimeout(fast)));
        assertTimesOut(() -> api.exchangeDeviceCode(CLIENT_ID, "mo_dc_slow", options));
        assertTimesOut(() -> api.exchangeRefreshToken(CLIENT_ID, "mo_rt_slow", options));
        assertTimesOut(() -> api.revoke(CLIENT_ID, "mo_rt_slow", options));
        assertTimesOut(() -> api.pollDeviceToken(CLIENT_ID, device(1, 900), options));
        assertEquals(6, http.sent.size());
    }

    @Test
    void a2xxThatIsNotTheDocumentedShapeIsTheOrdinaryError() {
        List<String> bodies = List.of("not json", "[]", "",
                "{\"token_type\": \"Bearer\", \"expires_in\": 3600}",
                "{\"access_token\": {\"not\": \"a string\"}, \"token_type\": \"Bearer\", \"expires_in\": 1}");
        for (String body : bodies) {
            OauthStub http = OauthStub.answering(Answer.of(200, body));
            InternetData client = clientOn(http).build();
            InternetDataException e = assertThrows(InternetDataException.class,
                    () -> client.oauth().exchangeDeviceCode(CLIENT_ID, "mo_dc_shape"), body);
            assertEquals(InternetDataException.class, e.getClass(), body);
            assertEquals(ErrorKind.SERVER_ERROR, e.kind(), body);
            assertEquals(Optional.of(200), e.statusCode(), body);
            assertEquals(1, http.sent.size(), body);
        }

        OauthStub http = OauthStub.answering(Answer.of(200, "{\"issuer\": \"https://internetdata.io\"}"));
        InternetData client = clientOn(http).retries(0).build();
        InternetDataException e = assertThrows(InternetDataException.class, () -> client.oauth().metadata());
        assertEquals(InternetDataException.class, e.getClass());
        assertEquals("the answer carried no authorization_endpoint", e.getMessage());
    }

    // No corpus case: every response there decodes. One member left out per case, since a body
    // missing two at once let a defaulting decoder survive elsewhere.
    @Test
    void anAnswerMissingAnyOneRequiredMemberIsTheOrdinaryError() {
        JsonNode args = MAPPER.createObjectNode().put("clientId", CLIENT_ID).put("deviceCode", "mo_dc_x");
        Map<String, List<String>> required = Map.of(
                "metadata", List.of("issuer", "authorization_endpoint", "token_endpoint"),
                "deviceAuthorization",
                List.of("device_code", "user_code", "verification_uri", "expires_in", "interval"),
                "exchangeDeviceCode", List.of("access_token", "token_type", "expires_in"));
        required.forEach((operation, members) -> {
            OauthStub whole = OauthStub.answering(Answer.of(200, everyRequiredMember().toString()));
            invoke(clientOn(whole).build().oauth(), operation, args);
            for (String member : members) {
                String name = operation + " without " + member;
                ObjectNode body = everyRequiredMember();
                body.remove(member);
                OauthStub http = OauthStub.answering(Answer.of(200, body.toString()));
                OauthApi api = clientOn(http).retries(0).build().oauth();
                InternetDataException e = assertThrows(InternetDataException.class,
                        () -> invoke(api, operation, args), name);
                assertEquals(InternetDataException.class, e.getClass(), name);
                assertEquals(ErrorKind.SERVER_ERROR, e.kind(), name);
                assertEquals(Optional.of(200), e.statusCode(), name);
            }
        });
    }

    private static InternetData.Builder clientOn(OauthStub http) {
        return InternetData.builder().httpClient(http);
    }

    // Satisfies every operation's required members at once.
    private static ObjectNode everyRequiredMember() {
        return MAPPER.createObjectNode()
                .put("issuer", "https://internetdata.io")
                .put("authorization_endpoint", "https://internetdata.io/oauth/authorize")
                .put("token_endpoint", "https://internetdata.io/oauth/token")
                .put("device_code", "mo_dc_x")
                .put("user_code", "BCDF-GHJK")
                .put("verification_uri", "https://app.internetdata.io/device")
                .put("expires_in", 900)
                .put("interval", 5)
                .put("access_token", "mo_at_x")
                .put("token_type", "Bearer");
    }

    private static DeviceAuthorization device(int interval, int expiresIn) {
        return new DeviceAuthorization().deviceCode("mo_dc_test").userCode("BCDF-GHJK")
                .verificationUri("https://app.internetdata.io/device").expiresIn(expiresIn).interval(interval);
    }

    // A 2xx each operation decodes, taken from the corpus's own first response case.
    private static Answer success(String operation) {
        JsonNode responses = oauth.get("responses");
        switch (operation) {
            case "metadata":
                return answer(responses.get("metadata").get(0));
            case "deviceAuthorization":
                return answer(responses.get("deviceAuthorization").get(0));
            case "exchangeDeviceCode":
            case "exchangeRefreshToken":
            case "exchangeAuthorizationCode":
                return answer(responses.get("token").get(0));
            case "revoke":
                return answer(responses.get("revoke").get(0));
            default:
                throw new IllegalArgumentException("the corpus names an operation this SDK lacks: " + operation);
        }
    }

    // rawBody is sent verbatim, body as JSON.
    private static Answer answer(JsonNode response) {
        String body = response.has("rawBody")
                ? response.get("rawBody").asText()
                : response.get("body").toString();
        return Answer.of(response.get("status").asInt(), body);
    }

    private static List<Answer> answers(JsonNode responses) {
        List<Answer> out = new ArrayList<>();
        responses.forEach(r -> out.add(answer(r)));
        return out;
    }

    private static Object invoke(OauthApi api, String operation, JsonNode args) {
        switch (operation) {
            case "metadata":
                return api.metadata();
            case "deviceAuthorization":
                DeviceAuthorizationOptions options = new DeviceAuthorizationOptions();
                if (args.has("scope")) {
                    options.scope(args.get("scope").asText());
                }
                if (args.has("resource")) {
                    options.resource(args.get("resource").asText());
                }
                return api.deviceAuthorization(args.get("clientId").asText(), options);
            case "exchangeDeviceCode":
                return api.exchangeDeviceCode(args.get("clientId").asText(), args.get("deviceCode").asText());
            case "exchangeRefreshToken":
                return api.exchangeRefreshToken(args.get("clientId").asText(),
                        args.get("refreshToken").asText());
            case "exchangeAuthorizationCode":
                return api.exchangeAuthorizationCode(args.get("clientId").asText(), args.get("code").asText(),
                        args.get("codeVerifier").asText(), args.get("redirectUri").asText());
            case "revoke":
                api.revoke(args.get("clientId").asText(), args.get("token").asText());
                return null;
            default:
                throw new IllegalArgumentException("the corpus names an operation this SDK lacks: " + operation);
        }
    }

    @Test
    void anAuthorizationUrlIsBuiltExactlyAsTheCorpusSpellsItWithNoRequest() {
        for (JsonNode c : oauth.get("deferred").get("authorizationUrl")) {
            String name = c.get("name").asText();
            OauthStub http = OauthStub.answering(success("metadata"));
            AuthorizationUrlOptions options = new AuthorizationUrlOptions();
            if (c.has("scope")) {
                options.scope(c.get("scope").asText());
            }
            if (c.has("state")) {
                options.state(c.get("state").asText());
            }
            if (c.has("resource")) {
                options.resource(c.get("resource").asText());
            }
            String url = clientOn(http).baseUrl(c.get("baseUrl").asText()).build().oauth().authorizationUrl(
                    c.get("clientId").asText(), c.get("redirectUri").asText(), c.get("codeChallenge").asText(),
                    options);
            assertEquals(c.get("expect").asText(), url, name);
            assertEquals(0, http.sent.size(), name + ": requests");
        }
    }

    @Test
    void anAuthorizationUrlLeavesOutAnEmptyOptionAndRefusesAnEmptyValue() {
        JsonNode c = oauth.get("deferred").get("authorizationUrl").get(0);
        OauthApi api = clientOn(OauthStub.answering()).baseUrl(c.get("baseUrl").asText()).build().oauth();
        String clientId = c.get("clientId").asText();
        String redirectUri = c.get("redirectUri").asText();
        String challenge = c.get("codeChallenge").asText();
        assertEquals(c.get("expect").asText(), api.authorizationUrl(clientId, redirectUri, challenge,
                new AuthorizationUrlOptions().scope("").state("").resource("")));
        assertThrows(IllegalArgumentException.class, () -> api.authorizationUrl("", redirectUri, challenge));
        assertThrows(IllegalArgumentException.class, () -> api.authorizationUrl(clientId, redirectUri, "\ud800"));
    }

    @Test
    void aPkcePairIsFreshAndItsChallengeIsTheS256One() {
        JsonNode pkce = oauth.get("deferred").get("pkce");
        OauthApi api = clientOn(OauthStub.answering()).build().oauth();
        Pkce first = api.createPkce();
        assertEquals(pkce.get("challenge").asText(), api.pkceChallenge(pkce.get("verifier").asText()));
        assertTrue(first.verifier().matches(pkce.get("generatedVerifierPattern").asText()), first.verifier());
        assertEquals(api.pkceChallenge(first.verifier()), first.challenge());
        assertEquals(pkce.get("method").asText(), first.method());
        assertFalse(first.verifier().equals(api.createPkce().verifier()), "two pairs share a verifier");
        assertFalse(first.toString().contains(first.verifier()), "toString carried the verifier");
    }

    private static List<JsonNode> concat(JsonNode first, JsonNode second) {
        List<JsonNode> all = new ArrayList<>();
        first.forEach(all::add);
        second.forEach(all::add);
        return all;
    }

    private static Sent only(OauthStub http) {
        assertEquals(1, http.sent.size(), "requests");
        return http.sent.get(0);
    }

    private static void assertEndpoint(JsonNode endpoint, Sent sent, String name) {
        assertEquals(endpoint.get("method").asText(), sent.method(), name + ": method");
        assertEquals(endpoint.get("path").asText(), sent.uri().getPath(), name + ": path");
        assertNull(sent.uri().getQuery(), name + ": query");
    }

    // type is the corpus's: oauth, accessDenied, expiredToken or client, the last being the ordinary
    // error and never an OauthException.
    private static void assertError(String name, String type, JsonNode expect, InternetDataException e) {
        assertEquals(TYPES.get(type), e.getClass(), name + ": type, from " + e);
        if (expect.has("status")) {
            JsonNode status = expect.get("status");
            assertEquals(status.isNull() ? Optional.empty() : Optional.of(status.asInt()), e.statusCode(),
                    name + ": status");
        }
        if (expect.has("kind")) {
            assertEquals(expect.get("kind").asText(), e.kind().name().toLowerCase(Locale.ROOT), name + ": kind");
        }
        if (expect.has("retryable")) {
            assertEquals(expect.get("retryable").asBoolean(), e.retryable(), name + ": retryable");
        }
        if (type.equals("client")) {
            return;
        }
        OauthException refused = (OauthException) e;
        if (expect.has("errorCode")) {
            assertEquals(expect.get("errorCode").asText(), refused.errorCode(), name + ": errorCode");
        }
        if (expect.has("errorDescription")) {
            JsonNode description = expect.get("errorDescription");
            assertEquals(description.isNull() ? Optional.empty() : Optional.of(description.asText()),
                    refused.errorDescription(), name + ": errorDescription");
        }
        if (expect.has("message")) {
            assertEquals(expect.get("message").asText(), refused.getMessage(), name + ": message");
        }
    }

    private static void assertMembers(JsonNode c, Function<String, Object> member) {
        String name = c.get("name").asText();
        JsonNode expect = c.get("expect");
        expect.get("present").fields().forEachRemaining(
                f -> assertEquals(value(f.getValue()), member.apply(f.getKey()), name + ": " + f.getKey()));
        for (JsonNode absent : expect.get("absent")) {
            assertNull(member.apply(absent.asText()), name + ": " + absent.asText() + " must be ABSENT");
        }
    }

    private static void assertTimesOut(Runnable call) {
        long started = System.nanoTime();
        InternetDataException e = assertThrows(InternetDataException.class, call::run);
        long took = Duration.ofNanos(System.nanoTime() - started).toMillis();

        assertEquals(InternetDataException.class, e.getClass(), e.toString());
        assertEquals(ErrorKind.NETWORK, e.kind(), e.getMessage());
        assertTrue(e.retryable());
        assertTrue(took < 5000, "took " + took + "ms, past the per-call bound");
    }

    private static List<String> queryKeys(Sent sent) {
        String query = sent.uri().getRawQuery();
        List<String> keys = new ArrayList<>();
        if (query != null) {
            for (String pair : query.split("&")) {
                keys.add(URLDecoder.decode(pair.split("=", 2)[0], StandardCharsets.UTF_8));
            }
        }
        return keys;
    }

    // The corpus writes a member's value as JSON; the models surface strings, Integers, Booleans and
    // lists of strings.
    private static Object value(JsonNode node) {
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isInt()) {
            return node.asInt();
        }
        if (node.isArray()) {
            List<String> out = new ArrayList<>();
            node.forEach(item -> out.add(item.asText()));
            return out;
        }
        throw new IllegalArgumentException("no model member holds " + node);
    }

    private static Object metadataMember(OauthMetadata m, String wire) {
        switch (wire) {
            case "issuer":
                return m.getIssuer();
            case "authorization_endpoint":
                return m.getAuthorizationEndpoint();
            case "token_endpoint":
                return m.getTokenEndpoint();
            case "device_authorization_endpoint":
                return m.getDeviceAuthorizationEndpoint();
            case "revocation_endpoint":
                return m.getRevocationEndpoint();
            case "scopes_supported":
                return m.getScopesSupported();
            case "response_types_supported":
                return m.getResponseTypesSupported();
            case "grant_types_supported":
                return m.getGrantTypesSupported();
            case "code_challenge_methods_supported":
                return m.getCodeChallengeMethodsSupported();
            case "token_endpoint_auth_methods_supported":
                return m.getTokenEndpointAuthMethodsSupported();
            case "authorization_response_iss_parameter_supported":
                return m.getAuthorizationResponseIssParameterSupported();
            case "client_id_metadata_document_supported":
                return m.getClientIdMetadataDocumentSupported();
            case "registration_endpoint":
                return m.getRegistrationEndpoint();
            case "service_documentation":
                return m.getServiceDocumentation();
            default:
                throw new IllegalArgumentException("the corpus names a member this SDK lacks: " + wire);
        }
    }

    private static Object deviceMember(DeviceAuthorization d, String wire) {
        switch (wire) {
            case "device_code":
                return d.getDeviceCode();
            case "user_code":
                return d.getUserCode();
            case "verification_uri":
                return d.getVerificationUri();
            case "verification_uri_complete":
                return d.getVerificationUriComplete();
            case "expires_in":
                return d.getExpiresIn();
            case "interval":
                return d.getInterval();
            default:
                throw new IllegalArgumentException("the corpus names a member this SDK lacks: " + wire);
        }
    }

    private static Object tokenMember(TokenResponse t, String wire) {
        switch (wire) {
            case "access_token":
                return t.getAccessToken();
            case "token_type":
                return t.getTokenType();
            case "expires_in":
                return t.getExpiresIn();
            case "refresh_token":
                return t.getRefreshToken();
            case "scope":
                return t.getScope();
            case "apikey_id":
                return t.getApikeyId();
            case "apikey":
                return t.getApikey();
            default:
                throw new IllegalArgumentException("the corpus names a member this SDK lacks: " + wire);
        }
    }

    /**
     * A clock that moves only when the poll sleeps, keeping every sleep in seconds. A non-zero
     * {@code shortBy} wakes each sleep of at least a millisecond that much early.
     *
     * <p>Bounded like the stub: past its cap a sleep or a clock read never returns, so a poll that
     * loops fails its test from outside rather than spinning.
     */
    static final class FakeTicker implements OauthApi.Ticker {
        private static final int CAP = OauthStub.CAP;

        final List<Long> waits = Collections.synchronizedList(new ArrayList<>());
        private final AtomicLong now = new AtomicLong();
        private final AtomicInteger reads = new AtomicInteger();
        private final long shortBy;

        FakeTicker() {
            this(Duration.ZERO);
        }

        FakeTicker(Duration shortBy) {
            this.shortBy = shortBy.toNanos();
        }

        @Override
        public long nanoTime() {
            if (reads.incrementAndGet() > 2 * CAP) {
                while (true) {
                    LockSupport.park(this);
                }
            }
            return now.get();
        }

        @Override
        public void sleep(Duration wait) throws InterruptedException {
            if (waits.size() >= CAP) {
                new CountDownLatch(1).await();
            }
            waits.add(wait.toSeconds());
            now.addAndGet(wait.compareTo(Duration.ofMillis(1)) >= 0 ? wait.toNanos() - shortBy : wait.toNanos());
        }
    }

    @Test
    void registerPostsExactlyItsJsonBodyWithNoCredential() throws IOException {
        JsonNode register = oauth.get("register");
        for (JsonNode c : register.get("bodies").get("cases")) {
            String name = c.get("name").asText();
            OauthStub http = OauthStub.answering(answer(register.get("responses").get("cases").get(0)));
            register(clientOn(http).apiKey("idk_register_key").build().oauth(), c.get("args"));
            Sent sent = only(http);
            assertEndpoint(register.get("endpoint"), sent, name);
            assertEquals(register.get("contentType").asText(),
                    sent.headers().firstValue("Content-Type").orElse(null), name + ": content type");
            assertFalse(sent.headers().firstValue("Authorization").isPresent(), name + ": no credential");
            assertNull(sent.uri().getRawQuery(), name + ": no query");
            assertEquals(c.get("body"), MAPPER.readTree(sent.body()), name + ": body");
        }
    }

    @Test
    void registerRefusesAnEmptyValueBeforeSending() {
        List<JsonNode> args = new ArrayList<>();
        oauth.get("register").get("refusals").get("cases").forEach(c -> args.add(c.get("args")));
        args.add(MAPPER.createObjectNode().set("redirectUris",
                MAPPER.createArrayNode().add("http://127.0.0.1/cb\ud800")));
        args.add(MAPPER.createObjectNode().put("clientName", "Example \ud800")
                .set("redirectUris", MAPPER.createArrayNode().add("http://127.0.0.1/cb")));
        for (JsonNode each : args) {
            OauthStub http = OauthStub.answering();
            OauthApi api = clientOn(http).build().oauth();
            assertThrows(IllegalArgumentException.class, () -> register(api, each), each.toString());
            assertEquals(0, http.sent.size(), each + ": nothing sent");
        }
    }

    @Test
    void registerReadsEveryServedMember() throws IOException {
        for (JsonNode c : oauth.get("register").get("responses").get("cases")) {
            String name = c.get("name").asText();
            ClientRegistration got = clientOn(OauthStub.answering(answer(c))).build().oauth()
                    .register(List.of("http://127.0.0.1:8765/callback"));
            JsonNode expect = c.get("expect");
            for (var member : expect.get("present").properties()) {
                Object value = registrationMember(got, member.getKey());
                assertEquals(member.getValue(), MAPPER.readTree(MAPPER.writeValueAsString(value)),
                        name + ": " + member.getKey());
            }
            for (JsonNode member : expect.get("absent")) {
                assertNull(registrationMember(got, member.asText()), name + ": " + member.asText() + " is absent");
            }
        }
        JsonNode late = oauth.get("register").get("responses").get("cases").get(2);
        assertEquals(4102444800L, clientOn(OauthStub.answering(answer(late))).build().oauth()
                .register(List.of("http://127.0.0.1:8765/callback")).getClientIdIssuedAt());
    }

    @Test
    void registerReadsAnUnreadable2xxAsAServerErrorWithItsStatus() {
        for (JsonNode c : oauth.get("register").get("unreadable").get("cases")) {
            String name = c.get("name").asText();
            OauthStub http = OauthStub.answering(answer(c));
            OauthApi api = clientOn(http).retries(0).build().oauth();
            InternetDataException e = assertThrows(InternetDataException.class,
                    () -> api.register(List.of("http://127.0.0.1:8765/callback")), name);
            assertEquals(InternetDataException.class, e.getClass(), name + ": " + e);
            assertEquals(ErrorKind.SERVER_ERROR, e.kind(), name);
            assertEquals(Optional.of(c.get("status").asInt()), e.statusCode(), name);
            assertEquals(1, http.sent.size(), name + ": requests");
        }
    }

    // Through 2.6.1 a list holding a null came back as an answer with a null in it.
    @Test
    void aListHoldingANullIsTheOrdinaryError() {
        String registration = "{\"client_id\": \"https://app.example/cimd.json\", \"client_id_issued_at\": 1,"
                + " \"client_name\": \"n\", \"redirect_uris\": %s, \"token_endpoint_auth_method\": \"none\"%s}";
        Map<String, String> bodies = new java.util.LinkedHashMap<>();
        bodies.put("redirect_uris [null]", String.format(registration, "[null]", ""));
        bodies.put("grant_types [null]", String.format(registration, "[\"http://127.0.0.1:8765/callback\"]",
                ", \"grant_types\": [null]"));
        bodies.put("scopes_supported [null]", "{\"issuer\": \"https://internetdata.io\", \"authorization_endpoint\": \"a\","
                + " \"token_endpoint\": \"t\", \"scopes_supported\": [null]}");
        bodies.forEach((name, body) -> {
            OauthStub http = OauthStub.answering(Answer.of(200, body));
            OauthApi api = clientOn(http).retries(0).build().oauth();
            InternetDataException e = assertThrows(InternetDataException.class, () -> {
                if (name.startsWith("scopes")) {
                    api.metadata();
                } else {
                    api.register(List.of("http://127.0.0.1:8765/callback"));
                }
            }, name);
            assertEquals(InternetDataException.class, e.getClass(), name);
            assertEquals(ErrorKind.SERVER_ERROR, e.kind(), name);
            assertEquals(Optional.of(200), e.statusCode(), name);
        });
    }

    @Test
    void registerTakesTheClientsRetriesButNeverRetriesARefusal() {
        for (JsonNode c : oauth.get("register").get("retries")) {
            String name = c.get("name").asText();
            JsonNode expect = c.get("expect");
            OauthStub http = OauthStub.answering(answers(c.get("responses")));
            InternetDataException failure = null;
            try {
                register(clientOn(http).build().oauth(), c.get("args"));
            } catch (InternetDataException e) {
                failure = e;
            }
            assertEquals(expect.get("requests").asInt(), http.sent.size(), name + ": requests");
            String outcome = expect.get("outcome").asText();
            if (outcome.equals("ok")) {
                assertNull(failure, name + ": " + failure);
            } else {
                assertError(name, outcome, expect, assertInstanceOf(InternetDataException.class, failure, name));
            }
        }
        for (JsonNode c : oauth.get("register").get("errors")) {
            String name = c.get("name").asText();
            OauthStub http = OauthStub.answering(answer(c));
            InternetDataException e = assertThrows(InternetDataException.class,
                    () -> clientOn(http).build().oauth().register(List.of("http://127.0.0.1:8765/callback")), name);
            assertError(name, c.get("expect").get("type").asText(), c.get("expect"), e);
            assertEquals(1, http.sent.size(), name + ": requests");
        }
    }

    @Test
    void registerTakesAPerCallTimeout() {
        OauthStub http = OauthStub.hanging();
        OauthApi api = clientOn(http).requestTimeout(Duration.ofSeconds(30)).build().oauth();
        assertTimesOut(() -> api.register(List.of("http://127.0.0.1/cb"),
                new RegisterOptions().requestTimeout(Duration.ofMillis(200))));
        assertThrows(IllegalArgumentException.class, () -> new RegisterOptions().requestTimeout(Duration.ZERO));
    }

    private static ClientRegistration register(OauthApi api, JsonNode args) {
        List<String> uris = new ArrayList<>();
        args.get("redirectUris").forEach(uri -> uris.add(uri.asText()));
        RegisterOptions options = new RegisterOptions();
        if (args.has("clientName")) {
            options.clientName(args.get("clientName").asText());
        }
        return api.register(uris, options);
    }

    private static Object registrationMember(ClientRegistration got, String wire) {
        switch (wire) {
            case "client_id":
                return got.getClientId();
            case "client_id_issued_at":
                return got.getClientIdIssuedAt();
            case "client_name":
                return got.getClientName();
            case "redirect_uris":
                return got.getRedirectUris();
            case "grant_types":
                return got.getGrantTypes();
            case "response_types":
                return got.getResponseTypes();
            case "token_endpoint_auth_method":
                return got.getTokenEndpointAuthMethod();
            case "scope":
                return got.getScope();
            default:
                throw new IllegalArgumentException("the corpus names a member this SDK lacks: " + wire);
        }
    }
}
