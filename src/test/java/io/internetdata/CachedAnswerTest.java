package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/** An answer's objects are mutable, so what one caller changes must not reach the next one. */
class CachedAnswerTest {
    private static final String IP = "146.70.116.130";
    private static final String HOSTING = "\"is_hosting\": true, \"hosting\": {\"provider\": \"m247\"}";

    @Test
    void aChangeToAnAnswerStaysOutOfTheCache() {
        StubHttpClient http = StubHttpClient.of(Map.of(IP,
                StubHttpClient.Route.ok(StubHttpClient.answer(IP, HOSTING))));
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            Result served = client.lookup(IP);
            Result untouched = client.lookup(IP);
            for (Result result : List.of(served, client.lookup(IP),
                    client.lookupBatch(List.of(IP)).get(IP).orElseThrow())) {
                change(result);
                Result next = client.lookup(IP);
                assertAsServed(next);
                assertEquals(untouched, next);
                assertAsServed(client.lookupBatch(List.of(IP)).get(IP).orElseThrow());
            }
        }
        assertEquals(1, http.calls.size(), "every one of them from the cache");
    }

    @Test
    void aChangeToAnAnswerABatchFetchedStaysOutOfTheCache() {
        String entry = StubHttpClient.answer(IP, HOSTING);
        StubHttpClient http = StubHttpClient.of(Map.of()).answeringBatchWith(
                StubHttpClient.Route.ok("{\"results\": {\"" + IP + "\": " + entry + "}, \"errors\": {}}"));
        try (InternetData client = InternetData.builder().httpClient(http).apiKey("k").build()) {
            change(client.lookupBatch(List.of(IP)).get(IP).orElseThrow());
            assertAsServed(client.lookup(IP));
        }
        assertEquals(1, http.calls.size());
    }

    @Test
    void aChangeToACappedAnswerStaysOutOfTheCache() {
        StubHttpClient http = StubHttpClient.of(Map.of(IP,
                StubHttpClient.Route.ok(StubHttpClient.answer(IP, HOSTING + ", \"cap_reached\": true"))));
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            for (int i = 0; i < 3; i++) {
                CappedAnswerException.ForAddress capped = assertThrows(CappedAnswerException.ForAddress.class,
                        () -> client.lookup(IP));
                assertAsServed(capped.result());
                change(capped.result());
                CappedAnswerException.ForAddress entry = (CappedAnswerException.ForAddress)
                        client.lookupBatch(List.of(IP)).get(IP).error().orElseThrow();
                assertAsServed(entry.result());
                change(entry.result());
            }
        }
        assertEquals(1, http.calls.size());
    }

    private static void change(Result result) {
        result.hosting().orElseThrow().setProvider("changed");
        result.location().setCountry("ZZ");
    }

    private static void assertAsServed(Result result) {
        assertEquals("m247", result.hosting().orElseThrow().getProvider());
        assertEquals("AT", result.location().getCountry());
        // What was left out stays left out, so a copy reads as the answer did.
        assertEquals(true, result.web().isEmpty());
        assertEquals(true, result.isVpn().isEmpty());
    }
}
