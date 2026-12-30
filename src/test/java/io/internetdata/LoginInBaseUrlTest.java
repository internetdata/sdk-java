package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A user and password in the base URL stay out of what the SDK prints and out of a browser's link. */
class LoginInBaseUrlTest {
    // Calls carry on as they did: the JDK sends no Authorization for them.
    @Test
    void theLinkForABrowserCarriesNoLogin() {
        for (String base : List.of("https://user:hunter2@login.example.com",
                "https://user:hunter2@login.example.com:8443/api", "https://hunter2@login.example.com",
                "https://user:hunter2%40x@login.example.com/", "HTTPS://user:hun@ter2@login.example.com")) {
            try (InternetData client = InternetData.builder().baseUrl(base).build()) {
                String url = client.oauth().authorizationUrl("app", "http://127.0.0.1/cb", "challenge");
                assertFalse(url.contains("hunter2") || url.contains("hun@") || url.contains("user:"), url);
                assertFalse(url.substring(0, url.indexOf('?')).contains("@"), url);
            } catch (IllegalArgumentException refused) {
                assertFalse(refused.getMessage().contains("hunter2") || refused.getMessage().contains("ter2"),
                        refused.getMessage());
            }
        }
        try (InternetData client = InternetData.builder().baseUrl("https://user:hunter2@login.example.com:8443/api")
                .build()) {
            assertEquals("https://login.example.com:8443/api/oauth/authorize?response_type=code&client_id=app"
                    + "&redirect_uri=http%3A%2F%2F127.0.0.1%2Fcb&code_challenge=challenge&code_challenge_method=S256",
                    client.oauth().authorizationUrl("app", "http://127.0.0.1/cb", "challenge"));
        }
    }

    @Test
    void aFailingCallPrintsNoLogin() throws IOException {
        int closed;
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        List<String> sent = new CopyOnWriteArrayList<>();
        HttpServer api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/", exchange -> {
            sent.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        api.start();
        List<String> problems = new ArrayList<>();
        try {
            for (int port : new int[] {closed, api.getAddress().getPort()}) {
                try (InternetData client = InternetData.builder()
                        .baseUrl("http://user:hunter2@127.0.0.1:" + port).retries(0).build()) {
                    for (Runnable call : List.<Runnable>of(() -> client.lookup("8.8.8.8"), () -> client.lookupAsn(9009),
                            () -> client.database().list(), () -> client.database().downloadUrl("a", DatabaseFormat.MMDB),
                            () -> client.oauth().metadata(), () -> client.oauth().revoke("app", "token"),
                            () -> client.lookupBatch(List.of("8.8.8.8")).get("8.8.8.8").orElseThrow())) {
                        InternetDataException e = assertThrows(InternetDataException.class, call::run);
                        StringWriter trace = new StringWriter();
                        e.printStackTrace(new PrintWriter(trace));
                        if (trace.toString().contains("hunter2")) {
                            problems.add(trace.toString());
                        }
                    }
                }
            }
        } finally {
            api.stop(0);
        }
        assertEquals(List.of(), problems);
        assertEquals(List.of("null", "null", "null", "null", "null", "null", "null"), sent,
                "the JDK sends no login from a URL");
    }

    // The key goes, once, and never the login in its place or beside it. A download link is asked
    // for with the key too; the link's own request is made by the transfer alone, with neither.
    @Test
    void aKeyIsTheOnlyAuthorizationSentBesideALogin() throws IOException {
        List<String> sent = new CopyOnWriteArrayList<>();
        HttpServer api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        api.createContext("/", exchange -> {
            sent.add(exchange.getRequestURI().getPath() + " "
                    + exchange.getRequestHeaders().get("Authorization"));
            if (exchange.getRequestURI().getPath().equals("/api/v2/database/download")) {
                exchange.getResponseHeaders().add("Location",
                        "http://127.0.0.1:" + api.getAddress().getPort() + "/file?signature=x");
                exchange.sendResponseHeaders(302, -1);
            } else {
                exchange.sendResponseHeaders(exchange.getRequestURI().getPath().equals("/file") ? 200 : 503, -1);
            }
            exchange.close();
        });
        api.start();
        try (InternetData client = InternetData.builder()
                .baseUrl("http://user:hunter2@127.0.0.1:" + api.getAddress().getPort()).apiKey("k").retries(0)
                .build()) {
            for (Runnable call : List.<Runnable>of(() -> client.lookup("8.8.8.8"), () -> client.myIp(),
                    () -> client.lookupBatch(List.of("8.8.8.8", "1.1.1.1")).get("8.8.8.8").orElseThrow(),
                    () -> client.database().list())) {
                assertThrows(InternetDataException.class, call::run);
            }
            client.database().downloadBytes("vpn_ip_v1", DatabaseFormat.CSVGZ);
        } finally {
            api.stop(0);
        }
        assertEquals(List.of("/8.8.8.8 [Bearer k]", "/myip [Bearer k]", "/batch [Bearer k]",
                "/api/v2/database/list [Bearer k]", "/api/v2/database/download [Bearer k]", "/file null"), sent);
    }

