package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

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

    // The same text of a coordinate from the cache as from the request.
    @Test
    void aCoordinateReadsTheSameFromTheCache() {
        String answer = StubHttpClient.answer(IP).replace("\"country\": \"AT\",",
                "\"country\": \"AT\", \"latitude\": 10.0, \"longitude\": -120.0,");
        StubHttpClient http = StubHttpClient.of(Map.of(IP, StubHttpClient.Route.ok(answer)));
        try (InternetData client = InternetData.builder().httpClient(http).build()) {
            for (int i = 0; i < 3; i++) {
                Result result = client.lookup(IP);
                assertEquals("10.0", String.valueOf(result.location().getLatitude()));
                assertEquals("-120.0", String.valueOf(result.location().getLongitude()));
            }
        }
        assertEquals(1, http.calls.size());
    }

    // A lookup waiting on a batch's request is handed the capped answer the batch cached.
    @Test
    void aCappedAnswerAWaiterIsHandedIsItsOwn() throws Exception {
        String entry = StubHttpClient.answer(IP, HOSTING + ", \"cap_reached\": true");
        StubHttpClient http = StubHttpClient.gated(path -> null).answeringBatchWith(
                StubHttpClient.Route.ok("{\"results\": {\"" + IP + "\": " + entry + "}, \"errors\": {}}"));
        try (InternetData client = InternetData.builder().httpClient(http).apiKey("k").build()) {
            CompletableFuture<?> batch = client.lookupBatchAsync(List.of(IP));
            http.awaitArrivals(1);
            FutureTask<Result> waiting = new FutureTask<>(() -> client.lookup(IP));
            Thread waiter = new Thread(waiting);
            waiter.start();
            while (waiter.getState() != Thread.State.WAITING) {
                Thread.sleep(5);
            }
            http.release();
            ExecutionException failed = assertThrows(ExecutionException.class, waiting::get);
            change(((CappedAnswerException.ForAddress) failed.getCause()).result());
            batch.join();
            assertAsServed(assertThrows(CappedAnswerException.ForAddress.class, () -> client.lookup(IP)).result());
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
