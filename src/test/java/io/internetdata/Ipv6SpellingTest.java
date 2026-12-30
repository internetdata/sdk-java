package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Options;
import io.internetdata.middleware.RequestView;
import io.internetdata.middleware.Selectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * One IPv6 address has many spellings (zero groups written out, padded or partly compressed, upper
 * case), and a forwarded-for header can carry any of them. The cache, the shared requests, a batch
 * and the {@code allowBots} bound count the address once, under the text the corpus's {@code
 * carries} names, which the API answers as {@code ip} whatever it was sent. Against a real local
 * origin, so what reached the wire is asserted as the origin read it.
 */
class Ipv6SpellingTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Group(String carries, List<String> ips, String why) {}

    /** What the origin read: a lookup's address and agent, or a batch's body. */
    private record Seen(String ip, String agent, JsonNode batch) {}

    private HttpServer server;
    private ExecutorService serving;
    private final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
    private final Semaphore arrived = new Semaphore(0);
    private volatile CountDownLatch hold;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::answer);
        serving = Executors.newCachedThreadPool();
        server.setExecutor(serving);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        serving.shutdownNow();
    }

    // Echoes each address as asked, with the verdict of the agent sent with it, as the API does but
    // for the address's text, which here is whatever the SDK sent.
    private void answer(HttpExchange exchange) throws IOException {
        String body;
        if ("POST".equals(exchange.getRequestMethod())) {
            JsonNode sent = MAPPER.readTree(exchange.getRequestBody());
            seen.add(new Seen(null, null, sent));
            arrived.release();
            await();
            ObjectNode results = MAPPER.createObjectNode();
            for (JsonNode ip : sent.get("ips")) {
                JsonNode agent = sent.path("user_agents").get(ip.asText());
                results.set(ip.asText(), MAPPER.readTree(
                        answerFor(ip.asText(), agent == null ? null : agent.asText())));
            }
            ObjectNode out = MAPPER.createObjectNode();
            out.set("results", results);
            out.set("errors", MAPPER.createObjectNode());
            body = out.toString();
        } else {
            String raw = exchange.getRequestURI().getRawQuery();
            String agent = raw != null && raw.startsWith("user_agent=")
                    ? URLDecoder.decode(raw.substring("user_agent=".length()), StandardCharsets.UTF_8) : null;
            String path = exchange.getRequestURI().getRawPath().substring(1);
            String ip = URLDecoder.decode(path, StandardCharsets.UTF_8);
            seen.add(new Seen(ip, agent, null));
            arrived.release();
            await();
            body = answerFor(ip, agent);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void await() {
        try {
            if (hold != null) {
                hold.await(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String answerFor(String ip, String agent) {
        return StubHttpClient.answer(ip, agent == null ? null
                : "\"user_agent\": {\"agent\": \"" + agent + "\", \"kind\": \"bot\", \"verdict\": \"verified\"}");
    }

    private InternetData.Builder client() {
        return InternetData.builder().apiKey("k").retries(0)
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private static List<Group> groups() throws IOException {
        List<Group> groups = new ArrayList<>();
        JsonNode corpus = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
        for (JsonNode c : corpus.get("ipv6Spellings")) {
            groups.add(new Group(c.get("carries").asText(), texts(c.get("ips")), c.get("why").asText()));
        }
        assertTrue(!groups.isEmpty(), "the corpus holds no spellings");
        return groups;
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(node -> texts.add(node.asText()));
        return texts;
    }

    // The addresses the lookups asked for, in arrival order.
    private List<String> asked() {
        synchronized (seen) {
            return seen.stream().filter(s -> s.batch() == null).map(Seen::ip).toList();
        }
    }

    @Test
    void everySpellingOfAnAddressLooksUpAsOneRequest() throws IOException {
        for (Group group : groups()) {
            seen.clear();
            try (InternetData client = client().build()) {
                for (String ip : group.ips()) {
                    client.lookup(ip);
                }
            }
            assertEquals(List.of(group.carries()), asked(),
                    group.carries() + " (" + group.why() + "): " + group.ips().size() + " spellings");
        }
    }

    @Test
    void spellingsLookedUpAtOnceShareOneRequest() throws Exception {
        for (Group group : groups()) {
            seen.clear();
            hold = new CountDownLatch(1);
            try (InternetData client = client().build()) {
                List<CompletableFuture<Result>> lookups = new ArrayList<>();
                for (String ip : group.ips()) {
                    lookups.add(client.lookupAsync(ip));
                }
                assertTrue(arrived.tryAcquire(10, TimeUnit.SECONDS), group.carries() + ": no request arrived");
                hold.countDown();
                for (CompletableFuture<Result> lookup : lookups) {
                    lookup.get(10, TimeUnit.SECONDS);
                }
            }
            arrived.drainPermits();
            assertEquals(List.of(group.carries()), asked(),
                    group.carries() + ": " + group.ips().size() + " spellings at once");
        }
    }

    @Test
    void aBatchOfSpellingsSendsTheAddressOnceAndAnswersEachSpelling() throws IOException {
        for (Group group : groups()) {
            seen.clear();
            LinkedHashMap<String, BatchResult> got;
            try (InternetData client = client().build()) {
                got = client.lookupBatch(group.ips());
            }
            List<String> sent = new ArrayList<>();
            seen.forEach(s -> s.batch().get("ips").forEach(ip -> sent.add(ip.asText())));
            assertEquals(List.of(group.carries()), sent, group.carries() + ": the batch's addresses");
            assertEquals(group.ips(), new ArrayList<>(got.keySet()),
                    group.carries() + ": each spelling as passed");
            for (String ip : group.ips()) {
                assertEquals(group.carries(), got.get(ip).orElseThrow().ip(), ip + ": its answer");
            }
        }
    }

    @Test
    void aBatchNamesTheAgentUnderTheAddressItSends() throws IOException {
        for (Group group : groups()) {
            seen.clear();
            String spelled = group.ips().get(group.ips().size() - 1);
            Map<String, BatchResult> got;
            try (InternetData client = client().build()) {
                got = client.lookupBatch(group.ips(),
                        new BatchOptions().userAgents(Map.of(spelled, "Googlebot")));
            }
            // The address with its agent and without one are two entries, so two requests.
            Map<String, String> named = new HashMap<>();
            seen.forEach(s -> {
                assertEquals(List.of(group.carries()), texts(s.batch().get("ips")), group.carries() + ": ips");
                s.batch().path("user_agents").fields()
                        .forEachRemaining(e -> named.put(e.getKey(), e.getValue().asText()));
            });
            assertEquals(Map.of(group.carries(), "Googlebot"), named, group.carries() + ": user_agents");
            assertEquals("Googlebot", got.get(spelled).orElseThrow().userAgent().orElseThrow().getAgent(),
                    spelled + ": the verdict for its agent");
        }
    }

    private record Req(String forwardedFor, String userAgent) {}

    private static final Selectors<Req> SELECT = new Selectors<>(
            request -> new RequestView(name -> "X-Forwarded-For".equals(name) ? request.forwardedFor() : null,
                    () -> "198.51.100.7"));

    @Test
    void everySpellingOfAnAddressSharesOneBoundOfFourAgents() throws IOException {
        for (Group group : groups()) {
            seen.clear();
            try (InternetData client = client().build()) {
                Core<Req> core = new Core<>(new Options<Req>().client(client).allowBots(true)
                        .blockCondition(Map.of("is_vpn", true))
                        .onMissingField(Options.OnMissingField.IGNORE)
                        .ipSelector(SELECT.forwardedFor(0)).onWarn(warning -> { }),
                        Req::forwardedFor, Req::userAgent);
                // An agent of its own for each spelling, so only the bound, not the cache, holds one back.
                for (int spelling = 0; spelling < group.ips().size(); spelling++) {
                    for (int n = 1; n <= 5; n++) {
                        core.evaluate(new Req(group.ips().get(spelling),
                                "Mozilla/5.0 (compatible; Examplebot/" + spelling + "." + n + ")"));
                    }
                }
            }
            assertEquals(Core.MAX_AGENTS_PER_ADDRESS, agentsSent(),
                    group.carries() + ": agents that reached the origin from "
                            + group.ips().size() + " spellings");
        }
    }

    @Test
    void anIpv4MappedSpellingSharesTheBoundOfTheIpv4AddressItCarries() throws IOException {
        try (InternetData client = client().build()) {
            Core<Req> core = new Core<>(new Options<Req>().client(client).allowBots(true)
                    .blockCondition(Map.of("is_vpn", true))
                    .onMissingField(Options.OnMissingField.IGNORE).onWarn(warning -> { }),
                    Req::forwardedFor, Req::userAgent);
            List<String> spellings = List.of("::ffff:8.8.8.8", "8.8.8.8", "0:0:0:0:0:ffff:808:808");
            for (int spelling = 0; spelling < spellings.size(); spelling++) {
                for (int n = 1; n <= 5; n++) {
                    core.evaluate(new Req(spellings.get(spelling),
                            "Mozilla/5.0 (compatible; Examplebot/" + spelling + "." + n + ")"));
                }
            }
        }
        assertEquals(Core.MAX_AGENTS_PER_ADDRESS, agentsSent());
    }

    private long agentsSent() {
        synchronized (seen) {
            return seen.stream().filter(s -> s.agent() != null).count();
        }
    }

    // RFC 5952's text, case by case: the first of two longest runs, and no run for a single group.
    @Test
    void theCanonicalTextIsRfc5952s() {
        Map<String, String> want = new LinkedHashMap<>();
        want.put("2001:db8:0:0:1:0:0:1", "2001:db8::1:0:0:1");
        want.put("2001:0:0:1:0:0:0:1", "2001:0:0:1::1");
        want.put("2001:db8:0:1:1:1:1:1", "2001:db8:0:1:1:1:1:1");
        want.put("0:0:0:0:0:0:0:0", "::");
        want.put("0:0:0:0:0:0:0:1", "::1");
        want.put("1:0:0:0:0:0:0:0", "1::");
        want.put("::0001", "::1");
        want.put("ABCD:EF01:2345:6789:ABCD:EF01:2345:6789",
                "abcd:ef01:2345:6789:abcd:ef01:2345:6789");
        want.put("64:ff9b::1.2.3.4", "64:ff9b::102:304");
        want.put("1.2.3.4", "1.2.3.4");
        want.put("not an address", "not an address");
        want.put("1:2:3:4:5:6:7::8", "1:2:3:4:5:6:7::8");
        want.put("2606:4700:4700:0:0:0:0:1111%eth0", "2606:4700:4700:0:0:0:0:1111%eth0");
        want.forEach((ip, text) -> assertEquals(text, Bogon.canonical(ip), ip));
    }

    // "::" stands for at least one group. A text where it stands for none is no address, which the API
    // refuses, so it is neither answered here as private nor looked up as the address beside it.
    @Test
    void aDoubleColonStandingForNoGroupIsNoAddress() {
        List<String> texts = List.of("1:2:3:4::5:6:7:8", "1:2:3:4:5:6:7::8", "0:0:0:0::0:0:0:1",
                "fe80:0:0:0::0:0:0:1%eth0", "0:0:0:0:0::ffff:10.0.0.1", "1:2:3:4:5:6::1.2.3.4");
        try (InternetData client = client().build()) {
            for (String text : texts) {
                assertFalse(client.isBogon(text), text);
                InternetDataException e = assertThrows(InternetDataException.class, () -> client.lookup(text), text);
                assertEquals(ErrorKind.BAD_REQUEST, e.kind(), text);
                assertTrue(e.statusCode().isEmpty(), text);
            }
            assertEquals(List.of(), new ArrayList<>(seen));
            // A batch sends such an entry as passed, for the API to refuse.
            client.lookupBatch(List.of("0:0:0:0::0:0:0:1"));
        }
        assertEquals(List.of("0:0:0:0::0:0:0:1"), texts(seen.get(0).batch().get("ips")));
        assertTrue(Bogon.isBogon("0:0:0::0:0:0:1"), "one group left for the run");
    }

    @Test
    void aBogonIsAnsweredLocallyWithTheAddressAsPassed() {
        String spelled = "FD00:0:0:0:0:0:0:1";
        try (InternetData client = client().build()) {
            Result result = client.lookup(spelled);
            LinkedHashMap<String, BatchResult> batch = client.lookupBatch(List.of(spelled));

            assertEquals(List.of(), new ArrayList<>(seen));
            assertTrue(result.isBogon());
            assertEquals(spelled, result.ip());
            assertEquals(spelled, batch.get(spelled).orElseThrow().ip());
        }
    }
}
