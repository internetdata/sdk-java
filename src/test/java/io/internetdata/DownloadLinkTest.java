package io.internetdata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A download link carries the signature that opens the file, so no failure may print it: not in a
 * message, and not in a cause that a logged stack trace would show.
 */
class DownloadLinkTest {
    private static final String QUERY = "?X-Amz-Credential=SECRETCRED&X-Amz-Signature=SECRETSIG";

    @TempDir
    Path dir;

    @Test
    void noFailureToFetchALinkPrintsIt() throws IOException {
        int closed;
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            closed = socket.getLocalPort();
        }
        // A transfer that sends part of the body it announced, then hangs up.
        ServerSocket dropping = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        Thread drops = new Thread(() -> dropMidBody(dropping));
        drops.setDaemon(true);
        drops.start();

        List<String> problems = new ArrayList<>();
        try (dropping) {
            for (String link : List.of("http://127.0.0.1:" + closed + "/f.csv",
                    "https://127.0.0.1:" + closed + "/f.csv", "http:///f.csv", "http://127.0.0.1:99999/f.csv",
                    "http://127.0.0.1:0/f.csv", "/f.csv", "f.csv", "ftp://127.0.0.1/f.csv",
                    "http://127.0.0.1/a file.csv",
                    "http://user:SECRETPASS@127.0.0.1:" + closed + "/f.csv",
                    "http://my_bucket:8080/f.csv", "http://no-such-host.invalid/f.csv",
                    "http://127.0.0.1:" + dropping.getLocalPort() + "/f.csv")) {
                HttpServer api = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
                api.createContext("/", exchange -> {
                    exchange.getResponseHeaders().add("Location", link + QUERY);
                    exchange.sendResponseHeaders(302, -1);
                    exchange.close();
                });
                api.start();
                try (InternetData client = InternetData.builder()
                        .baseUrl("http://127.0.0.1:" + api.getAddress().getPort())
                        .retries(0)
                        .build()) {
                    DatabaseApi database = client.database();
                    check(problems, link, () -> database.downloadBytes("vpn_ip_v1", DatabaseFormat.CSVGZ));
                    check(problems, link,
                            () -> database.download("vpn_ip_v1", DatabaseFormat.CSVGZ, dir.resolve("vpn.csv.gz")));
                } finally {
                    api.stop(0);
                }
            }
        }
        assertEquals(List.of(), problems);
    }

    private static void dropMidBody(ServerSocket server) {
        while (!server.isClosed()) {
            try (Socket socket = server.accept()) {
                socket.getInputStream().read(new byte[8192]);
                OutputStream out = socket.getOutputStream();
                String head = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nshort";
                out.write(head.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            } catch (IOException closed) {
                return;
            }
        }
    }

    private static void check(List<String> problems, String link, Runnable download) {
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(20), download::run);
            problems.add(link + ": downloaded");
        } catch (RuntimeException e) {
            StringWriter trace = new StringWriter();
            e.printStackTrace(new PrintWriter(trace));
            if (!(e instanceof InternetDataException)) {
                problems.add(link + ": " + e.getClass().getSimpleName());
            }
            if (trace.toString().contains("SECRET")) {
                problems.add(link + ": the link is printed");
            }
        }
    }
}
