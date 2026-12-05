package io.internetdata.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.internetdata.ErrorKind;
import io.internetdata.InternetData;
import io.internetdata.InternetDataException;
import io.internetdata.Result;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** The clients the suite shares, the environment they are pointed at, and the lookup fixtures. */
final class Staging {
    private Staging() {}

    /**
     * Overridable so the same suite can be pointed at another deployment, but staging by default:
     * the license behind the CI key is provisioned there, and a run against production would move
     * real bytes for a credential CI holds.
     */
    static final String BASE_URL = envOr("INTERNETDATA_BASE_URL", "https://api-staging.internetdata.io");

    static final String HOST = URI.create(BASE_URL).getHost();

    /** Where the OAuth calls go for {@link #BASE_URL}: the API's apex, which issues the tokens. */
    static final String ISSUER = envOr("INTERNETDATA_ISSUER", "https://staging.internetdata.io");

    /** Where the keyless lookups are asked as well, since a lookup without a key costs nothing. */
    static final String PRODUCTION = "https://api.internetdata.io";

    /** A stable hosting address, and the one the README teaches. */
    static final String PROBE = "146.70.116.130";

    /** The members every plan answers, the basics, which are never the subject of an absent-versus-false question. */
    static final Set<String> EVERY_PLAN = Set.of("ip", "is_bogon", "is_tor", "is_relay", "is_anycast", "tor",
            "relay", "location", "asn", "hostname");

    /** The wire name of every member a plan may leave out, mapped to the accessor the client puts it on. */
    static final Map<String, Function<Result, Optional<?>>> ACCESSORS = accessors();

    /**
     * Every member the basics leave out, by its wire name: the accessors' and the two a release after
     * the one this suite resolves may add, which it reads off the wire alone ({@code is_ispproxy} and
     * {@code ispproxy}, on a paid plan).
     */
    static final Set<String> PAID_ON_THE_WIRE = paidOnTheWire();

    /** The client, and the recorder underneath it. */
    record Probe(InternetData client, RecordingHttpClient recorder) {}

    /** One lookup's answer, alongside what the wire actually carried. */
    record Answer(String baseUrl, Result result, Map<String, Object> raw, boolean carriedKey) {}

    /** An answer, or empty for a keyed lookup its organization's spent quota refused. */
    private static final Map<String, Optional<Answer>> ANSWERS = new ConcurrentHashMap<>();
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private static Probe probe;

    /**
     * Why the keyed tests cannot run, or null. Empty counts as absent: Actions interpolates a
     * secret that does not exist to an empty string, and an empty key is sent as no key at all.
     */
    static String skipReason() {
        return key().isEmpty()
                ? "INTERNETDATA_STAGING_KEY is not set; every database endpoint here is licensed"
                : null;
    }

    /** One keyed client for the database tests, so they share a connection pool rather than a key. */
    static Probe probe() {
        if (probe == null) {
            probe = clientFor(BASE_URL, key());
        }
        return probe;
    }

    static InternetData client() {
        return probe().client();
    }

