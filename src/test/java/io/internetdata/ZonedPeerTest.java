package io.internetdata;

import io.internetdata.middleware.Core;
import io.internetdata.middleware.Lookup;
import io.internetdata.middleware.Options;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An IPv6 address with its zone ({@code fe80::1%eth0}), which a link-local peer arrives with: the
 * zone names an interface and is no part of the address.
 */
class ZonedPeerTest {
    private static final String PUBLIC = "2606:4700:4700::1111";

    // The lookup and the batch answer a zoned bogon themselves, under the text as passed.
    @Test
    void aZonedBogonSendsNothingAndKeepsItsText() {
        List<String> zoned = List.of("fe80::1%eth0", "::1%lo", "fe80::1%eth0.100", "::ffff:10.0.0.1%eth0");
        StubHttpClient http = StubHttpClient.of(Map.of());
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            for (String ip : zoned) {
                Result answer = client.lookup(ip);
                assertTrue(answer.isBogon(), ip);
                assertEquals(ip, answer.ip());
            }
            LinkedHashMap<String, BatchResult> batch = client.lookupBatch(zoned);
            assertEquals(zoned, List.copyOf(batch.keySet()));
            batch.forEach((ip, entry) -> assertEquals(ip, entry.orElseThrow().ip()));
            assertEquals(List.of(), http.calls);
        }
    }

    // A zone alone makes no bogon: a public address is sent as passed, and the API refuses it.
    @Test
    void aZonedPublicAddressIsSentAsPassed() {
        StubHttpClient http = StubHttpClient.of(Map.of());
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            assertFalse(client.isBogon(PUBLIC + "%eth0"));
            InternetDataException refused = assertThrows(InternetDataException.class,
                    () -> client.lookup(PUBLIC + "%eth0"));
            assertEquals(ErrorKind.BAD_REQUEST, refused.kind());
            assertEquals(List.of(InternetData.DEFAULT_BASE_URL + "/2606%3A4700%3A4700%3A%3A1111%25eth0"),
                    http.calls);
        }
    }

    // The API refuses an address carrying a zone, so the middleware asks about a public peer without it.
    @Test
    void aPublicPeerWithAZoneIsAskedAboutWithoutIt() {
        StubHttpClient http = StubHttpClient.of(Map.of(
                PUBLIC, StubHttpClient.Route.ok(StubHttpClient.answer(PUBLIC))));
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            Core<String> core = new Core<>(new Options<String>().client(client), request -> PUBLIC + "%eth0");

            Lookup found = core.evaluate("request");

            assertEquals(PUBLIC, found.ip().orElseThrow());
            assertEquals(PUBLIC, found.result().orElseThrow().ip());
            assertEquals(List.of(InternetData.DEFAULT_BASE_URL + "/2606%3A4700%3A4700%3A%3A1111"), http.calls);
        }
    }

    // Only a zone on an IPv6 address is dropped: anything else with a percent sign is no address,
    // and a failed lookup.
    @Test
    void aPercentSignAnywhereElseIsNotDropped() {
        for (String peer : List.of("10.0.0.1%eth0", "%eth0", "fe80::1%")) {
            StubHttpClient http = StubHttpClient.of(Map.of());
            try (InternetData client = InternetData.builder().httpClient(http).build()) {
                Core<String> core = new Core<>(new Options<String>().client(client).failClosed(true)
                        .blockCondition(Map.of("is_vpn", true)).onWarn(warning -> { }), request -> peer);

                Lookup found = core.evaluate("request");

                assertTrue(found.error().isPresent(), peer);
                assertTrue(found.isBlocked(), peer);
                assertEquals(List.of(), http.calls, peer);
            }
        }
    }
}
