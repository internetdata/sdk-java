package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

/**
 * {@code POST /batch} reads at most 512 KB and refuses a longer body whole, with a 413, so a batch
 * is chunked by its bytes as well as its count: over-long lines cost only their own entries.
 */
class BatchBodyLimitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int LIMIT = 512 * 1024;

    // The length of every body the stub was sent.
    private final List<Integer> sizes = new CopyOnWriteArrayList<>();
    private HttpServer api;
    private ObjectNode answer;

    // Answers as the API does: a body past the limit is refused whole, text that is no address gets
    // its own 400, and each address its own answer.
    @BeforeEach
    void serve() throws IOException {
        JsonNode corpus = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
        answer = corpus.get("lookup").get(0).get("body").deepCopy();
        api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/batch", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            sizes.add(body.length);
            int status = 200;
            String reply = "{\"error\": \"request body too large\"}";
            if (body.length > LIMIT) {
                status = 413;
            } else {
                ObjectNode answers = MAPPER.createObjectNode();
                ObjectNode results = answers.putObject("results");
                ObjectNode errors = answers.putObject("errors");
                for (JsonNode sent : MAPPER.readTree(body).get("ips")) {
                    String ip = sent.asText();
                    if (ip.matches("[0-9.]+")) {
                        results.set(ip, answer.deepCopy().put("ip", ip));
                    } else {
                        errors.putObject(ip).put("status", 400).put("error", "not a valid IP address");
                    }
                }
                reply = MAPPER.writeValueAsString(answers);
            }
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        api.start();
    }

    @AfterEach
    void stop() {
        api.stop(0);
    }

    private InternetData client() {
        return InternetData.builder().baseUrl("http://127.0.0.1:" + api.getAddress().getPort()).apiKey("k")
                .retries(0).build();
    }

    private static List<String> addresses(int count) {
        return IntStream.range(0, count).mapToObj(i -> "146.70." + (i / 250) + "." + (i % 250 + 1)).toList();
    }

    private static List<String> answered(Map<String, BatchResult> answers, List<String> ips) {
        return ips.stream().filter(ip -> answers.get(ip).isSuccess()).toList();
    }

    @Test
    void overLongLinesCostOnlyTheirOwnEntries() {
        List<String> good = addresses(940);
        List<String> junk = IntStream.range(0, 60).mapToObj(i -> String.format("%02d-", i) + "x".repeat(8997))
                .toList();
        List<String> asked = new ArrayList<>(good.subList(0, 500));
        asked.addAll(junk);
        asked.addAll(good.subList(500, 940));

        try (InternetData client = client()) {
            Map<String, BatchResult> answers = client.lookupBatch(asked);

            assertEquals(asked, List.copyOf(answers.keySet()), "the order asked");
            assertEquals(940, answered(answers, good).size());
            for (String line : junk) {
                assertEquals(400, answers.get(line).error().orElseThrow().statusCode().orElseThrow(),
                        "a line that fits is judged by the API");
            }
            assertTrue(sizes.stream().allMatch(size -> size <= LIMIT), sizes.toString());
        }
    }

    @Test
    void aLineNoBodyCanHoldIsSentAloneAndTheRefusalIsItsOwn() {
        String huge = "x".repeat(600_000);
        try (InternetData client = client()) {
            Map<String, BatchResult> answers = client.lookupBatch(List.of("8.8.8.8", huge, "1.1.1.1"));

            assertTrue(answers.get("8.8.8.8").isSuccess());
            assertTrue(answers.get("1.1.1.1").isSuccess());
            InternetDataException refused = answers.get(huge).error().orElseThrow();
            assertEquals(413, refused.statusCode().orElseThrow());
            assertEquals(ErrorKind.BAD_REQUEST, refused.kind());
            assertEquals(1, sizes.stream().filter(size -> size > LIMIT).count(), sizes.toString());
        }
    }

    // The answer is keyed by each line as sent, and Jackson refuses a name past 50,000 characters
    // unless told otherwise.
    @Test
    void aLineTooLongForAMemberNameFailsAloneToo() {
        String line = "x".repeat(60_000);
        try (InternetData client = client()) {
            Map<String, BatchResult> answers = client.lookupBatch(List.of("8.8.8.8", line, "1.1.1.1"));

            assertTrue(answers.get("8.8.8.8").isSuccess(), answers.get("8.8.8.8").toString());
            assertTrue(answers.get("1.1.1.1").isSuccess(), answers.get("1.1.1.1").toString());
            assertEquals(400, answers.get(line).error().orElseThrow().statusCode().orElseThrow());
            assertEquals(1, sizes.size(), sizes.toString());
        }
    }

    // No request can hold such an agent, so one for the whole batch is refused here, once, rather
    // than by the API once for every address.
    @Test
    void aUserAgentNoBodyCanHoldIsRefusedOnceWithNothingSent() {
        List<String> ips = addresses(20);
        try (InternetData client = client()) {
            Map<String, BatchResult> answers = client.lookupBatch(ips,
                    new BatchOptions().userAgent("a".repeat(LIMIT)));

            assertEquals(List.of(), sizes, "nothing is sent");
            InternetDataException first = answers.get(ips.get(0)).error().orElseThrow();
            assertEquals(ErrorKind.BAD_REQUEST, first.kind());
            assertTrue(first.getMessage().contains("user agent is too long"), first.getMessage());
            ips.forEach(ip -> assertSame(first, answers.get(ip).error().orElseThrow(), ip));
        }
    }

    // An address with an agent of its own that fits still goes, and a bogon needs no request.
    @Test
    void anAgentTooLongCostsOnlyTheAddressesThatWouldCarryIt() {
        try (InternetData client = client()) {
            Map<String, BatchResult> answers = client.lookupBatch(List.of("8.8.8.8", "1.1.1.1", "10.0.0.1"),
                    new BatchOptions().userAgent("a".repeat(LIMIT)).userAgents(Map.of("1.1.1.1", "curl/8.0")));

            assertEquals(ErrorKind.BAD_REQUEST, answers.get("8.8.8.8").error().orElseThrow().kind());
            assertTrue(answers.get("1.1.1.1").isSuccess(), answers.get("1.1.1.1").toString());
            assertTrue(answers.get("10.0.0.1").isSuccess());
            assertEquals(1, sizes.size(), sizes.toString());
        }
    }

    // Each of these characters is six bytes or more in the body, so a count of characters would
    // not split them.
    @Test
    void theBytesAreCountedAsTheBodyEscapesThem() {
        List<String> ips = addresses(300);
        List<String> junk = IntStream.range(0, 60)
                .mapToObj(i -> i + "-" + "\u0001\uD83D\uDE00é".repeat(500)).toList();
        List<String> asked = new ArrayList<>(ips);
        asked.addAll(junk);
        try (InternetData client = client()) {
            Map<String, BatchResult> answers = client.lookupBatch(asked,
                    new BatchOptions().userAgent("\"\\\u0002".repeat(200)));

            assertEquals(300, answered(answers, ips).size());
            assertTrue(sizes.stream().allMatch(size -> size <= LIMIT), sizes.toString());
            assertTrue(sizes.size() > 1, sizes.toString());
        }
    }

    @Test
    void aBatchThatFitsStillGoesInOneRequest() {
        try (InternetData client = client()) {
            assertEquals(1000, answered(client.lookupBatch(addresses(1000)), addresses(1000)).size());
            assertEquals(1, sizes.size(), sizes.toString());
        }
    }
}
