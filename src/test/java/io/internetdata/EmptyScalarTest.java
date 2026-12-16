package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * An empty string where a number or a flag belongs is the wrong type, as any other string is: Jackson
 * reads it as null, which for an optional member is an absent one and for a required one is a null
 * the member check never sees, so each is refused as an answer this client cannot read.
 */
class EmptyScalarTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String IP = "146.70.116.130";
    private static JsonNode corpus;

    @BeforeAll
    static void loadCorpus() throws IOException {
        corpus = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
    }

    private static ObjectNode served() {
        for (JsonNode c : corpus.get("lookup")) {
            if (c.get("name").asText().equals("paid-every-detail")) {
                ObjectNode body = c.get("body").deepCopy();
                body.put("ip", IP);
                return body;
            }
        }
        throw new AssertionError("no paid-every-detail in the corpus's lookup cases");
    }

    @Test
    void anEmptyStringForAFlagANumberOrACoordinateIsARetriedServerError() throws IOException {
        for (String path : List.of("is_tor", "is_hosting", "asn.asn", "location.accuracy_radius",
                "location.latitude", "location.longitude")) {
            ObjectNode body = served();
            String[] steps = path.split("\\.");
            ObjectNode owner = body;
            for (int i = 0; i < steps.length - 1; i++) {
                owner = (ObjectNode) owner.get(steps[i]);
            }
            owner.put(steps[steps.length - 1], "");
            StubHttpClient http = StubHttpClient.of(Map.of(IP,
                    StubHttpClient.Route.ok(MAPPER.writeValueAsString(body))));
            try (InternetData client = InternetData.builder().httpClient(http).apiKey("k")
                    .cacheEnabled(false).retries(1).build()) {
                InternetDataException err = assertThrows(InternetDataException.class,
                        () -> client.lookup(IP), path);
                assertEquals(ErrorKind.SERVER_ERROR, err.kind(), path);
                assertEquals(200, err.statusCode().orElseThrow(), path);
                assertEquals(2, http.calls.size(), path + ": retried");
            }
        }
    }
}
