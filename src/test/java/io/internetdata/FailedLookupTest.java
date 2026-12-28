package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * The corpus's {@code middleware.failedLookups} and {@code middleware.noKey}: a lookup that fails
 * lets the request through, so the middleware says so, at most once a minute, and one built with no
 * key says that once. Every address asked about is public, since a bogon is never looked up.
 */
class FailedLookupTest {
    private static JsonNode middleware;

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
    private Level before;

    @BeforeAll
    static void loadCorpus() throws IOException {
        middleware = new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile()).get("middleware");
    }

    @BeforeEach
    void capture() {
        before = jul.getLevel();
        jul.setLevel(Level.ALL);
        jul.addHandler(handler);
    }

    @AfterEach
    void release() {
        jul.removeHandler(handler);
        jul.setLevel(before);
    }

    // Only a header reader of the caller's own can return a lone surrogate, which has no UTF-8.
    @Test
    void anAgentHoldingALoneSurrogateIsLookedUp() {
        String ip = "66.249.66.1";
        StubHttpClient http = StubHttpClient.of(Map.of(ip, StubHttpClient.Route.ok(StubHttpClient.answer(ip))));
        try (InternetData client = InternetData.builder().httpClient(http).apiKey("k").build()) {
            Core<String> core = new Core<>(new Options<String>().allowBots(true).onWarn(message -> {})
                    .client(client), address -> address, address -> "Googlebot/2.1 \ud800");

            Lookup lookup = core.evaluate(ip);

            assertTrue(lookup.result().isPresent(), () -> String.valueOf(lookup.error()));
            assertTrue(http.calls.get(0).endsWith("user_agent=Googlebot%2F2.1%20%3F"), http.calls.toString());
        }
    }

    // Whatever else a lookup throws is a failed lookup too: let through, or refused under failClosed.
    @Test
    void aRawExceptionFromALookupFailsAsAnyFailedLookupDoes() {
        for (boolean failClosed : new boolean[] {false, true}) {
            StubHttpClient http = StubHttpClient.responding(path -> {
                throw new IllegalStateException("a transport of the caller's own");
            });
            List<String> warnings = new ArrayList<>();
            try (InternetData client = InternetData.builder().httpClient(http).apiKey("k").build()) {
                Core<String> core = new Core<>(new Options<String>().failClosed(failClosed).onWarn(warnings::add)
                        .blockCondition(Map.of("is_tor", true)).client(client), address -> address);

                Lookup lookup = core.evaluate("8.8.8.8");

                assertEquals(failClosed, lookup.isBlocked());
                assertTrue(lookup.result().isEmpty());
                assertEquals(ErrorKind.NETWORK, lookup.error().orElseThrow().kind());
                assertEquals(IllegalStateException.class, lookup.error().orElseThrow().getCause().getClass());
                assertEquals(1, warnings.size(), warnings.toString());
            }
        }
    }

    @Test
    void corpusFailedLookupsAreSaidOnceAMinute() throws IOException {
        JsonNode section = middleware.get("failedLookups");
        assertTrue(section.get("condition").get("is_vpn").asBoolean());
        for (JsonNode c : section.get("cases")) {
            for (boolean failClosed : new boolean[] {false, true}) {
                String why = c.get("name").asText() + (failClosed ? " (failClosed)" : "");
                JsonNode expect = section.get("expect").get(failClosed ? "failClosed" : "failOpen");
                HttpServer server = answering(c);
                try {
                    logged.clear();
                    List<String> warnings = new ArrayList<>();
                    Core<String> core = core(server.getAddress().getPort(), failClosed, warnings);
                    for (int i = 0; i < 25; i++) {
                        Lookup found = core.evaluate("146.70.116." + i);
                        assertEquals(expect.get("passes").asBoolean(), !found.isBlocked(), why);
                        assertTrue(found.result().isEmpty(), why);
                        assertTrue(found.error().isPresent(), why);
                    }
                    assertSaid(c.get("status").asInt(), c.get("log"), failClosed, warnings, why);
                } finally {
                    server.stop(0);
                }
            }
        }
    }

    // One clock for both, so a site is told once a minute that nobody is being checked.
    @Test
    void aWrongBaseUrlSharesTheRefusedKeysMinute() throws IOException {
        AtomicInteger asked = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(asked.getAndIncrement() == 0 ? 404 : 401, -1);
            exchange.close();
        });
        server.start();
        try {
            List<String> warnings = new ArrayList<>();
            Core<String> core = core(server.getAddress().getPort(), false, warnings);
            core.evaluate("146.70.116.1");
            core.evaluate("146.70.116.2");

            assertEquals(2, asked.get());
            assertEquals(1, logged.size(), "one line for the two");
            assertEquals(notTheApi("let through"), logged.get(0).getMessage());
            assertEquals(List.of(), warnings);
        } finally {
            server.stop(0);
        }
    }

    // Nothing answers here, so the lookup is a network failure.
    @Test
    void aLookupThatReachesNothingIsAWarning() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        List<String> warnings = new ArrayList<>();
        Core<String> core = core(port, false, warnings);

        for (int i = 0; i < 5; i++) {
            Lookup found = core.evaluate("146.70.116." + i);
            assertEquals(ErrorKind.NETWORK, found.error().orElseThrow().kind());
        }

        assertEquals(List.of(warning("network", "let through")), warnings);
        assertEquals(List.of(), logged);
    }

    @Test
    void corpusWarnsOnceOfNoKey() {
        JsonNode c = middleware.get("noKey");
        for (JsonNode key : c.get("keys")) {
            List<String> warnings = new ArrayList<>();
            new Core<>(new Options<String>().apiKey(key.isNull() ? null : key.asText()).onWarn(warnings::add),
                    request -> request);

            assertEquals(c.get("warnings").asInt(), warnings.size(), key + " " + warnings);
            assertEquals("internetdata: no API key is set, so addresses are looked up on the small quota this "
                    + "server's own address has, with the basic fields alone. Pass apiKey, or a client of your "
                    + "own: https://app.internetdata.io", warnings.get(0));
            assertTrue(warnings.get(0).contains(c.get("names").asText()), warnings.get(0));
        }
        // Without an onWarn it is a warning in the log, like every other.
        logged.clear();
        new Core<>(new Options<String>(), request -> request);
        assertEquals(1, logged.size());
        assertEquals(Level.WARNING, logged.get(0).getLevel());
    }

    @Test
    void aKeyOrAClientOfTheCallersWarnsOfNothing() {
        List<String> warnings = new ArrayList<>();
        new Core<>(new Options<String>().apiKey("k").onWarn(warnings::add), request -> request);
        try (InternetData keyless = InternetData.create()) {
            new Core<>(new Options<String>().client(keyless).onWarn(warnings::add), request -> request);
            new Core<>(new Options<String>().client(keyless).apiKey(" ").onWarn(warnings::add), request -> request);
        }
        assertEquals(List.of(), warnings);
    }

    private void assertSaid(int status, JsonNode log, boolean failClosed, List<String> warnings, String why) {
        String outcome = failClosed ? "refused" : "let through";
        if (log.isNull()) {
            assertEquals(List.of(), warnings, why);
            assertEquals(List.of(), logged, why);
            return;
        }
        assertEquals(60, log.get("atMostPerSeconds").asInt(), why);
        String kind = log.get("names").asText();
        // The exact line: nothing of the answer's message, the address or the request is in it.
        if (log.get("level").asText().equals("error")) {
            assertEquals(List.of(), warnings, why);
            assertEquals(1, logged.size(), why);
            assertEquals(Level.SEVERE, logged.get(0).getLevel(), why);
            assertEquals(status == 404 ? notTheApi(outcome) : "internetdata: a lookup raised " + kind
                    + ": the API refused this API key, so requests are not being checked. This one was " + outcome
                    + ", with nothing attached. Set a key that works (logged at most once a minute).",
                    logged.get(0).getMessage(), why);
        } else {
            assertEquals("warn", log.get("level").asText(), why);
            assertEquals(List.of(), logged, why);
            assertEquals(List.of(warning(kind, outcome)), warnings, why);
        }
    }

    private static String notTheApi(String outcome) {
        return "internetdata: a lookup raised bad_request with a 404, which the API answers no address with, so "
                + "requests are not being checked. This one was " + outcome + ", with nothing attached. Check the "
                + "base URL (logged at most once a minute).";
    }

    private static String warning(String kind, String outcome) {
        return "internetdata: a lookup raised " + kind + ", so this request was " + outcome
                + " without being checked (logged at most once a minute).";
    }

    private static Core<String> core(int port, boolean failClosed, List<String> warnings) {
        return new Core<>(new Options<String>().apiKey("test-key").baseUrl("http://127.0.0.1:" + port)
                .failClosed(failClosed).blockCondition(Map.of("is_vpn", true)).onWarn(warnings::add),
                request -> request);
    }

    private static HttpServer answering(JsonNode c) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = c.get("body").toString().getBytes(StandardCharsets.UTF_8);
            c.get("headers").properties().forEach(header ->
                    exchange.getResponseHeaders().add(header.getKey(), header.getValue().asText()));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(c.get("status").asInt(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }
}
