package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.internetdata.model.ProxyDetail;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * How a residential or mobile proxy matched: {@code address}, this address itself, or {@code block},
 * another address in its IPv6 /64. A datacenter proxy shares the type and never has it.
 */
class ProxyMatchTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String IP = "146.70.116.130";
    private static JsonNode corpus;

    @BeforeAll
    static void loadCorpus() throws IOException {
        corpus = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
    }

    // The corpus's paid answer carrying every detail, with a match on each proxy that has one.
    private static ObjectNode served() {
        for (JsonNode c : corpus.get("lookup")) {
            if (c.get("name").asText().equals("paid-every-detail")) {
                ObjectNode body = c.get("body").deepCopy();
                body.put("ip", IP);
                ((ObjectNode) body.get("resproxy")).put("match", "address");
                ((ObjectNode) body.get("mobproxy")).put("match", "block");
                return body;
            }
        }
        throw new AssertionError("no paid-every-detail in the corpus's lookup cases");
    }

    private static InternetData serving(StubHttpClient http) {
        return InternetData.builder().httpClient(http).apiKey("k").cacheEnabled(false).retries(0).build();
    }

    private static StubHttpClient answering(ObjectNode body) throws IOException {
        return StubHttpClient.of(Map.of(IP, StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
    }

    @Test
    void theMatchIsATypedMemberOfTheResidentialAndMobileDetails() throws IOException {
        String entry = MAPPER.writeValueAsString(served());
        StubHttpClient http = StubHttpClient.of(Map.of(IP, StubHttpClient.Route.ok(entry),
                "myip", StubHttpClient.Route.ok(entry))).answeringBatchWith(StubHttpClient.Route.ok(
                        "{\"results\": {\"" + IP + "\": " + entry + "}, \"errors\": {}}"));
        try (InternetData client = serving(http)) {
            for (Result result : List.of(client.lookup(IP), client.myIp(),
                    client.lookupBatch(List.of(IP)).get(IP).orElseThrow())) {
                assertEquals(ProxyDetail.MatchEnum.ADDRESS, result.resproxy().orElseThrow().getMatch());
                assertEquals(ProxyDetail.MatchEnum.BLOCK, result.mobproxy().orElseThrow().getMatch());
                assertNull(result.dcproxy().orElseThrow().getMatch());
            }
        }
    }

    @Test
    void aMatchTheApiAddsReadsAsServed() throws IOException {
        ObjectNode body = served();
        ((ObjectNode) body.get("resproxy")).put("match", "range");
        try (InternetData client = serving(answering(body))) {
            ProxyDetail.MatchEnum match = client.lookup(IP).resproxy().orElseThrow().getMatch();
            assertEquals("range", match.getValue());
            assertEquals(false, match.isKnown());
        }
    }

    @Test
    void aMatchThatIsNullOrNoStringIsRefused() throws IOException {
        for (String wrong : List.of("null", "1", "true", "{}", "[\"address\"]")) {
            for (String proxy : List.of("resproxy", "mobproxy")) {
                ObjectNode body = served();
                ((ObjectNode) body.get(proxy)).set("match", MAPPER.readTree(wrong));
                try (InternetData client = serving(answering(body))) {
                    InternetDataException e = assertThrows(InternetDataException.class, () -> client.lookup(IP),
                            proxy + ".match = " + wrong);
                    assertEquals(ErrorKind.SERVER_ERROR, e.kind(), proxy + ".match = " + wrong);
                }
            }
        }
    }

    @Test
    void anAnswerWithoutAMatchReadsItAsNull() throws IOException {
        ObjectNode body = served();
        ((ObjectNode) body.get("resproxy")).remove("match");
        try (InternetData client = serving(answering(body))) {
            assertTrue(client.lookup(IP).resproxy().isPresent());
            assertNull(client.lookup(IP).resproxy().orElseThrow().getMatch());
        }
    }
}
