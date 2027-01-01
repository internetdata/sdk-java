package io.internetdata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.internetdata.internal.ApiClient;
import io.internetdata.middleware.Bound;
import io.internetdata.middleware.Condition;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import io.internetdata.middleware.RequestView;
import io.internetdata.middleware.Selectors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The middleware half of the shared conformance corpus, which every framework middleware in every
 * language asserts.
 *
 * <p>The corpus is language-neutral JSON, so a bound arrives as an object with gte/gt/lte/lt keys
 * and an any-of as an array. Rebuilding them into the Java types here is what keeps the corpus
 * readable by twelve languages instead of carrying one language's spelling.
 */
class MiddlewareConformanceTest {
    private static final ObjectMapper MAPPER = ApiClient.createDefaultObjectMapper();
    private static final Set<String> BOUND_KEYS = Set.of("gte", "gt", "lte", "lt");
    private static JsonNode middleware;
    private static JsonNode lookup;

    @BeforeAll
    static void loadCorpus() throws IOException {
        JsonNode corpus = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
        middleware = corpus.get("middleware");
        lookup = corpus.get("lookup");
    }

    @Test
    void corpusConditions() throws IOException {
        for (JsonNode c : middleware.get("conditions")) {
            String why = c.get("name").asText() + ": " + c.get("why").asText();
            Result result = resultFor(c);
            List<Map<String, Object>> conditions = toConditions(c.get("condition"));

            assertEquals(c.get("expect").get("blocked").asBoolean(),
                    Condition.matches(conditions, result), why);

            List<String> missing = new ArrayList<>(Condition.missingMembers(conditions, result));
            List<String> want = new ArrayList<>();
            c.get("expect").get("missing").forEach(n -> want.add(n.asText()));
            Collections.sort(missing);
            Collections.sort(want);
            assertEquals(want, missing, why);
        }
    }

