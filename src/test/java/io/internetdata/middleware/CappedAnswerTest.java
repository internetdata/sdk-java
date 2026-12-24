package io.internetdata.middleware;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.internetdata.CappedAnswerException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The corpus's {@code middleware.capped} case: a capped answer is a failed lookup to a middleware. It
 * fails open with nothing attached, or refuses under {@code failClosed}, and logs at error level
 * naming {@code quota_exceeded} at most once a minute per middleware, however many requests fail
 * open. So does its {@code middleware.quotaSpent} twin, a key past its quota refused with a 429 and
 * no answer, which shares the minute. A refused key and a failure that passes by itself keep minutes
 * of their own, which {@code FailedLookupTest} covers from the corpus. Every minute is counted on a
 * clock moved by hand, so the tests wait for nothing.
 */
class CappedAnswerTest {
    private static final String IP = "146.70.116.130";

    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Logger jul = Logger.getLogger("io.internetdata");
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };
    private HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private JsonNode capped;
    private JsonNode spent;
    private Level before;

    // What the server answers with: the capped answer, the spent quota's 429, or a bare status.
    private volatile String failure = "capped";

    @BeforeEach
    void serveTheCappedAnswer() throws IOException {
        JsonNode middleware = new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile())
                .get("middleware");
        capped = middleware.get("capped");
        spent = middleware.get("quotaSpent");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            int status = 200;
            String text = capped.get("body").toString();
            if (failure.equals("spent")) {
                status = spent.get("status").asInt();
                text = spent.get("body").toString();
                spent.get("headers").properties().forEach(header ->
                        exchange.getResponseHeaders().add(header.getKey(), header.getValue().asText()));
            } else if (!failure.equals("capped")) {
                status = Integer.parseInt(failure);
                text = "{\"error\":\"internal error\"}";
            }
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        before = jul.getLevel();
        jul.setLevel(Level.ALL);
        jul.addHandler(handler);
    }

    @AfterEach
    void stop() {
        jul.removeHandler(handler);
        jul.setLevel(before);
        server.stop(0);
    }

    private Core<String> core(boolean failClosed, AtomicLong clock) {
        Options<String> options = new Options<String>()
                .apiKey("test-key")
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .failClosed(failClosed)
                .blockCondition(java.util.Map.of("is_vpn", true));
        return new Core<>(options, request -> request, null, clock::get);
    }

    // A fresh address each time, so a cached answer never stands in for the server's.
    private static String address(int n) {
        return "146.70.116." + n;
    }

    @Test
    void aCappedLookupFailsOpenWithNothingAttachedAndLogsOncePerMinute() {
        AtomicLong clock = new AtomicLong();
        Core<String> core = core(false, clock);
        JsonNode expect = capped.get("expect");

        for (int i = 0; i < 25; i++) {
            Lookup lookup = core.evaluate(IP);
            assertEquals(expect.get("attached").asBoolean(), lookup.result().isPresent(), "nothing attached");
            assertFalse(lookup.isBlocked(), "fail-open calls next");
            assertTrue(lookup.error().orElseThrow() instanceof CappedAnswerException.ForAddress);
            assertEquals("quota_exceeded", lookup.error().orElseThrow().kind().name().toLowerCase());
        }
        assertEquals(1, requests.get(), "a capped answer is cached for a minute, so one request");
        assertEquals(1, logged.size(), "one log line however many requests fail open");
        LogRecord line = logged.get(0);
        assertEquals(expect.get("log").get("level").asText(), line.getLevel() == Level.SEVERE ? "error" : "?");
        assertTrue(line.getMessage().contains(expect.get("log").get("names").asText()), line.getMessage());

        clock.addAndGet(Duration.ofSeconds(60).toNanos() - 1);
        core.evaluate(IP);
        assertEquals(1, logged.size(), "still within the minute a nanosecond before it ends");

        clock.addAndGet(1);
        core.evaluate(IP);
        assertEquals(2, logged.size(), "logged again once the minute is over");
        assertTrue(logged.get(1).getMessage().contains("quota_exceeded"));
    }

    @Test
    void failClosedRefusesACappedLookupAndLogsToo() {
        Core<String> core = core(true, new AtomicLong());
        assertEquals("refuse", capped.get("expect").get("failClosed").asText());

        Lookup lookup = core.evaluate(IP);

        assertTrue(lookup.isBlocked(), "failClosed refuses");
        assertTrue(lookup.result().isEmpty(), "nothing attached");
        assertEquals(1, logged.size());
        assertTrue(logged.get(0).getMessage().contains("quota_exceeded"));
    }

    @Test
    void eachMiddlewareLogsOnItsOwnMinute() {
        AtomicLong clock = new AtomicLong();
        Core<String> first = core(false, clock);
        Core<String> second = core(false, clock);

        first.evaluate(IP);
        second.evaluate(IP);

        assertEquals(2, logged.size(), "the once-a-minute bound is per middleware instance");
    }

    @Test
    void aSpentQuotaFailsOpenWithNothingAttachedAndLogsOncePerMinute() {
        failure = "spent";
        assertEquals(429, spent.get("status").asInt());
        assertEquals(0, spent.get("headers").size(), "a 429 with no Retry-After is the spent quota");
        AtomicLong clock = new AtomicLong();
        Core<String> core = core(false, clock);
        JsonNode expect = spent.get("expect");

        for (int i = 0; i < 25; i++) {
            Lookup lookup = core.evaluate(address(i));
            assertEquals(expect.get("failOpen").get("attached").asBoolean(), lookup.result().isPresent(),
                    "nothing attached");
            assertEquals(expect.get("failOpen").get("passes").asBoolean(), !lookup.isBlocked(),
                    "fail-open calls next");
            assertEquals("quota_exceeded", lookup.error().orElseThrow().kind().name().toLowerCase());
            assertEquals(429, lookup.error().orElseThrow().statusCode().orElseThrow());
        }
        assertEquals(25, requests.get(), "a spent quota is asked each time and never retried");
        assertEquals(1, logged.size(), "one log line however many requests fail open");
        LogRecord line = logged.get(0);
        assertEquals(expect.get("log").get("level").asText(),
                line.getLevel() == Level.SEVERE ? "error" : "?");
        assertTrue(line.getMessage().contains(expect.get("log").get("names").asText()), line.getMessage());
        assertEquals(60, expect.get("log").get("atMostPerSeconds").asInt());

        clock.addAndGet(Duration.ofSeconds(60).toNanos() - 1);
        core.evaluate(address(30));
        assertEquals(1, logged.size(), "still within the minute a nanosecond before it ends");

        clock.addAndGet(1);
        core.evaluate(address(31));
        assertEquals(2, logged.size(), "logged again once the minute is over");
        assertTrue(logged.get(1).getMessage().contains("quota_exceeded"));
    }

    @Test
    void failClosedRefusesASpentQuotaAndLogsToo() {
        failure = "spent";
        Core<String> core = core(true, new AtomicLong());
        assertFalse(spent.get("expect").get("failClosed").get("passes").asBoolean());

        Lookup lookup = core.evaluate(IP);

        assertTrue(lookup.isBlocked(), "failClosed refuses");
        assertTrue(lookup.result().isEmpty(), "nothing attached");
        assertEquals(1, logged.size());
        assertTrue(logged.get(0).getMessage().contains("quota_exceeded"));
    }

    @Test
    void aCappedAnswerAndASpentQuotaShareTheMinute() {
        AtomicLong clock = new AtomicLong();
        Core<String> core = core(false, clock);

        core.evaluate(address(1));
        failure = "spent";
        clock.addAndGet(Duration.ofSeconds(5).toNanos());
        core.evaluate(address(2));
        assertEquals(1, logged.size(), "a spent quota after a capped answer, inside the minute");

        clock.set(Duration.ofSeconds(60).toNanos());
        core.evaluate(address(3));
        assertEquals(2, logged.size(), "a spent quota after the minute");
        failure = "capped";
        clock.addAndGet(Duration.ofSeconds(5).toNanos());
        core.evaluate(address(4));
        assertEquals(2, logged.size(), "and a capped answer after that one, inside its minute");
    }

    @Test
    void aFailureThatIsNotQuotaExceededIsNoQuotaLine() {
        failure = "500";
        Core<String> core = core(false, new AtomicLong());

        Lookup lookup = core.evaluate(IP);

        assertEquals(io.internetdata.ErrorKind.SERVER_ERROR, lookup.error().orElseThrow().kind());
        assertFalse(lookup.isBlocked());
        assertEquals(1, logged.size());
        assertEquals(Level.WARNING, logged.get(0).getLevel());
        assertTrue(logged.get(0).getMessage().contains("server_error"), logged.get(0).getMessage());
        assertFalse(logged.get(0).getMessage().contains("quota_exceeded"), logged.get(0).getMessage());
    }

    // A spent quota, a refused key and a failure that passes each have a minute of their own, so one
    // never holds back another, and the two kinds that share a minute share its one line.
    @Test
    void eachKindOfFailureKeepsAMinuteOfItsOwn() {
        AtomicLong clock = new AtomicLong();
        Core<String> core = core(false, clock);
        int n = 0;
        for (String status : List.of("401", "503", "spent", "403", "500")) {
            failure = status;
            core.evaluate(address(n++));
        }
        assertEquals(List.of("unauthorized", "server_error", "quota_exceeded"), named());

        clock.addAndGet(Duration.ofSeconds(60).toNanos() - 1);
        failure = "401";
        core.evaluate(address(n++));
        failure = "503";
        core.evaluate(address(n++));
        assertEquals(3, logged.size(), "still within the minute a nanosecond before it ends");

        clock.addAndGet(1);
        failure = "403";
        core.evaluate(address(n++));
        failure = "503";
        core.evaluate(address(n++));
        assertEquals(List.of("unauthorized", "server_error", "quota_exceeded", "forbidden", "server_error"), named());
    }

    // The kind each logged line names.
    private List<String> named() {
        return logged.stream().map(line -> line.getMessage().replaceAll("^internetdata: (a lookup raised )?([a-z_]+).*", "$2"))
                .toList();
    }
}
