package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.internetdata.middleware.Condition;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import io.internetdata.model.IspproxyDetail;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@code is_ispproxy} and {@code ispproxy}, a paid plan's members beside the datacenter and mobile
 * proxy ones: an ISP proxy is a proxy server in a datacenter, on address space an internet service
 * provider registers or announces. A free answer lacks both and reads them absent, a bogon carries
 * both empty, and a condition on the flag works as one on {@code is_dcproxy} does.
 */
class IspproxyTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String IP = "146.70.116.130";
    private static JsonNode corpus;

    @BeforeAll
    static void loadCorpus() throws IOException {
        corpus = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
    }

    // The corpus's paid answer carrying every detail, its ISP proxy populated.
    private static ObjectNode served(boolean isIspproxy) {
        for (JsonNode c : corpus.get("lookup")) {
            if (c.get("name").asText().equals("paid-every-detail")) {
                ObjectNode body = c.get("body").deepCopy();
                body.put("ip", IP);
                body.put("is_ispproxy", isIspproxy);
                if (!isIspproxy) {
                    body.putObject("ispproxy");
                }
                return body;
            }
        }
        throw new AssertionError("no paid-every-detail in the corpus's lookup cases");
    }

    private static InternetData serving(ObjectNode body) throws IOException {
        StubHttpClient http = StubHttpClient.of(Map.of(body.get("ip").asText(),
                StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
        return InternetData.builder().httpClient(http).apiKey("k").cacheEnabled(false).retries(0).build();
    }

    @Test
    void aServedIspproxyIsATypedMemberOfEachAnswer() throws IOException {
        ObjectNode body = served(true);
        String entry = MAPPER.writeValueAsString(body);
        StubHttpClient http = StubHttpClient.of(Map.of(IP, StubHttpClient.Route.ok(entry),
                "myip", StubHttpClient.Route.ok(entry))).answeringBatchWith(StubHttpClient.Route.ok(
                        "{\"results\": {\"" + IP + "\": " + entry + "}, \"errors\": {}}"));
        try (InternetData client = InternetData.builder().httpClient(http).apiKey("k").cacheEnabled(false).build()) {
            for (Result result : List.of(client.lookup(IP), client.myIp(),
                    client.lookupBatch(List.of(IP)).get(IP).orElseThrow())) {
                assertEquals(true, result.isIspproxy().orElseThrow());
                IspproxyDetail detail = result.ispproxy().orElseThrow();
                assertEquals("proxyco", detail.getProvider());
                assertEquals("ProxyCo", detail.getProviderName());
                assertEquals("2026-09-05", detail.getFirstSeen());
                assertEquals("2026-11-20", detail.getLastSeen());
                assertEquals(IspproxyDetail.ConfidenceEnum.MEDIUM, detail.getConfidence());
                assertTrue(detail.getConfidence().isKnown());
                assertEquals("webshare", result.dcproxy().orElseThrow().getProvider());
            }
        }
    }

    // A value the API adds reads as itself, as every enum here does, never failing the call.
    @Test
    void aConfidenceIsReadAsServedAndAnUnknownOneIsNotAnError() throws IOException {
        for (String confidence : List.of("high", "low", "certain")) {
            ObjectNode body = served(true);
            ((ObjectNode) body.get("ispproxy")).put("confidence", confidence);
            try (InternetData client = serving(body)) {
                IspproxyDetail.ConfidenceEnum read = client.lookup(IP).ispproxy().orElseThrow().getConfidence();
                assertEquals(confidence, read.getValue());
                assertEquals(!confidence.equals("certain"), read.isKnown(), confidence);
            }
        }
    }

    // Its days are checked as a datacenter proxy's are: RFC 3339's full-date on a real day, or the
    // answer is a retried server error, the batch's entry the address's failure alone.
    @Test
    void aSeenDayIsAFullDateAsADatacenterProxysIs() throws IOException {
        for (String member : List.of("first_seen", "last_seen")) {
            for (String value : List.of(" 2026-10-05", "2026-10-05T10:00:00Z", "2026-02-30", "2026-10-5", "x", "")) {
                for (String proxy : List.of("ispproxy", "dcproxy")) {
                    ObjectNode body = served(true);
                    ((ObjectNode) body.get(proxy)).put(member, value);
                    String label = proxy + "." + member + " = '" + value + "'";
                    StubHttpClient http = StubHttpClient.of(Map.of(IP,
                            StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
                    try (InternetData client = InternetData.builder().httpClient(http).apiKey("k")
                            .cacheEnabled(false).retries(1).build()) {
                        InternetDataException err = assertThrows(InternetDataException.class,
                                () -> client.lookup(IP), label);
                        assertEquals(ErrorKind.SERVER_ERROR, err.kind(), label);
                        assertEquals(200, err.statusCode().orElseThrow(), label);
                        assertEquals(2, http.calls.size(), label + ": retried");
                    }
                }
            }
        }
        ObjectNode leap = served(true);
        ((ObjectNode) leap.get("ispproxy")).put("first_seen", "2024-02-29");
        try (InternetData client = serving(leap)) {
            assertEquals("2024-02-29", client.lookup(IP).ispproxy().orElseThrow().getFirstSeen());
        }
    }

    @Test
    void aFreeAnswerReadsTheFlagAndItsDetailAbsent() throws IOException {
        ObjectNode free = (ObjectNode) MAPPER.readTree(StubHttpClient.answer(IP));
        try (InternetData client = serving(free)) {
            Result result = client.lookup(IP);

            assertTrue(result.isIspproxy().isEmpty());
            assertTrue(result.ispproxy().isEmpty());
            assertTrue(result.isDcproxy().isEmpty());
            assertTrue(result.dcproxy().isEmpty());
            assertEquals(IP, result.ip());
        }
    }

    @Test
    void aFalseFlagReadsFalseWithAnEmptyDetail() throws IOException {
        try (InternetData client = serving(served(false))) {
            Result result = client.lookup(IP);

            assertEquals(false, result.isIspproxy().orElseThrow());
            IspproxyDetail detail = result.ispproxy().orElseThrow();
            assertEquals(null, detail.getProvider());
            assertEquals(null, detail.getConfidence());
        }
    }

    @Test
    void aBogonCarriesTheFlagFalseAndTheDetailEmpty() {
        try (InternetData client = InternetData.builder().httpClient(StubHttpClient.of(Map.of())).build()) {
            Result bogon = client.lookup("10.0.0.7");

            assertEquals(false, bogon.isIspproxy().orElseThrow());
            IspproxyDetail detail = bogon.ispproxy().orElseThrow();
            assertNotNull(detail);
            assertEquals(null, detail.getProvider());
            assertEquals(null, detail.getConfidence());
            List<Map<String, Object>> conditions = List.of(Map.of("is_ispproxy", true));
            assertFalse(Condition.matches(conditions, bogon));
            assertEquals(List.of(), Condition.missingMembers(conditions, bogon));
        }
    }

    // A condition on the flag is refused from an ISP proxy's address and passes another visitor's,
    // and over a free answer, which lacks the member, it is a plan gap and blocks nothing.
    @Test
    void anIspproxyConditionMatchesAServedTrueAndAFreeBodyIsAPlanGap() throws IOException {
        ObjectNode proxy = served(true);
        proxy.put("ip", "66.249.66.1");
        ObjectNode visitor = served(false);
        visitor.put("ip", "45.83.91.1");
        StubHttpClient http = StubHttpClient.of(Map.of(
                "66.249.66.1", StubHttpClient.Route.ok(MAPPER.writeValueAsString(proxy)),
                "45.83.91.1", StubHttpClient.Route.ok(MAPPER.writeValueAsString(visitor)),
                "8.8.4.4", StubHttpClient.Route.ok(StubHttpClient.answer("8.8.4.4"))));
        List<String> warnings = new ArrayList<>();
        try (InternetData client = InternetData.builder().httpClient(http).apiKey("k")
                .cacheEnabled(false).retries(0).build()) {
            Core<String> core = new Core<>(new Options<String>().client(client)
                    .blockCondition(Map.of("is_ispproxy", true)).onWarn(warnings::add), request -> request);

            Lookup refused = core.evaluate("66.249.66.1");
            assertTrue(refused.isBlocked());
            assertEquals(true, refused.result().orElseThrow().isIspproxy().orElseThrow());
            assertEquals(List.of(), warnings);

            Lookup passed = core.evaluate("45.83.91.1");
            assertFalse(passed.isBlocked());
            assertEquals(false, passed.result().orElseThrow().isIspproxy().orElseThrow());

            Lookup free = core.evaluate("8.8.4.4");
            assertFalse(free.isBlocked());
            assertTrue(free.result().orElseThrow().isIspproxy().isEmpty());
            assertEquals(List.of("is_ispproxy"),
                    Condition.missingMembers(List.of(Map.of("is_ispproxy", true)), free.result().orElseThrow()));
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains("is_ispproxy"), warnings.get(0));

            List<Map<String, Object>> detail = List.of(Map.of("ispproxy", Map.of("confidence", "medium")));
            assertTrue(Condition.matches(detail, refused.result().orElseThrow()));
            assertFalse(Condition.matches(detail, passed.result().orElseThrow()));
        }
    }
}