    @Test
    void corpusRefusesAConditionThatConstrainsNothing() {
        for (JsonNode c : middleware.get("invalidConditions")) {
            String why = c.get("name").asText() + ": " + c.get("why").asText();
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> Condition.validate(toConditions(c.get("condition"))), why);
            assertTrue(e.getMessage().contains("constrains nothing"), why);
        }
    }

    @Test
    void anExplicitEmptyConditionListFailsAtConstructionAndAnUnsetOneAllowsEnrichment() {
        try (InternetData client = InternetData.builder().httpClient(answeringOne()).build()) {
            Options<String> options = new Options<String>().client(client);
            assertFalse(new Core<>(options, request -> request).isBlocking());
            options.blockCondition(List.of());
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> new Core<>(options, request -> request));
            assertTrue(error.getMessage().contains("constrains nothing"));
        }
    }

    // A bare mount attaches the record, and a country condition refuses on the free answer, which
    // every keyless lookup gets.
    @Test
    void aCountryConditionBlocksOnTheFreeAnswerAndAnotherCountryPasses() throws IOException {
        JsonNode free = answer("free-answer");
        String ip = free.get("ip").asText();
        for (Map.Entry<String, Boolean> country : Map.of("AT", true, "DE", false).entrySet()) {
            try (InternetData client = serving(free)) {
                Core<String> core = new Core<>(new Options<String>().client(client)
                        .blockCondition(Map.of("location", Map.of("country", country.getKey()))),
                        request -> ip);

                Lookup found = core.evaluate("request");
                assertEquals("AT", found.result().orElseThrow().location().getCountry());
                assertEquals(9009, found.result().orElseThrow().asn().getAsn());
                assertEquals(country.getValue(), found.isBlocked(), country.getKey());
            }
        }
    }

    // location is on every plan and its city is not, so a city condition on the free answer can never
    // fire: it is reported by its path, not passed over because location itself was served.
    @Test
    void aPaidMemberInsideAnObjectEveryPlanGetsIsWarnedAboutByItsPath() throws IOException {
        JsonNode free = answer("free-answer");
        List<String> warnings = new ArrayList<>();
        try (InternetData client = serving(free)) {
            Core<String> core = new Core<>(new Options<String>().client(client)
                    .blockCondition(Map.of("location", Map.of("city", "Vienna")))
                    .onWarn(warnings::add), request -> free.get("ip").asText());

            assertFalse(core.evaluate("request").isBlocked());
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains("location.city"), warnings.get(0));
        }
    }

    // The client refuses what is not an address before sending it, so a header that carried
    // something else is a failed lookup like any other: let through.
    @Test
    void aSelectorAnsweringSomethingThatIsNotAnAddressFailsOpen() {
        StubHttpClient http = StubHttpClient.of(Map.of());
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            Core<String> core = new Core<>(new Options<String>().client(client)
                    .blockCondition(Map.of("is_vpn", true)), request -> "example.com");

            Lookup found = core.evaluate("request");
            assertFalse(found.isBlocked());
            assertEquals(ErrorKind.BAD_REQUEST, found.error().orElseThrow().kind());
            assertEquals(0, http.calls.size());
        }
    }

    // A core behind a proxy, reading the header a visitor can write, with a condition naming a member
    // the plan does not serve, over an origin answering 8.8.8.8.
    private static Core<String> behindAProxy(InternetData client, List<String> warnings) {
        Selectors<String> selectors = new Selectors<>(ip -> new RequestView(name -> ip, () -> null));
        return new Core<>(new Options<String>().client(client).ipSelector(selectors.header("X-Real-IP"))
                .blockCondition(Map.of("is_hosting", true)).onWarn(warnings::add), request -> null);
    }

    private static StubHttpClient answeringOne() {
        return StubHttpClient.of(Map.of("8.8.8.8", StubHttpClient.Route.ok(StubHttpClient.answer("8.8.8.8"))));
    }

    // A visitor who writes the header the selector reads can name a new private address on every
    // request, so the warning about one is kept by its kind, not by its text.
    @Test
    void corpusWarnsOfANonPublicAddressOnce() {
        JsonNode c = middleware.get("bogonWarning");
        int expected = c.get("warnings").asInt();
        StubHttpClient http = answeringOne();
        List<String> warnings = new ArrayList<>();
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            Core<String> core = behindAProxy(client, warnings);
            for (JsonNode ip : c.get("ips")) {
                core.evaluate(ip.asText());
            }

            assertEquals(expected, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains(c.get("ips").get(0).asText()), warnings.get(0));
            assertEquals(List.of(), http.calls, "no lookup is sent for an address that is not public");

            core.evaluate("8.8.8.8");

            assertEquals(expected + 1, warnings.size(), warnings.toString());
            assertTrue(warnings.get(expected).contains("is_hosting"), warnings.get(expected));
        }
    }

    // The text after the % is whatever the visitor wrote, so the warning names the address without it.
    @Test
    void corpusNamesAZonedPrivateAddressWithoutItsZone() {
        JsonNode zoned = middleware.get("bogonWarning").get("zoned");
        String ip = zoned.get("ip").asText();
        String names = zoned.get("names").asText();
        StubHttpClient http = answeringOne();
        List<String> warnings = new ArrayList<>();
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            Core<String> core = behindAProxy(client, warnings);

            assertEquals(ip, core.evaluate(ip).ip().orElseThrow(), "the answer keeps the address as read");

            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains(names + ", which is not a public address"), warnings.get(0));
            assertFalse(warnings.get(0).contains(ip.substring(ip.indexOf('%') + 1)), warnings.get(0));
            assertTrue(warnings.get(0).chars().noneMatch(Character::isISOControl), "no escape code is logged");
            assertEquals(List.of(), http.calls);
        }
    }

    @Test
    void twentyThousandPrivateAddressesAreOneWarningAndOneRememberedEntry() throws Exception {
        List<String> warnings = new ArrayList<>();
        try (InternetData client = InternetData.builder().httpClient(answeringOne()).build()) {
            Core<String> core = behindAProxy(client, warnings);
            for (int i = 0; i < 20_000; i++) {
                core.evaluate("10." + (i >> 16) + "." + ((i >> 8) & 0xff) + "." + (i & 0xff));
            }

            assertEquals(1, warnings.size(), warnings.size() + " warnings");
            Field record = Core.class.getDeclaredField("warned");
            record.setAccessible(true);
            assertEquals(1, ((Set<?>) record.get(core)).size());

            // The missing member is another kind of warning, and is named once.
            core.evaluate("8.8.8.8");
            core.evaluate("8.8.8.8");
            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.get(1).contains("is_hosting"), warnings.get(1));
        }
    }

    // A link-local peer reads off a socket as "fe80::1%eth0": the zone is no part of the address, so
    // the peer is the private one it is, answered locally, and no failed lookup for failClosed to refuse.
    @Test
    void aLinkLocalPeerWithItsZoneIsAPrivateAddressNotAFailedLookup() {
        for (String peer : List.of("fe80::1%eth0", "fe80:0:0:0:1:2:3:4%2")) {
            StubHttpClient http = StubHttpClient.of(Map.of());
            try (InternetData client = InternetData.builder().httpClient(http).build()) {
                Core<String> core = new Core<>(new Options<String>().client(client).failClosed(true)
                        .blockCondition(Map.of("is_vpn", true)).onWarn(warning -> { }), request -> peer);

                Lookup found = core.evaluate("request");
                assertFalse(found.isBlocked(), peer);
                assertTrue(found.error().isEmpty(), peer);
                assertTrue(found.result().orElseThrow().isBogon(), peer);
                assertEquals(peer, found.ip().orElseThrow());
                assertEquals(peer, found.result().orElseThrow().ip());
                assertEquals(0, http.calls.size());
            }
        }
    }

    // An upper bound is met by a zero, so only it tells an absent member from its zero value:
    // The free answer carries no latitude and no resproxy.
    @Test
    void anUpperBoundOnAMemberTheAnswerDoesNotCarryNeverMatches() throws IOException {
        JsonNode free = answer("free-answer");
        Result result;
        try (InternetData client = serving(free)) {
            result = client.lookup(free.get("ip").asText());
        }
        for (Map<String, Object> condition : List.<Map<String, Object>>of(
                Map.of("location", Map.of("latitude", Bound.lt(90))),
                Map.of("resproxy", Map.of("hits", Bound.lte(7))),
                Map.of("is_hosting", List.of(true, false)))) {
            assertFalse(Condition.matches(List.of(condition), result), condition.toString());
        }
    }

    // The generator starts a model's optional list empty, so a detail object served as {} comes
    // back holding one, and it is still the empty object a false flag carries: no plan gap.
    @Test
    void aDetailObjectServedEmptyHasNoPlanGapInside() throws IOException {
        ObjectNode body = (ObjectNode) answer("paid-full-shape").deepCopy();
        body.put("is_pubproxy", false);
        body.putObject("pubproxy");
        body.put("is_bittorrent", false);
        body.putObject("bittorrent");
        Result result;
        try (InternetData client = serving(body)) {
            result = client.lookup(body.get("ip").asText());
        }
        List<Map<String, Object>> conditions = List.of(Map.of("pubproxy", Map.of("exit", true)),
                Map.of("bittorrent", Map.of("last_seen", "2026-11-13")));

        assertFalse(Condition.matches(conditions, result));
        assertEquals(List.of(), Condition.missingMembers(conditions, result));
    }

    // Every comparison with NaN is false, so Bound.gte(NaN) held for every answer carrying the member and
    // blocked every request from a public peer, and Bound.lt(NaN) never matched: both are refused when
    // the middleware is built, by the member's path.
    @Test
    void aBoundWithANaNLimitIsRefusedWhenTheMiddlewareIsBuilt() throws IOException {
        double nan = Double.NaN;
        List<Map.Entry<String, Bound>> ways = List.of(
                Map.entry("gte", Bound.gte(nan)),
                Map.entry("gt", Bound.gt(nan)),
                Map.entry("lte", Bound.lte(nan)),
                Map.entry("lt", Bound.lt(nan)),
                Map.entry("gte", Bound.gte(1).andGte(nan)),
                Map.entry("gt", Bound.gte(1).andGt(nan)),
                Map.entry("lte", Bound.gte(1).andLte(nan)),
                Map.entry("lt", Bound.gte(1).andLt(nan)));
        ObjectNode body = (ObjectNode) answer("free-answer").deepCopy();
        body.put("ip", "8.8.8.8");
        try (InternetData client = serving(body)) {
            for (Map.Entry<String, Bound> built : ways) {
                IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                        () -> new Core<>(new Options<String>().client(client)
                                .blockCondition(Map.of("asn", Map.of("asn", built.getValue()))),
                                request -> "8.8.8.8"), built.toString());
                assertTrue(refused.getMessage().contains("asn.asn"), refused.getMessage());
                assertTrue(refused.getMessage().contains(built.getKey() + " limit is NaN"), refused.getMessage());
            }

            // An any-of, and a second condition in the list, are walked too.
            List<Map<String, Object>> inAnyOf = List.of(Map.of("is_vpn", true),
                    Map.of("asn", Map.of("asn", List.of(Bound.gte(5), Bound.lt(nan)))));
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> new Core<>(new Options<String>().client(client).blockCondition(inAnyOf),
                            request -> "8.8.8.8"));
            assertTrue(refused.getMessage().contains("asn.asn"), refused.getMessage());

            // An infinite limit is a number and stays one: it matches every answer, or none.
            Bound everyAnswer = Bound.gte(Double.NEGATIVE_INFINITY).andLt(Double.POSITIVE_INFINITY);
            for (Map.Entry<Bound, Boolean> limit : Map.of(everyAnswer, true, Bound.gte(99999), false).entrySet()) {
                Core<String> core = new Core<>(new Options<String>().client(client)
                        .blockCondition(Map.of("asn", Map.of("asn", limit.getKey()))), request -> "8.8.8.8");
                assertEquals(limit.getValue(), core.evaluate("request").isBlocked(), limit.getKey().toString());
            }
        }
    }

    // A bound written as a plain map reads as a nested condition on a member named gte under a number,
    // which no answer holds: it built, never blocked and warned nothing.
    @Test
    void aBoundWrittenAsAPlainMapIsRefusedWhenTheMiddlewareIsBuilt() throws IOException {
        ObjectNode body = (ObjectNode) answer("free-answer").deepCopy();
        body.put("ip", "8.8.8.8");
        try (InternetData client = serving(body)) {
            for (Map<String, Object> written : List.<Map<String, Object>>of(Map.of("gte", 5), Map.of("gt", 5),
                    Map.of("lte", 5), Map.of("lt", 5), Map.of("gte", 1, "lt", 100))) {
                IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                        () -> new Core<>(new Options<String>().client(client)
                                .blockCondition(Map.of("asn", Map.of("asn", written))),
                                request -> "8.8.8.8"), written.toString());
                assertTrue(refused.getMessage().contains("asn.asn"), refused.getMessage());
                assertTrue(refused.getMessage().contains("Bound.gte"), refused.getMessage());
            }

            // One alternative of an any-of, in a second condition of the list, is walked too.
            List<Map<String, Object>> inAnyOf = List.of(Map.of("is_vpn", true),
                    Map.of("web", Map.of("port", List.of(80, Map.of("gte", 8000)))));
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> new Core<>(new Options<String>().client(client).blockCondition(inAnyOf),
                            request -> "8.8.8.8"));
            assertTrue(refused.getMessage().contains("web.port"), refused.getMessage());

            // The Bound the message points at matches what the map never did.
            Core<String> core = new Core<>(new Options<String>().client(client)
                    .blockCondition(Map.of("asn", Map.of("asn", Bound.gte(5)))), request -> "8.8.8.8");
            assertTrue(core.evaluate("request").isBlocked());
        }
    }

    // A number, a string or a flag holds no members, so a nested condition inside one can never match:
    // its terms are reported by their paths, as a member the plan does not serve is.
    @Test
    void aNestedConditionInsideAScalarMemberIsReportedByItsPath() throws IOException {
        ObjectNode body = (ObjectNode) answer("paid-full-shape").deepCopy();
        body.put("ip", "8.8.8.8");
        Map<String, Map<String, Object>> nested = Map.of(
                "asn.asn.foo", Map.of("asn", Map.of("asn", Map.of("foo", 5))),
                "ip.foo", Map.of("ip", Map.of("foo", "x")),
                "is_vpn.provider", Map.of("is_vpn", Map.of("provider", "nordvpn")));
        try (InternetData client = serving(body)) {
            for (Map.Entry<String, Map<String, Object>> condition : nested.entrySet()) {
                List<String> warnings = new ArrayList<>();
                Core<String> core = new Core<>(new Options<String>().client(client)
                        .blockCondition(condition.getValue()).onWarn(warnings::add), request -> "8.8.8.8");
                assertFalse(core.evaluate("request").isBlocked(), condition.getKey());
                assertEquals(1, warnings.size(), condition.getKey() + " " + warnings);
                assertTrue(warnings.get(0).contains("names " + condition.getKey() + ","), warnings.get(0));

                Core<String> throwing = new Core<>(new Options<String>().client(client)
                        .blockCondition(condition.getValue())
                        .onMissingField(Options.OnMissingField.THROW), request -> "8.8.8.8");
                assertThrows(IllegalStateException.class, () -> throwing.evaluate("request"), condition.getKey());
            }
        }
    }

    // A proxy can write a visitor's address with its port, which every selector may hand over.
    @Test
    void corpusReadsAnAddressWrittenWithItsPort() {
        JsonNode section = middleware.get("forwardedPort");
        Map<String, Object> condition = toCondition(section.get("condition"));
        for (JsonNode c : section.get("cases")) {
            String name = c.get("name").asText();
            String address = c.get("address").asText();
            String asked = c.get("asked").asText();
            // Every header holds the address, and so does the framework's own accessor.
            Selectors<String> selectors = new Selectors<>(
                    request -> new RequestView(header -> request, () -> request));
            Map<String, Function<String, String>> readers = new LinkedHashMap<>();
            readers.put("default", null);
            readers.put("forwardedFor", selectors.forwardedFor(0));
            readers.put("header", selectors.header("X-Real-IP"));
            readers.put("own", request -> request);
            readers.forEach((reader, selector) -> {
                String what = name + " through " + reader;
                StubHttpClient http = StubHttpClient.responding(
                        path -> StubHttpClient.Route.ok(StubHttpClient.answer(asked, "\"is_vpn\": true")));
                try (InternetData client = InternetData.builder().httpClient(http).retries(0).build()) {
                    Core<String> core = new Core<>(new Options<String>().client(client)
                            .blockCondition(condition).ipSelector(selector), selectors.defaultSelector());

                    Lookup found = core.evaluate(address);

                    assertEquals(section.get("expect").get("blocked").asBoolean(), found.isBlocked(), what);
                    assertEquals(section.get("expect").get("requests").asInt(), http.calls.size(),
                            what + " " + http.calls);
                    assertEquals(asked, URLDecoder.decode(URI.create(http.calls.get(0)).getRawPath().substring(1),
                            StandardCharsets.UTF_8), what);
                    assertEquals(asked, found.ip().orElseThrow(), what);
                }
            });
        }
    }

    // Spring's ForwardedHeaderFilter can enclose an IPv4 address and its port in the same brackets.
    @Test
    void aFrameworkMayBracketTheAddressAndPortTogether() {
        String ip = "45.83.91.1";
        StubHttpClient http = StubHttpClient.of(Map.of(ip,
                StubHttpClient.Route.ok(StubHttpClient.answer(ip, "\"is_vpn\": true"))));
        try (InternetData client = InternetData.builder().httpClient(http).retries(0).build()) {
            Core<String> core = new Core<>(new Options<String>().client(client)
                    .blockCondition(Map.of("is_vpn", true)), request -> request);

            Lookup found = core.evaluate("[" + ip + ":51234]");

            assertEquals(ip, found.ip().orElseThrow());
            assertEquals(1, http.calls.size());
            assertEquals("/" + ip, URI.create(http.calls.get(0)).getPath());
            assertTrue(found.isBlocked());
        }
    }

    @Test
    void corpusReadsAPrivateAddressWrittenWithItsPort() {
        JsonNode section = middleware.get("forwardedPort").get("private");
        StubHttpClient http = answeringOne();
        List<String> warnings = new ArrayList<>();
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            Core<String> core = behindAProxy(client, warnings);

            Lookup found = core.evaluate(section.get("address").asText());

            assertEquals(section.get("names").asText(), found.ip().orElseThrow());
            assertEquals(section.get("requests").asInt(), http.calls.size(), http.calls.toString());
            assertEquals(section.get("warnings").asInt(), warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains(section.get("names").asText() + ", which is not a public address"),
                    warnings.get(0));
        }
    }

    // What is not an address and its port stays as it stands, and however long it is, none is cut.
    @Test
    void onlyAnAddressAndItsPortAreReadApart() {
        StubHttpClient http = StubHttpClient.of(Map.of());
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            Core<String> core = new Core<>(new Options<String>().client(client), request -> request);
            String huge = "1".repeat(1 << 20);
            for (String text : List.of("example.com:80", "8.8.8.8:123456", "8.8.8.8:", "8.8.8.8:8a",
                    "8.8.8.8:\u0663", "[2001:4860:4860::8888]:", "[2001:4860:4860::8888]443",
                    "[2001:4860:4860::8888", "[8.8.8.8]:443", "[]", huge + ":80", "[" + huge + ":]:80")) {
                assertEquals(text, core.evaluate(text).ip().orElseThrow());
            }
        }
    }

    private static JsonNode answer(String name) {
        for (JsonNode c : lookup) {
            if (name.equals(c.get("name").asText())) {
                return c.get("body");
            }
        }
        throw new AssertionError("no " + name + " in the corpus's lookup cases");
    }

    private static InternetData serving(JsonNode body) throws IOException {
        StubHttpClient http = StubHttpClient.of(Map.of(body.get("ip").asText(),
                StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
        return InternetData.builder().httpClient(http).cacheEnabled(false).retries(0).build();
    }

    private static Result resultFor(JsonNode c) throws IOException {
        if (c.has("bogon")) {
            // Answered locally, so this needs no transport and pins the synthesized shape rather
            // than a fixture's idea of it.
            try (InternetData client =
                    InternetData.builder().httpClient(StubHttpClient.of(Map.of())).build()) {
                return client.lookup(c.get("bogon").asText());
            }
        }
        String ip = c.get("body").get("ip").asText();
        StubHttpClient http = StubHttpClient.of(
                Map.of(ip, StubHttpClient.Route.ok(MAPPER.writeValueAsString(c.get("body")))));
        try (InternetData client =
                InternetData.builder().httpClient(http).cacheEnabled(false).retries(0).build()) {
            return client.lookup(ip);
        }
    }

    private static List<Map<String, Object>> toConditions(JsonNode raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw.isArray()) {
            raw.forEach(entry -> out.add(toCondition(entry)));
        } else {
            out.add(toCondition(raw));
        }
        return out;
    }

    private static Map<String, Object> toCondition(JsonNode raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.fields().forEachRemaining(e -> out.put(e.getKey(), toValue(e.getValue())));
        return out;
    }

    private static Object toValue(JsonNode raw) {
        if (raw.isArray()) {
            List<Object> any = new ArrayList<>();
            raw.forEach(entry -> any.add(toValue(entry)));
            return any;
        }
        if (raw.isObject()) {
            if (isBound(raw)) {
                Bound bound = null;
                var names = raw.fieldNames();
                while (names.hasNext()) {
                    String key = names.next();
                    double value = raw.get(key).asDouble();
                    bound = switch (key) {
                        case "gte" -> bound == null ? Bound.gte(value) : bound.andGte(value);
                        case "gt" -> bound == null ? Bound.gt(value) : bound.andGt(value);
                        case "lte" -> bound == null ? Bound.lte(value) : bound.andLte(value);
                        default -> bound == null ? Bound.lt(value) : bound.andLt(value);
                    };
                }
                return bound;
            }
            return toCondition(raw);
        }
        if (raw.isBoolean()) {
            return raw.asBoolean();
        }
        if (raw.isNumber()) {
            return raw.numberValue();
        }
        if (raw.isNull()) {
            return null;
        }
        return raw.asText();
    }

    private static boolean isBound(JsonNode raw) {
        if (raw.isEmpty()) {
            return false;
        }
        var names = raw.fieldNames();
        while (names.hasNext()) {
            if (!BOUND_KEYS.contains(names.next())) {
                return false;
            }
        }
        return true;
    }
}
