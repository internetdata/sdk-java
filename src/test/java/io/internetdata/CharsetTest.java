package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.internetdata.middleware.Core;
import io.internetdata.middleware.Options;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The API answers UTF-8, whatever the program's default charset is: under {@code LANG=C} on Java 17
 * it is US-ASCII, and the suite runs with that default (pom.xml).
 */
class CharsetTest {
    private static final String IP = "146.70.116.130";

    @Test
    void anAnswerIsReadAsUtf8WhateverTheDefaultCharsetIs() throws IOException {
        assertEquals(StandardCharsets.US_ASCII, Charset.defaultCharset(), "see argLine in pom.xml");
        String answer = StubHttpClient.answer(IP)
                .replaceFirst("\"country\":\\s*\"AT\"", "\"city\": \"S\u00e3o Paulo\", \"country\": \"BR\"");
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            boolean lookup = exchange.getRequestURI().getPath().equals("/" + IP);
            byte[] body = (lookup ? answer : "{\"error\": \"cl\u00e9 refus\u00e9e\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(lookup ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (InternetData client = InternetData.builder()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()) {
            assertEquals("S\u00e3o Paulo", client.lookup(IP).location().getCity());
            assertEquals("cl\u00e9 refus\u00e9e",
                    assertThrows(InternetDataException.class, () -> client.lookupAsn(9009)).getMessage());
            Core<String> core = new Core<>(new Options<String>().client(client)
                    .blockCondition(Map.of("location", Map.of("city", "S\u00e3o Paulo"))), request -> request);
            assertTrue(core.evaluate(IP).isBlocked(), "a rule naming the city");
        } finally {
            server.stop(0);
        }
    }
}