    // A raw /, ? or # in a password ends the host early, and the key would go to what is left of it.
    @Test
    void aPasswordThatEndsTheHostEarlyIsRefused() throws IOException {
        JsonNode cases = new ObjectMapper().readTree(Path.of("testdata", "testdata.json").toFile())
                .get("baseUrlLogin");
        for (JsonNode url : cases.get("refused")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> InternetData.builder().baseUrl(url.asText()), url.asText());
            for (String part : List.of("alice", "123", "456", "12/3", "gateway", "localhost",
                    "api.internetdata.io")) {
                assertFalse(e.getMessage().contains(part), e.getMessage());
            }
            assertTrue(e.getMessage().contains("write a literal @ as %40"), e.getMessage());
            assertEquals(null, e.getCause(), "a cause would quote the URL");
        }
        for (JsonNode url : cases.get("accepted")) {
            InternetData.builder().baseUrl(url.asText()).build().close();
        }
    }

    // No path is exempt: whatever its shape, one holding an @ can be the tail of such a password.
    @Test
    void everyAtPastTheHostIsRefused() {
        for (String url : List.of("https://proxy.example.test/v1/@edge", "https://proxy.example.test/v1/a@b",
                "https://proxy.example.test/v1/@a@b", "https://proxy.example.test/@v1",
                "https://proxy.example.test/v1@", "https://proxy.example.test//@edge",
                "https://user:pw@proxy.example.test/v1?to=@x", "https://proxy.example.test/v1#@x",
                "https://proxy.example.test?@", "https://alice://s3cret@proxy.example.test",
                "https://alice:/s3cret@proxy.example.test", "https://ali/ce:s3cret@proxy.example.test",
                "https://alice:s@3/cret@proxy.example.test", "http://[::1]/@edge/", "HTTPS://alice:12/@Gateway//",
                // The part before the / is no port, or the parser refuses the text for another reason.
                "https://alice:s3cret/x@proxy.example.test", "https://alice:s3 cret/x@proxy.example.test",
                "https://alice:s3\\cret/x@proxy.example.test", "https://alice:12#3#s3cret@proxy.example.test",
                "https:////@proxy.example.test")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> InternetData.builder().baseUrl(url), url);
            assertTrue(e.getMessage().contains("write a literal @ as %40"), url + ": " + e.getMessage());
            assertFalse(e.getMessage().contains("s3cret") || e.getMessage().contains("proxy.example"),
                    e.getMessage());
        }
        // A parser that cannot read the text refuses it too, quoting none of it.
        for (String url : List.of("https://alice:12\\3@gateway.example.test", "https://alice:12\t3@gateway.example.test",
                "https://a@b@gateway.example.test", "https:alice@gateway.example.test")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> InternetData.builder().baseUrl(url), url);
            assertFalse(e.getMessage().contains("alice") || e.getMessage().contains("gateway"), e.getMessage());
            assertEquals(null, e.getCause(), "a cause would quote the URL");
        }
        for (String url : List.of("https://proxy.example.test/v1/%40edge", "https://user:p%40ss@proxy.example.test/",
                "https://user:hunter2@proxy.example.test/v1")) {
            InternetData.builder().baseUrl(url).build().close();
        }
    }

    @Test
    void aPortPast65535IsRefusedWhereItIsSet() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> InternetData.builder().baseUrl("http://user:hunter2@localhost:80800"));
        assertFalse(e.getMessage().contains("hunter2"), e.getMessage());
    }
}
