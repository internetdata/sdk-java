package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** A call that needs the client's own threads once {@code close()} has stopped them. */
class ClosedClientTest {
    private static StubHttpClient origin() {
        return StubHttpClient.of(Map.of(
                "8.8.8.8", StubHttpClient.Route.ok(StubHttpClient.answer("8.8.8.8")),
                "1.1.1.1", StubHttpClient.Route.ok(StubHttpClient.answer("1.1.1.1"))));
    }

    @Test
    void theAsyncCallsAndABatchSayTheClientIsClosed() {
        StubHttpClient http = origin();
        InternetData client = InternetData.builder().httpClient(http).build();
        client.close();

        for (Executable call : List.<Executable>of(
                () -> client.lookupAsync("8.8.8.8"),
                () -> client.lookupBatch(List.of("8.8.8.8")),
                () -> client.lookupBatchAsync(List.of("8.8.8.8")),
                () -> client.myIpAsync(),
                () -> client.myEntitlementAsync(),
                () -> client.lookupAsnAsync(15169),
                () -> client.lookupDomainAsync("example.com"))) {
            InternetDataException refused = assertThrows(InternetDataException.class, call);
            assertEquals(ErrorKind.BAD_REQUEST, refused.kind());
            assertEquals("the client is closed", refused.getMessage());
        }
        assertEquals(List.of(), http.calls);

        // What needs no thread of the client's still works, the batch that sends nothing too, and the
        // refused batch left nothing behind for the next call of the same address to wait on.
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            assertEquals("8.8.8.8", client.lookup("8.8.8.8").ip());
            assertEquals(2, client.lookupBatch(List.of("8.8.8.8", "10.0.0.1")).size());
        });
    }
}
