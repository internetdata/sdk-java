package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The corpus's {@code retryAfter}, {@code unreadable} and {@code notAddresses} tables, against a local
 * origin that answers whatever a case says, and a null at every member of its fullest answers.
 */
class CorpusAnswersTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static JsonNode data;

    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer origin;
    private InternetData client;
    private int status;
    private String body;
    private String retryAfter;

    @BeforeAll
    static void loadCorpus() throws IOException {
        data = MAPPER.readTree(Path.of("testdata", "testdata.json").toFile());
    }

    @BeforeEach
    void start() throws IOException {
        origin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        origin.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("content-type", "application/json");
            if (retryAfter != null) {
                exchange.getResponseHeaders().add("Retry-After", retryAfter);
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        origin.start();
        client = builder().retries(1).build();
    }

    private InternetData.Builder builder() {
        return InternetData.builder()
                .baseUrl("http://127.0.0.1:" + origin.getAddress().getPort())
                .cacheEnabled(false);
    }

    @AfterEach
    void stop() {
        client.close();
        origin.stop(0);
    }

    @Test
    void retryAfterIsReadAsTheCorpusSays() {
        JsonNode section = data.get("retryAfter");
        status = section.get("status").asInt();
        body = section.get("body").toString();
        List<String> problems = new ArrayList<>();
        for (JsonNode c : section.get("cases")) {
            retryAfter = c.get("value").asText();
            boolean quota = c.get("expect").asText().equals("quota");
            String want = (quota ? ErrorKind.QUOTA_EXCEEDED : ErrorKind.RATE_LIMITED) + " after "
                    + (quota ? 1 : 2);
            requests.set(0);
            // Far under any time a header here gives, and far over the one backoff a retry waits.
            String got = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> outcome() + " after " + requests.get(), "retryAfter/" + retryAfter);
            if (!got.equals(want)) {
                problems.add("retryAfter/" + retryAfter + ": " + got + ", want " + want);
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void anAnswerThatCannotBeReadIsARetriedServerError() {
        JsonNode section = data.get("unreadable");
        status = section.get("status").asInt();
        List<String> problems = new ArrayList<>();
        for (JsonNode control : section.get("controls")) {
            body = control.get("text").asText();
            String got = outcome();
            if (!got.equals("answered")) {
                problems.add("unreadable/" + control.get("name").asText() + ": " + got + ", want an answer");
            }
        }
        for (JsonNode c : section.get("cases")) {
            body = c.get("text").asText();
            requests.set(0);
            String got = outcome() + " after " + requests.get();
            if (!got.equals("SERVER_ERROR " + status + " after 2")) {
                problems.add("unreadable/" + c.get("name").asText() + ": " + got + ", want server_error");
            }
        }
        assertEquals(List.of(), problems);
    }

    // The spec allows a null in a place's latitude and longitude and nowhere else in a lookup answer.
    @Test
    void aNullAnywhereInALookupAnswerIsRefusedButInAPlacesPoint() throws IOException {
        status = 200;
        // One attempt a null, since there are hundreds.
        client.close();
        client = builder().retries(0).build();
        List<String> problems = new ArrayList<>();
        int sent = 0;
        for (JsonNode c : data.get("lookup")) {
            if (!List.of("paid-every-detail", "asn-paid-answer", "domain-paid-answer")
                    .contains(c.get("name").asText())) {
                continue;
            }
            List<String> paths = new ArrayList<>();
            paths(c.get("body"), "", paths);
            for (String path : paths) {
                ObjectNode answer = c.get("body").deepCopy();
                JsonNode parent = answer.at(path.substring(0, path.lastIndexOf('/')));
                String last = path.substring(path.lastIndexOf('/') + 1);
                if (parent instanceof ArrayNode list) {
                    list.set(Integer.parseInt(last), list.nullNode());
                } else {
                    ((ObjectNode) parent).putNull(last);
                }
                body = MAPPER.writeValueAsString(answer);
                String want = path.equals("/place/latitude") || path.equals("/place/longitude")
                        ? "answered" : "SERVER_ERROR 200";
                String got = outcome(c.get("call").asText(), c.get("target").asText());
                if (!got.equals(want)) {
                    problems.add(c.get("call").asText() + " " + path + ": " + got);
                }
                sent++;
            }
        }
        assertEquals(List.of(), problems, sent + " nulls sent");
    }

    @Test
    void textThatIsNoAddressIsRefusedWithoutItAndWithNothingSent() {
        JsonNode section = data.get("notAddresses");
        status = 200;
        body = "{}";
        for (JsonNode text : section.get("texts")) {
            InternetDataException e = org.junit.jupiter.api.Assertions.assertThrows(InternetDataException.class,
                    () -> client.lookup(text.asText()), "'" + text.asText() + "'");
            assertEquals(ErrorKind.BAD_REQUEST, e.kind(), text.asText());
            assertEquals(false, e.retryable(), text.asText());
            // The whole message, so none of the caller's text is in it.
            assertEquals(section.get("expect").get("messageStarts").asText()
                    + "lookupAsn, and a domain with lookupDomain", e.getMessage());
        }
        assertEquals(0, requests.get(), "nothing is sent");
    }

    // Every member and every list entry of an answer, as a JSON pointer.
    private static void paths(JsonNode node, String at, List<String> out) {
        if (node.isObject()) {
            node.properties().forEach(member -> {
                out.add(at + "/" + member.getKey());
                paths(member.getValue(), at + "/" + member.getKey(), out);
            });
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                out.add(at + "/" + i);
                paths(node.get(i), at + "/" + i, out);
            }
        }
    }

    private String outcome() {
        return outcome("lookup", "8.8.8.8");
    }

    // "answered", or the failure's kind, with the status of an answer that could not be read.
    private String outcome(String call, String target) {
        try {
            switch (call) {
                case "lookupAsn" -> client.lookupAsn(Long.parseLong(target));
                case "lookupDomain" -> client.lookupDomain(target);
                default -> client.lookup(target);
            }
            return "answered";
        } catch (InternetDataException e) {
            boolean unread = e.kind() == ErrorKind.SERVER_ERROR && e.retryable();
            return e.kind() + (unread ? " " + e.statusCode().orElse(null) : "");
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
        }
    }
}
