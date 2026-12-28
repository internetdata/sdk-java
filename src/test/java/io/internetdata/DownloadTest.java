package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** The three transfer methods, and the 302 they all start from. */
class DownloadTest {
    // A real database is gzip, so the payload here is bytes that are not valid text: a transfer
    // that went through a string anywhere would come out mangled rather than merely wrong.
    private static final byte[] PAYLOAD = {0x1f, (byte) 0x8b, 0x08, 0x00, (byte) 0xc3, (byte) 0x28,
            0x00, (byte) 0xff, 0x4e, 0x2d};
    private static final String SIGNED_URL =
            "https://s3.internetdata.io/signed/bogon_ip_v1.csv.gz?X-Amz-Expires=900";

    /**
     * The success case for this endpoint arrives as an ApiException, because the generated method
     * treats any non-2xx as a failure and a 302 is what a granted download looks like.
     */
    @Test
    void aDownloadUrlIsReadOffTheRedirectRatherThanFollowed() {
        StubHttpClient http = StubHttpClient.of(Map.of(
                "api/v2/database/download", new StubHttpClient.Route(302, "",
                        Map.of("Location", SIGNED_URL))));

        InternetData client = client(http);
        assertEquals(SIGNED_URL, client.database().downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ));
        assertEquals(1, http.calls.size(), "the redirect was followed");
    }

    @Test
    void aBuildGoesOnTheDownloadRequestAndNoneWithoutOne(@TempDir Path dir) {
        StubHttpClient http = transferring(PAYLOAD.length);
        DatabaseApi database = client(http).database();
        String named = "20261105.0t53s5";

        database.downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ, named);
        database.downloadBytes("bogon_ip_v1", DatabaseFormat.CSVGZ, named);
        database.download("bogon_ip_v1", DatabaseFormat.CSVGZ, dir.resolve("built.csv.gz"), named);
        database.downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ, "");
        database.downloadBytes("bogon_ip_v1", DatabaseFormat.CSVGZ);

        java.util.List<String> asked = http.calls.stream()
                .filter(c -> c.contains("/api/v2/database/download"))
                .map(c -> java.net.URI.create(c).getQuery())
                .toList();
        String withBuild = "id=bogon_ip_v1&format=csvgz&build=" + named;
        String live = "id=bogon_ip_v1&format=csvgz";
        assertEquals(java.util.List.of(withBuild, withBuild, withBuild, live, live), asked);
    }

    @Test
    void aGoneBuildIsABadRequestAskedOnce() {
        StubHttpClient http = StubHttpClient.of(Map.of(
                "api/v2/database/download", new StubHttpClient.Route(410,
                        "{\"rc\": \"BUILD_GONE\"}", Map.of())));

        InternetDataException err = assertThrows(InternetDataException.class,
                () -> client(http).database().downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ, "20261029.aaaaaa"));

        assertEquals(ErrorKind.BAD_REQUEST, err.kind());
        assertEquals("BUILD_GONE", err.getMessage());
        assertFalse(err.retryable());
        assertEquals(1, http.calls.size(), "a 4xx was retried");
    }

    @Test
    void aDeniedDownloadCarriesTheApisOwnCode() {
        StubHttpClient http = StubHttpClient.of(Map.of(
                "api/v2/database/download", new StubHttpClient.Route(403,
                        "{\"rc\": \"LICENSE_EXPIRED\"}", Map.of())));

        InternetDataException err = assertThrows(InternetDataException.class,
                () -> client(http).database().downloadUrl("bogon_ip_v1", DatabaseFormat.MMDB));

        assertEquals(ErrorKind.FORBIDDEN, err.kind());
        // `LICENSE_EXPIRED` and `NOT_LICENSED` are both 403 and mean different things to the reader;
        // falling back to the status would lose that.
        assertEquals("LICENSE_EXPIRED", err.getMessage());
        assertFalse(err.retryable());
    }

    @Test
    void aDownloadStreamsToAFileAndAgreesWithTheInMemoryCopy(@TempDir Path dir) throws IOException {
        StubHttpClient http = transferring(PAYLOAD.length);
        Path destination = dir.resolve("bogon_ip_v1.csv.gz");
        InternetData client = client(http);

        long written = client.database().download("bogon_ip_v1", DatabaseFormat.CSVGZ, destination);

        assertEquals(PAYLOAD.length, written);
        assertArrayEquals(PAYLOAD, Files.readAllBytes(destination));
        assertFalse(Files.exists(dir.resolve("bogon_ip_v1.csv.gz.part")),
                "the .part file outlived a successful transfer");
        assertArrayEquals(PAYLOAD, client.database().downloadBytes("bogon_ip_v1", DatabaseFormat.CSVGZ),
                "the in-memory copy is not the file");
    }

    /**
     * The presigned URL authorizes itself, so handing object storage the API key would give a host
     * with no business holding it a credential.
     *
     * <p>The JDK is no help here, measured on 25: {@code HttpClient.newHttpClient()} defaults to
     * {@code Redirect.NEVER}, and one set to follow redirects drops {@code Authorization} across
     * origins but FORWARDS it within one. So the 302 is followed as a second, hand-built request
     * that never goes through the key-carrying interceptor, and this is what proves it.
     */
    @Test
    void theApiKeyNeverReachesObjectStorage(@TempDir Path dir) {
        StubHttpClient http = transferring(PAYLOAD.length);

        client(http).database().download("bogon_ip_v1", DatabaseFormat.CSVGZ, dir.resolve("out.gz"));

        assertEquals(2, http.calls.size(), "the 302 was not followed as a second request");
        assertTrue(http.calls.get(0).contains("api/v2/database/download"));
        assertEquals("Bearer k", http.authorizations.get(0), "the API request carried no key");
        assertEquals(SIGNED_URL, http.calls.get(1));
        assertNull(http.authorizations.get(1), "the API key was sent to object storage");
    }

    /**
     * A transfer that dies mid-body reaches a reader as {@code IOException: closed}, which names no
     * length and does not tell a short transfer from any other closed stream - or, worse, as a
     * plain end of stream. Either way a short read is silent unless what arrived is checked against
     * what was promised.
     */
    @Test
    void aTruncatedTransferFailsLoudlyAndLeavesNoFileBehind(@TempDir Path dir) {
        StubHttpClient http = transferring(PAYLOAD.length * 4);
        Path destination = dir.resolve("bogon_ip_v1.csv.gz");
        InternetData client = client(http);

        InternetDataException err = assertThrows(InternetDataException.class,
                () -> client.database().download("bogon_ip_v1", DatabaseFormat.CSVGZ, destination));

        assertEquals(ErrorKind.NETWORK, err.kind());
        assertEquals("the transfer ended after 10 of 40 bytes", err.getMessage());
        assertFalse(Files.exists(destination), "a short transfer was left under the real name");
        assertFalse(Files.exists(dir.resolve("bogon_ip_v1.csv.gz.part")), "the .part file survived");

        assertThrows(InternetDataException.class,
                () -> client.database().downloadBytes("bogon_ip_v1", DatabaseFormat.CSVGZ),
                "the in-memory path accepted a short body");
    }

    /**
     * The whole transfer path, not just downloadUrl: an unlicensed database must fail before any
     * bytes move, and must not be retried.
     */
    @Test
    void anUnlicensedDatabaseIsRefusedOnceAndNotRetried(@TempDir Path dir) {
        StubHttpClient http = StubHttpClient.of(Map.of(
                "api/v2/database/download", new StubHttpClient.Route(403,
                        "{\"rc\": \"NOT_LICENSED\"}", Map.of())));

        InternetDataException err = assertThrows(InternetDataException.class,
                () -> InternetData.builder().httpClient(http).apiKey("k").retries(3).build().database()
                        .download("hosting_ip_v1", DatabaseFormat.CSVGZ, dir.resolve("out.gz")));

        assertEquals(ErrorKind.FORBIDDEN, err.kind());
        assertEquals("NOT_LICENSED", err.getMessage());
        assertFalse(err.retryable(), "a license refusal is not worth retrying");
        assertEquals(1, http.calls.size(), "a 403 was retried");
        assertFalse(Files.exists(dir.resolve("out.gz")));
    }

    /** A lapsed link is object storage's refusal, not the API's, and still has to say so. */
    @Test
    void aLapsedLinkIsReportedRatherThanWrittenToDisk(@TempDir Path dir) {
        StubHttpClient http = StubHttpClient.of(Map.of(
                "api/v2/database/download", new StubHttpClient.Route(302, "",
                        Map.of("Location", SIGNED_URL)),
                "signed/bogon_ip_v1.csv.gz", new StubHttpClient.Route(403,
                        "<?xml version=\"1.0\"?><Error><Code>AccessDenied</Code></Error>", Map.of())));

        InternetDataException err = assertThrows(InternetDataException.class,
                () -> client(http).database().download("bogon_ip_v1", DatabaseFormat.CSVGZ,
                        dir.resolve("out.gz")));

        assertEquals(ErrorKind.FORBIDDEN, err.kind());
        assertEquals(403, err.statusCode().orElseThrow());
        assertFalse(Files.exists(dir.resolve("out.gz")));
        assertFalse(Files.exists(dir.resolve("out.gz.part")));
    }

    /**
     * A caller-supplied client set to follow redirects would download the whole database where a
     * link was asked for, so the impossible answer is reported instead of returned.
     */
    @Test
    void aClientThatFollowedTheRedirectIsCalledOut() {
        StubHttpClient http = StubHttpClient.of(Map.of("api/v2/database/download",
                StubHttpClient.Route.ok("")));

        InternetDataException err = assertThrows(InternetDataException.class,
                () -> client(http).database().downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ));

        assertEquals(ErrorKind.SERVER_ERROR, err.kind());
        assertEquals(200, err.statusCode().orElseThrow(), "the answer's status");
        assertEquals(3, http.calls.size(), "retried");
        assertTrue(err.getMessage().contains("must not follow redirects"));
    }

    /**
     * A 302 whose {@code Location} is absent or empty is a link the call cannot read: a retried
     * {@code SERVER_ERROR} carrying the 302, from the link and from every transfer that starts with
     * it. Through 4.0.0 an absent one was a {@code BAD_REQUEST} sent once, and an empty one returned
     * {@code ""} as the link.
     */
    @Test
    void aRedirectWithNoUsableLocationIsARetriedServerError(@TempDir Path dir) {
        for (Map<String, String> headers : java.util.List.of(Map.<String, String>of(),
                Map.of("Location", ""), Map.of("Location", "   "))) {
            String shown = headers.toString();
            java.util.List<java.util.function.Consumer<DatabaseApi>> calls = java.util.List.of(
                    d -> d.downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ),
                    d -> d.downloadBytes("bogon_ip_v1", DatabaseFormat.CSVGZ),
                    d -> d.download("bogon_ip_v1", DatabaseFormat.CSVGZ, dir.resolve("none.csv.gz")));
            for (java.util.function.Consumer<DatabaseApi> call : calls) {
                StubHttpClient http = StubHttpClient.of(Map.of(
                        "api/v2/database/download", new StubHttpClient.Route(302, "", headers)));

                InternetDataException err = assertThrows(InternetDataException.class,
                        () -> call.accept(client(http).database()), shown);

                assertEquals(ErrorKind.SERVER_ERROR, err.kind(), shown);
                assertEquals(302, err.statusCode().orElseThrow(), shown + ": the answer's status");
                assertEquals(3, http.calls.size(), shown + ": retried");
            }
        }
        assertFalse(Files.exists(dir.resolve("none.csv.gz")), "a file was written for no link");
    }

    /** A granted download: the API redirects, and object storage answers the given length. */
    // Only the response HEAD of a transfer is retried. A 5xx there has written nothing, so it is as
    // transient as the API's; a body that dies part way is never fetched again, or the second copy
    // would append to the bytes already written. Each half pins the other, so neither passes
    // vacuously, and each counts storage requests before it looks at the outcome.
    @Test
    void aStorage5xxBeforeTheBodyIsRetried() {
        AtomicInteger storage = new AtomicInteger();
        StubHttpClient http = StubHttpClient.responding(path -> switch (path) {
            case "api/v2/database/download" ->
                    new StubHttpClient.Route(302, "", Map.of("Location", SIGNED_URL));
            case "signed/bogon_ip_v1.csv.gz" -> storage.incrementAndGet() == 1
                    ? new StubHttpClient.Route(503, "", Map.of())
                    : new StubHttpClient.Route(200, PAYLOAD,
                            Map.of("Content-Length", String.valueOf(PAYLOAD.length)));
            default -> new StubHttpClient.Route(404, "{\"rc\": \"UNKNOWN_DATASET\"}", Map.of());
        });
        InternetData client = InternetData.builder().httpClient(http).apiKey("k").retries(2).build();

        Object outcome;
        try {
            outcome = client.database().downloadBytes("bogon_ip_v1", DatabaseFormat.CSVGZ);
        } catch (InternetDataException e) {
            outcome = e;
        }

        assertEquals(2, storage.get(), "object storage should see the 503 and its retry");
        assertArrayEquals(PAYLOAD, assertInstanceOf(byte[].class, outcome));
    }

    @Test
    void aTransferThatEndsShortIsNotFetchedAgain(@TempDir Path dir) {
        StubHttpClient http = transferring(PAYLOAD.length * 4);
        InternetData client = InternetData.builder().httpClient(http).apiKey("k").retries(2).build();

        Object toFile;
        try {
            toFile = client.database().download("bogon_ip_v1", DatabaseFormat.CSVGZ, dir.resolve("out.gz"));
        } catch (InternetDataException e) {
            toFile = e;
        }
        assertEquals(1, storageCalls(http), "download fetched a short body again");
        assertInstanceOf(InternetDataException.class, toFile);

        Object inMemory;
        try {
            inMemory = client.database().downloadBytes("bogon_ip_v1", DatabaseFormat.CSVGZ);
        } catch (InternetDataException e) {
            inMemory = e;
        }
        assertEquals(2, storageCalls(http), "downloadBytes fetched a short body again");
        assertInstanceOf(InternetDataException.class, inMemory);
    }

    private static long storageCalls(StubHttpClient http) {
        return http.calls.stream().filter(SIGNED_URL::equals).count();
    }

    // A path, a host with no scheme, a bare name and a URL with no host are no links anything can
    // fetch: the same retried server error as none, and the message holds no part of them.
    @Test
    void aLinkThatIsNoWholeHttpUrlIsARetriedServerError() {
        for (String location : java.util.List.of("/dl/secretsig", "//host.example/secretsig", "secretsig",
                "host.example:9000/secretsig", "http:secretsig", "http:/secretsig", "http:///secretsig",
                "https://?secretsig", "ftp://host.example/secretsig", "https://host.example:99999/secretsig",
                "https://host.example/secretsig x", "https://host secretsig/f")) {
            StubHttpClient http = StubHttpClient.of(Map.of(
                    "api/v2/database/download", new StubHttpClient.Route(302, "", Map.of("Location", location))));
            InternetData client = InternetData.builder().httpClient(http).apiKey("k").retries(2).build();

            InternetDataException err = assertThrows(InternetDataException.class,
                    () -> client.database().downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ), location);

            assertEquals(ErrorKind.SERVER_ERROR, err.kind(), location);
            assertEquals(302, err.statusCode().orElseThrow(), location);
            assertEquals(3, http.calls.size(), location + ": retried");
            assertFalse(err.getMessage().contains("secretsig"), err.getMessage());
        }
    }

    // As served, byte for byte, whatever host it names: java.net.URI reads none out of an
    // underscore's, which curl and others fetch.
    @Test
    void aWholeLinkIsHandedBackAsServed() {
        for (String location : java.util.List.of("http://my_bucket:8080/f?X-Amz-Credential=a%2Fb&s=%26",
                "HTTPS://Files.Example.com/f", "https://[2001:db8::1]:9000/f?s=x", "https://user@host.example/f",
                "https://host.example?s=x", "http://127.0.0.1:65535/f")) {
            StubHttpClient http = StubHttpClient.of(Map.of(
                    "api/v2/database/download", new StubHttpClient.Route(302, "", Map.of("Location", location))));

            assertEquals(location, client(http).database().downloadUrl("bogon_ip_v1", DatabaseFormat.CSVGZ));
        }
    }

    private static StubHttpClient transferring(int declaredLength) {
        return StubHttpClient.of(Map.of(
                "api/v2/database/download", new StubHttpClient.Route(302, "",
                        Map.of("Location", SIGNED_URL)),
                "signed/bogon_ip_v1.csv.gz", new StubHttpClient.Route(200, PAYLOAD,
                        Map.of("Content-Length", String.valueOf(declaredLength)))));
    }

    private static InternetData client(StubHttpClient http) {
        return InternetData.builder().httpClient(http).apiKey("k").build();
    }
}