    /** A fresh client on {@code baseUrl}, keyed when {@code key} is not empty. */
    static Probe clientFor(String baseUrl, String key) {
        RecordingHttpClient recorder = new RecordingHttpClient(
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), key);
        InternetData.Builder builder = InternetData.builder().baseUrl(baseUrl).httpClient(recorder);
        if (!key.isEmpty()) {
            builder.apiKey(key);
        }
        return new Probe(builder.build(), recorder);
    }

    static Probe keyedClient() {
        return clientFor(BASE_URL, key());
    }

    /** The keyless answer for {@link #PROBE} on {@code baseUrl}, one lookup for the whole run. */
    static Answer keyless(String baseUrl) {
        return ANSWERS.computeIfAbsent("keyless " + baseUrl, ignored -> answerOn(clientFor(baseUrl, ""), baseUrl))
                .orElseThrow(() -> new AssertionError(baseUrl + ": a lookup without a key was refused"));
    }

    /**
     * The CI key's answer for {@link #PROBE} on staging, one lookup for the whole run, since each
     * spends one of the organization's lookups, or empty when the organization's quota is spent and
     * the lookup raised {@code quota_exceeded}, whose shape has been asserted by then.
     */
    static Optional<Answer> keyed() {
        return ANSWERS.computeIfAbsent("keyed", ignored -> {
            Probe probe = keyedClient();
            Optional<Answer> answer = answerOn(probe, BASE_URL);
            // Checked HERE rather than in one test, so no comparison anywhere can be made against an
            // answer that silently ran unauthenticated: it would answer the keyless shape, which
            // satisfies every containment check vacuously.
            if (!probe.recorder().carriedKey()) {
                fail("the key never reached the wire");
            }
            return answer;
        });
    }

    // A free key answers the basics until its organization's quota is spent and then is refused: either
    // way the lookup is read, and which one a run sees is asserted by relation.
    private static Optional<Answer> answerOn(Probe probe, String baseUrl) {
        Result result;
        try {
            result = probe.client().lookup(PROBE);
        } catch (InternetDataException error) {
            if (error.kind() != ErrorKind.QUOTA_EXCEEDED) {
                throw error;
            }
            assertSpentQuota(error);
            assertEquals(List.of("/" + PROBE), probe.recorder().facts().stream().map(fact -> fact.path()).toList(),
                    baseUrl + ": a spent quota is sent once, never retried");
            return Optional.empty();
        }
        return Optional.of(new Answer(baseUrl, result, jsonBody(probe.recorder(), "/" + PROBE),
                probe.recorder().carriedKey()));
    }

    /** A spent quota is a 429 without Retry-After, which the client never retries. */
    static void assertSpentQuota(InternetDataException error) {
        assertEquals(ErrorKind.QUOTA_EXCEEDED, error.kind(), "a refusal other than a spent quota: " + error);
        assertEquals(Optional.of(429), error.statusCode());
        assertFalse(error.retryable());
    }

    /** The basics carry no paid member: each is absent from the wire, never present and false. */
    static void assertTheBasics(Answer answer) {
        for (String member : PAID_ON_THE_WIRE) {
            assertFalse(answer.raw().containsKey(member),
                    answer.baseUrl() + ": " + member + " is a paid member, and the basics serve none");
        }
    }

    /**
     * Holds on every plan: presence is the plan, the value is the answer.
     *
     * <p>Read off the wire, then cross-checked against the typed accessor, which is both halves of
     * the absent-versus-false contract at once: a member the plan includes must survive the mapping,
     * {@code false} and all, and one it does not must read as empty rather than as a plausible
     * {@code false}. Inside the objects every plan answers, the members decoded are exactly the
     * members served, and a company or an abuse contact the answer carries decodes what was served.
     */
    static void assertShape(Answer answer) {
        Map<String, Object> raw = answer.raw();
        Result result = answer.result();
        String where = answer.baseUrl();

        for (String member : EVERY_PLAN) {
            assertTrue(raw.containsKey(member), where + ": " + member + " is on every plan");
        }
        assertEquals(PROBE, result.ip());
        assertFalse(result.isBogon(), where + ": a served answer is not a bogon");
        ACCESSORS.forEach((member, accessor) -> {
            Optional<?> held = accessor.apply(result);
            if (raw.containsKey(member)) {
                assertTrue(held.isPresent(), where + ": " + member + " is served and the client dropped it");
            } else {
                assertTrue(held.isEmpty(),
                        where + ": " + member + " is not in this plan, so it must read as empty");
            }
        });
        Map<String, Object> shared = new LinkedHashMap<>();
        shared.put("location", result.location());
        shared.put("asn", result.asn());
        shared.forEach((member, decoded) -> assertEquals(membersOf(raw.get(member)), membersOf(decoded),
                where + ": " + member + " decoded other members than were served"));
        Map<String, Optional<?>> optional = new LinkedHashMap<>();
        optional.put("company", result.company());
        optional.put("abuse", result.abuse());
        optional.forEach((member, decoded) -> {
            if (raw.containsKey(member)) {
                assertEquals(membersOf(raw.get(member)), membersOf(decoded.orElseThrow()),
                        where + ": " + member + " decoded other members than were served");
            }
        });
        // An answer to a key says whether it is the whole answer, and a keyless one says nothing: the
        // flag is read off the wire, never inferred, and it matches what the call did.
        if (answer.carriedKey()) {
            assertTrue(raw.get("cap_reached") instanceof Boolean, where + ": an answer to a key carries cap_reached");
            assertEquals(false, raw.get("cap_reached"), where + ": a quota that answers is not spent");
        } else {
            assertFalse(raw.containsKey("cap_reached"), where + ": an answer without a key carries no cap_reached");
        }
    }

    /** The members an answer or a model carries, null ones left out. */
    static Set<String> membersOf(Object value) {
        Object tree = value instanceof Map<?, ?> ? value : MAPPER.convertValue(value, Map.class);
        Set<String> out = new TreeSet<>();
        ((Map<?, ?>) tree).forEach((member, held) -> {
            if (held != null) {
                out.add((String) member);
            }
        });
        return out;
    }

    /** The captured answer to one path, as a map of exactly what the wire carried. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> jsonBody(RecordingHttpClient recorder, String path) {
        byte[] raw = recorder.body(path)
                .orElseThrow(() -> new AssertionError("no JSON answer was captured for " + path));
        try {
            return MAPPER.readValue(raw, Map.class);
        } catch (IOException e) {
            throw new AssertionError("parsing the answer to " + path, e);
        }
    }

    private static Map<String, Function<Result, Optional<?>>> accessors() {
        Map<String, Function<Result, Optional<?>>> map = new LinkedHashMap<>();
        map.put("is_vpn", Result::isVpn);
        map.put("is_resproxy", Result::isResproxy);
        map.put("is_dcproxy", Result::isDcproxy);
        map.put("is_mobproxy", Result::isMobproxy);
        map.put("is_pubproxy", Result::isPubproxy);
        map.put("is_hosting", Result::isHosting);
        map.put("is_cdn", Result::isCdn);
        map.put("vpn", Result::vpn);
        map.put("resproxy", Result::resproxy);
        map.put("dcproxy", Result::dcproxy);
        map.put("mobproxy", Result::mobproxy);
        map.put("pubproxy", Result::pubproxy);
        map.put("hosting", Result::hosting);
        map.put("cdn", Result::cdn);
        map.put("is_bot", Result::isBot);
        map.put("is_carrier", Result::isCarrier);
        map.put("is_satellite", Result::isSatellite);
        map.put("is_ssh", Result::isSsh);
        map.put("is_smtp", Result::isSmtp);
        map.put("is_web", Result::isWeb);
        map.put("is_dns_resolver", Result::isDnsResolver);
        map.put("is_bittorrent", Result::isBittorrent);
        map.put("company", Result::company);
        map.put("abuse", Result::abuse);
        map.put("carrier", Result::carrier);
        map.put("satellite", Result::satellite);
        map.put("ssh", Result::ssh);
        map.put("smtp", Result::smtp);
        map.put("web", Result::web);
        map.put("dns_resolver", Result::dnsResolver);
        map.put("bittorrent", Result::bittorrent);
        map.put("whois", Result::whois);
        map.put("rwhois", Result::rwhois);
        map.put("hosted_domains", Result::hostedDomains);
        map.put("cap_reached", Result::capReached);
        return Map.copyOf(map);
    }

    private static Set<String> paidOnTheWire() {
        Set<String> out = new TreeSet<>(ACCESSORS.keySet());
        out.remove("cap_reached");
        out.addAll(Set.of("is_ispproxy", "ispproxy"));
        return Set.copyOf(out);
    }

    private static String key() {
        return envOr("INTERNETDATA_STAGING_KEY", "");
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    static List<String> keylessHosts() {
        return List.of(BASE_URL, PRODUCTION);
    }
}
