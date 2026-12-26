package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

/** A 2xx that cannot be read fails with the status it was served with. */
class AnswerStatusTest {
    @Test
    void anUnreadableAnswerCarriesTheStatusItWasServedWith() {
        StubHttpClient http = StubHttpClient.of(Map.of("1.1.1.1",
                new StubHttpClient.Route(201, "<html>made</html>", Map.of())));
        try (InternetData client = InternetData.builder().httpClient(http).retries(0).build()) {
            // The second asks on a client of its own, for its timeout.
            for (LookupOptions options : new LookupOptions[] {
                    new LookupOptions(), new LookupOptions().requestTimeout(Duration.ofSeconds(5))}) {
                InternetDataException e = assertThrows(InternetDataException.class,
                        () -> client.lookup("1.1.1.1", options));
                assertEquals(ErrorKind.SERVER_ERROR, e.kind());
                assertEquals(201, e.statusCode().orElseThrow());
            }
        }
    }
}
