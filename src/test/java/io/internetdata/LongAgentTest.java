package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The corpus's {@code middleware.longAgent}, end to end: a crawler's agent long enough to make the
 * lookup's URL too long to be served is cut to what the API reads, so the lookup still answers and
 * the request is still refused. The server here refuses a long URL, as the API's edge does.
 */
class LongAgentTest {
    private static final int LONGEST_SERVED_URI = 8 * 1024;

    private record Req(String ip, String userAgent) {}

    @Test
    void corpusCutsALongAgentToWhatTheApiReads() throws IOException {
        JsonNode section = new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile())
                .get("middleware").get("longAgent");
        for (JsonNode agent : section.get("agents")) {
            String sent = agent.get("prefix").asText()
                    + agent.get("repeat").asText().repeat(agent.get("times").asInt());
            byte[] whole = sent.getBytes(StandardCharsets.UTF_8);
            String expected = new String(whole, 0, agent.get("sentBytes").asInt(), StandardCharsets.UTF_8);
            assertCut(section, sent, expected);
        }
    }

    // A character of four bytes is two chars in a Java string, and neither half is sent alone.
    @Test
    void theCutNeverSplitsACharacter() throws IOException {
        JsonNode section = new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile())
                .get("middleware").get("longAgent");
        String face = new String(Character.toChars(0x1F600));
        assertCut(section, "Googlebot " + face.repeat(300), "Googlebot " + face.repeat(253));
        String exactly = "Googlebot " + "x".repeat(1014);
        assertCut(section, exactly, exactly);
        assertCut(section, exactly + "y", exactly);
    }

    private static void assertCut(JsonNode section, String sent, String expected) throws IOException {
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        String ip = section.get("ip").asText();
        server.createContext("/", exchange -> {
            String uri = exchange.getRequestURI().toString();
            asked.add(uri);
            boolean tooLong = uri.length() > LONGEST_SERVED_URI;
            byte[] body = (tooLong ? "" : StubHttpClient.answer(ip, "\"is_vpn\": true"))
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(tooLong ? 414 : 200, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            assertEquals(Map.of("is_vpn", true), Map.of("is_vpn", section.get("condition").get("is_vpn").asBoolean()));
            List<String> warnings = new ArrayList<>();
            Core<Req> core = new Core<>(new Options<Req>().apiKey("k")
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).allowBots(true)
                    .blockCondition(Map.of("is_vpn", true)).onWarn(warnings::add), Req::ip, Req::userAgent);

            Lookup found = core.evaluate(new Req(ip, sent));

            assertEquals(section.get("expect").get("requests").asInt(), asked.size());
            assertEquals(section.get("expect").get("blocked").asBoolean(), found.isBlocked(), warnings.toString());
            String query = asked.get(0).substring(asked.get(0).indexOf("?user_agent=") + "?user_agent=".length());
            assertEquals(expected, URLDecoder.decode(query, StandardCharsets.UTF_8));
        } finally {
            server.stop(0);
        }
    }
}
