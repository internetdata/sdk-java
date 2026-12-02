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
 * open. The minute is counted on a clock moved by hand, so the test waits for nothing.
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
    private Level before;

    @BeforeEach
    void serveTheCappedAnswer() throws IOException {
        capped = new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile())
                .get("middleware").get("capped");
        byte[] body = capped.get("body").toString().getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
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
}
