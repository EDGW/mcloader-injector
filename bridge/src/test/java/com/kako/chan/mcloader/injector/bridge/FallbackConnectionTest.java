package com.kako.chan.mcloader.injector.bridge;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

/** Local HTTP and TCP tests exercising multi-source fallback, redirects, SpillBuffer, and error semantics. */
public class FallbackConnectionTest {
    private final List<HttpServer> servers = new ArrayList<>();
    private final List<ServerSocket> sockets = new ArrayList<>();
    private final List<Path> tempPaths = new ArrayList<>();

    @Before
    public void resetLog() {
        InjectorLog.configure(InjectorLog.ERROR, false);
    }

    @After
    public void tearDown() {
        InjectorLog.configure(InjectorLog.ERROR, false);
        for (HttpServer server : servers) {
            server.stop(0);
        }
        servers.clear();
        for (ServerSocket socket : sockets) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        sockets.clear();
        for (int i = tempPaths.size() - 1; i >= 0; i--) {
            deleteRecursively(tempPaths.get(i));
        }
        tempPaths.clear();
    }

    @Test
    public void fallsBackOnHttp404And502AndLogsSanitizedRecovery() throws Exception {
        HttpServer mirror = newHttpServer();
        mirror.createContext("/m/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int code = path.endsWith("404") ? 404 : 502;
            respond(exchange, code, "mirror-err");
        });
        HttpServer origin = newHttpServer();
        origin.createContext("/o/", exchange -> respond(exchange, 200, "ok:" + exchange.getRequestURI()));

        String originBase = baseUrl(origin) + "/o/";
        String authOriginBase = originBase.replace("http://", "http://orig_user:orig_pass@");
        String authMirrorBase = (baseUrl(mirror) + "/m/").replace("http://", "http://mir_user:mir_pass@");

        InjectorLog.configure(InjectorLog.INFO);
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream oldErr = System.err;
        System.setErr(new PrintStream(errBytes, true, "UTF-8"));
        try {
            installTwoSources("bmclapi", authOriginBase, authMirrorBase, 5_000, 5_000, null);
            URL url404 = new URL(authOriginBase + "item404?secret=xyz#frag");
            assertEquals("ok:/o/item404?secret=xyz", readString(UrlBridge.openStream(url404)));

            installTwoSources("bmclapi", originBase, baseUrl(mirror) + "/m/", 5_000, 5_000, null);
            URL url502 = new URL(originBase + "item502");
            HttpURLConnection conn = (HttpURLConnection) UrlBridge.openConnection(url502);
            assertEquals(200, conn.getResponseCode());
            assertEquals(originBase + "item502", conn.getURL().toExternalForm());
            assertEquals("ok:/o/item502", readString(conn.getInputStream()));
        } finally {
            System.setErr(oldErr);
        }

        String log = errBytes.toString("UTF-8");
        assertTrue(log, log.contains("INFO fallback bmclapi -> official for " + originBase + "item404 (HTTP 404)"));
        assertTrue(log, log.contains("INFO fallback bmclapi -> official for " + originBase + "item502 (HTTP 502)"));
        for (String secret : new String[] {"orig_user", "orig_pass", "mir_user", "mir_pass", "secret", "xyz", "frag"}) {
            assertFalse("Leaked " + secret + " in " + log, log.contains(secret));
        }
    }

    @Test
    public void fallsBackOnConnectionRefusedAndDefaultReadTimeout() throws Exception {
        int closedPort = findClosedPort();
        ServerSocket stalled = newRawSocket();
        Thread stallThread = new Thread(() -> {
            try {
                Socket accepted = stalled.accept();
                try {
                    Thread.sleep(5_000L);
                } finally {
                    accepted.close();
                }
            } catch (Exception ignored) {
            }
        });
        stallThread.setDaemon(true);
        stallThread.start();

        HttpServer origin = newHttpServer();
        origin.createContext("/o/", exchange -> respond(exchange, 200, "recovered"));
        String originBase = baseUrl(origin) + "/o/";

        UrlBridge.install(
                new String[] {"dead", "slow", "official"},
                new boolean[] {false, false, true},
                new String[][] {{originBase}, {originBase}, {}},
                new String[][] {
                        {"http://127.0.0.1:" + closedPort + "/d/"},
                        {"http://127.0.0.1:" + stalled.getLocalPort() + "/s/"},
                        {}
                },
                500,
                150,
                null);

        HttpURLConnection conn = (HttpURLConnection) UrlBridge.openConnection(new URL(originBase + "artifact.jar"));
        // Leave caller readTimeout == 0 to verify defaultReadTimeoutMs (150ms) unblocks stalled mirror!
        assertEquals(0, conn.getReadTimeout());
        assertEquals("recovered", readString(conn.getInputStream()));
    }

    @Test
    public void followsRedirectsInternallyEvenWhenInstanceFollowRedirectsDisabledAndStripsCrossOriginAuth()
            throws Exception {
        int deadEdgePort = findClosedPort();
        AtomicReference<String> edgeAuth = new AtomicReference<>();
        AtomicReference<String> edgeCookie = new AtomicReference<>();
        AtomicReference<String> edgeCustom = new AtomicReference<>();
        AtomicReference<String> sameOriginAuth = new AtomicReference<>();

        HttpServer healthyEdge = newHttpServer();
        healthyEdge.createContext("/edge/", exchange -> {
            edgeAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            edgeCookie.set(exchange.getRequestHeaders().getFirst("Cookie"));
            edgeCustom.set(exchange.getRequestHeaders().getFirst("X-Custom"));
            respond(exchange, 200, "from-healthy-edge");
        });

        HttpServer primaryRedirect = newHttpServer();
        primaryRedirect.createContext("/m/dead", exchange -> {
            exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + deadEdgePort + "/edge/dead");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        primaryRedirect.createContext("/m/cross", exchange -> {
            exchange.getResponseHeaders().set("Location", baseUrl(healthyEdge) + "/edge/cross");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        primaryRedirect.createContext("/m/same", exchange -> {
            exchange.getResponseHeaders().set("Location", "/m/same-target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        primaryRedirect.createContext("/m/same-target", exchange -> {
            sameOriginAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, "same-origin-ok");
        });

        HttpServer origin = newHttpServer();
        origin.createContext("/o/", exchange -> respond(exchange, 200, "from-origin"));
        String originBase = baseUrl(origin) + "/o/";

        installTwoSources("bmclapi", originBase, baseUrl(primaryRedirect) + "/m/", 2_000, 2_000, null);

        // 1. Forge pattern: setInstanceFollowRedirects(false), primary 302s to dead edge -> falls back to origin!
        HttpURLConnection deadHopConn = (HttpURLConnection) UrlBridge.openConnection(new URL(originBase + "dead"));
        deadHopConn.setInstanceFollowRedirects(false);
        assertEquals(200, deadHopConn.getResponseCode());
        assertEquals("from-origin", readString(deadHopConn.getInputStream()));

        // 2. Forge pattern: setInstanceFollowRedirects(false), primary 302s cross-origin to healthy edge -> succeeds & strips auth!
        HttpURLConnection crossConn = (HttpURLConnection) UrlBridge.openConnection(new URL(originBase + "cross"));
        crossConn.setInstanceFollowRedirects(false);
        crossConn.setRequestProperty("Authorization", "Bearer secret-token");
        crossConn.setRequestProperty("Cookie", "sid=12345");
        crossConn.setRequestProperty("X-Custom", "keep-me");
        assertEquals(200, crossConn.getResponseCode());
        assertEquals("from-healthy-edge", readString(crossConn.getInputStream()));
        assertNull(edgeAuth.get());
        assertNull(edgeCookie.get());
        assertEquals("keep-me", edgeCustom.get());

        // 3. Same-origin redirect preserves Authorization header!
        HttpURLConnection sameConn = (HttpURLConnection) UrlBridge.openConnection(new URL(originBase + "same"));
        sameConn.setRequestProperty("Authorization", "Bearer keep-same-origin");
        assertEquals("same-origin-ok", readString(sameConn.getInputStream()));
        assertEquals("Bearer keep-same-origin", sameOriginAuth.get());
    }

    @Test
    public void rejectsRedirectToFileProtocol() throws Exception {
        HttpServer evilMirror = newHttpServer();
        evilMirror.createContext("/m/", exchange -> {
            exchange.getResponseHeaders().set("Location", "file:///etc/hosts");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        HttpServer origin = newHttpServer();
        origin.createContext("/o/", exchange -> respond(exchange, 200, "safe-origin"));
        String originBase = baseUrl(origin) + "/o/";

        // With healthy fallback source -> falls back cleanly
        installTwoSources("evil", originBase, baseUrl(evilMirror) + "/m/", 2_000, 2_000, null);
        assertEquals("safe-origin", readString(UrlBridge.openStream(new URL(originBase + "test"))));

        // When final candidate also redirects to file:// -> throws ProtocolException
        HttpServer evilSecond = newHttpServer();
        evilSecond.createContext("/m2/", exchange -> {
            exchange.getResponseHeaders().set("Location", "file:///tmp/evil");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        installTwoSources("evil1", baseUrl(evilSecond) + "/m2/", baseUrl(evilMirror) + "/m/", 2_000, 2_000, null);
        ProtocolException ex = assertThrows(
                ProtocolException.class,
                () -> UrlBridge.openStream(new URL(baseUrl(evilSecond) + "/m2/test")));
        assertTrue(ex.getMessage(), ex.getMessage().contains("file"));
        assertEquals(1, ex.getSuppressed().length);
    }

    @Test
    public void recoversFromMidStreamTruncationInMemoryAndAboveOneMiBWithTempFileCleanup() throws Exception {
        Path spillDir = Files.createTempDirectory("injector-spill-test-");
        tempPaths.add(spillDir);

        // 1. In-memory (< 1 MiB) truncation recovery
        byte[] smallExpected = randomBytes(16 * 1024, 42L);
        ServerSocket truncatedSmall = startTruncatingServer(smallExpected, 4 * 1024);
        HttpServer smallOrigin = newHttpServer();
        smallOrigin.createContext("/o/", exchange -> respondBytes(exchange, 200, smallExpected));
        String smallOriginBase = baseUrl(smallOrigin) + "/o/";

        installTwoSources(
                "bmclapi",
                smallOriginBase,
                "http://127.0.0.1:" + truncatedSmall.getLocalPort() + "/m/",
                5_000,
                5_000,
                spillDir);
        assertArrayEquals(smallExpected, readBytes(UrlBridge.openStream(new URL(smallOriginBase + "small.jar"))));
        assertTrue(listFiles(spillDir).isEmpty());

        // 2. Large (> 1 MiB) truncation recovery: primary spills > 1 MiB then truncates at 1.2 MiB of 1.5 MiB
        int largeSize = 1536 * 1024; // 1.5 MiB
        byte[] largeExpected = randomBytes(largeSize, 99L);
        ServerSocket truncatedLarge = startTruncatingServer(largeExpected, 1200 * 1024);
        HttpServer largeOrigin = newHttpServer();
        largeOrigin.createContext("/o/", exchange -> respondBytes(exchange, 200, largeExpected));
        String largeOriginBase = baseUrl(largeOrigin) + "/o/";

        installTwoSources(
                "bmclapi",
                largeOriginBase,
                "http://127.0.0.1:" + truncatedLarge.getLocalPort() + "/m/",
                5_000,
                5_000,
                spillDir);
        assertArrayEquals(largeExpected, readBytes(UrlBridge.openStream(new URL(largeOriginBase + "large.jar"))));
        assertTrue("Partial spill file must be deleted on failure", listFiles(spillDir).isEmpty());

        // 3. Large (> 1 MiB) primary success: spills to spillDir, readable, deleted on close() and disconnect()
        HttpServer healthyLargeMirror = newHttpServer();
        healthyLargeMirror.createContext("/m/", exchange -> respondBytes(exchange, 200, largeExpected));
        installTwoSources(
                "bmclapi",
                largeOriginBase,
                baseUrl(healthyLargeMirror) + "/m/",
                5_000,
                5_000,
                spillDir);

        HttpURLConnection connClose = (HttpURLConnection) UrlBridge.openConnection(new URL(largeOriginBase + "ok1.jar"));
        InputStream streamClose = connClose.getInputStream();
        assertSame("Repeated getInputStream() must return same stream", streamClose, connClose.getInputStream());
        assertEquals("Expected 1 active spill file while open", 1, listFiles(spillDir).size());
        assertArrayEquals(largeExpected, readBytes(streamClose)); // readBytes closes streamClose
        assertTrue("Spill file must be deleted after InputStream.close()", listFiles(spillDir).isEmpty());

        HttpURLConnection connDisconnect = (HttpURLConnection) UrlBridge.openConnection(new URL(largeOriginBase + "ok2.jar"));
        InputStream streamDisconnect = connDisconnect.getInputStream();
        assertEquals(1, listFiles(spillDir).size());
        assertEquals(largeExpected[0] & 0xFF, streamDisconnect.read());
        connDisconnect.disconnect();
        assertTrue("Spill file must be deleted after HttpURLConnection.disconnect()", listFiles(spillDir).isEmpty());
    }

    @Test
    public void preservesAll404AndAllIoExceptionSemanticsAndUnmatchedBehavior() throws Exception {
        List<String> hits = new CopyOnWriteArrayList<>();
        HttpServer mirror = newHttpServer();
        mirror.createContext("/m/", exchange -> {
            hits.add("mirror:" + exchange.getRequestURI().getPath());
            respond(exchange, 404, "mirror-missing");
        });
        HttpServer origin = newHttpServer();
        origin.createContext("/o/", exchange -> {
            hits.add("origin:" + exchange.getRequestURI().getPath());
            if (exchange.getRequestURI().getPath().endsWith(".sha1")) {
                respond(exchange, 404, "origin-missing-sha1");
            } else {
                respond(exchange, 200, "origin-unmatched-ok");
            }
        });
        String originBase = baseUrl(origin) + "/o/";

        // All-404 with [bmclapi, official]: returns 404 without throwing, errorStream readable, getInputStream throws FNFE, no INFO log
        installTwoSources("bmclapi", originBase, baseUrl(mirror) + "/m/", 5_000, 5_000, null);
        InjectorLog.configure(InjectorLog.INFO);
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream oldErr = System.err;
        System.setErr(new PrintStream(errBytes, true, "UTF-8"));
        try {
            HttpURLConnection conn = (HttpURLConnection) UrlBridge.openConnection(new URL(originBase + "lib.jar.sha1"));
            assertNull("getErrorStream before connect must return null", conn.getErrorStream());
            assertEquals("getErrorStream must not trigger connection", 0, hits.size());
            assertEquals(404, conn.getResponseCode());
            assertEquals(2, hits.size());
            assertEquals("origin-missing-sha1", readString(conn.getErrorStream()));
            assertThrows(FileNotFoundException.class, conn::getInputStream);
        } finally {
            System.setErr(oldErr);
        }
        assertEquals("", errBytes.toString("UTF-8"));

        // When official is omitted (only bmclapi configured): matched URL hits ONLY mirror; unmatched URL passes through to origin
        hits.clear();
        UrlBridge.install(
                new String[] {"bmclapi"},
                new boolean[] {false},
                new String[][] {{originBase + "matched/"}},
                new String[][] {{baseUrl(mirror) + "/m/matched/"}},
                5_000,
                5_000,
                null);
        assertThrows(FileNotFoundException.class, () -> UrlBridge.openStream(new URL(originBase + "matched/lib.sha1")));
        assertEquals(Arrays.asList("mirror:/m/matched/lib.sha1"), hits);

        hits.clear();
        assertEquals("origin-unmatched-ok", readString(UrlBridge.openStream(new URL(originBase + "unmatched/file.txt"))));
        assertEquals(Arrays.asList("origin:/o/unmatched/file.txt"), hits);

        // All-IOException attaches priorFailures via getSuppressed()
        int dead1 = findClosedPort();
        int dead2 = findClosedPort();
        installTwoSources(
                "m1",
                "http://127.0.0.1:" + dead2 + "/o/",
                "http://127.0.0.1:" + dead1 + "/m/",
                1_000,
                1_000,
                null);
        ConnectException ex = assertThrows(
                ConnectException.class,
                () -> UrlBridge.openStream(new URL("http://127.0.0.1:" + dead2 + "/o/lib.jar")));
        assertEquals(1, ex.getSuppressed().length);
        assertTrue(ex.getSuppressed()[0].getMessage().contains("m1"));
    }

    @Test
    public void httpsOriginalUrlReturnsHttpsURLConnectionAndSupportsFallbackToHttpMirror() throws Exception {
        HttpServer m1 = newHttpServer();
        m1.createContext("/m1/", exchange -> respond(exchange, 503, "down"));
        HttpServer m2 = newHttpServer();
        m2.createContext("/m2/", exchange -> respond(exchange, 200, "https-fallback-ok"));

        UrlBridge.install(
                new String[] {"m1", "m2"},
                new boolean[] {false, false},
                new String[][] {{"https://secure.invalid/"}, {"https://secure.invalid/"}},
                new String[][] {{baseUrl(m1) + "/m1/"}, {baseUrl(m2) + "/m2/"}},
                5_000,
                5_000,
                null);

        HttpsURLConnection https = (HttpsURLConnection) UrlBridge.openConnection(
                new URL("https://secure.invalid/forge.jar"));
        HostnameVerifier verifier = (hostname, session) -> true;
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        https.setHostnameVerifier(verifier);
        https.setSSLSocketFactory(factory);
        assertSame(verifier, https.getHostnameVerifier());
        assertSame(factory, https.getSSLSocketFactory());
        assertEquals(200, https.getResponseCode());
        assertEquals("https-fallback-ok", readString(https.getInputStream()));
    }

    @Test
    public void emitsSubscribableDownloadAndFallbackEventsAcrossChainSingleSourceAndDirect() throws Exception {
        HttpServer m1 = newHttpServer();
        m1.createContext("/m1/", exchange -> respond(exchange, 404, "missing"));

        byte[] payload = "complete-body-from-official".getBytes(StandardCharsets.UTF_8);
        ServerSocket m2Truncated = startTruncatingServer(payload, 5);

        HttpServer edge = newHttpServer();
        edge.createContext("/edge/", exchange -> respond(exchange, 200, "single-edge-ok"));

        HttpServer singleMirror = newHttpServer();
        singleMirror.createContext("/sm/", exchange -> {
            exchange.getResponseHeaders().set("Location", baseUrl(edge) + "/edge/item");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        HttpServer origin = newHttpServer();
        origin.createContext("/o/", exchange -> respondBytes(exchange, 200, payload));
        origin.createContext("/unmatched/", exchange -> respond(exchange, 200, "direct-ok"));

        String originBase = baseUrl(origin) + "/o/";
        String m1Base = baseUrl(m1) + "/m1/";
        String m2Base = "http://127.0.0.1:" + m2Truncated.getLocalPort() + "/m2/";

        InjectorLog.configure(InjectorLog.ERROR, true);
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream oldErr = System.err;
        System.setErr(new PrintStream(errBytes, true, "UTF-8"));
        try {
            // 1. 3-source chain: download(m1) -> fallback(m1->m2, HTTP 404) -> fallback(m2->official, mid-stream)
            UrlBridge.install(
                    new String[] {"m1", "m2", "official"},
                    new boolean[] {false, false, true},
                    new String[][] {{originBase}, {originBase}, {}},
                    new String[][] {{m1Base}, {m2Base}, {}},
                    5_000,
                    5_000,
                    null);
            // Merely opening a connection without connecting emits nothing yet
            HttpURLConnection idle = (HttpURLConnection) UrlBridge.openConnection(new URL(originBase + "idle.jar"));
            assertNotNull(idle);
            assertEquals("", errBytes.toString("UTF-8"));

            URL targetFile = new URL(originBase + "mod-1.0.jar?token=hide#frag");
            assertArrayEquals(payload, readBytes(UrlBridge.openStream(targetFile)));

            String[] chainLines = errBytes.toString("UTF-8").trim().split("\\R");
            assertEquals(3, chainLines.length);
            String cleanOriginUrl = originBase + "mod-1.0.jar";
            assertEquals(
                    "[mcloader-injector:event] {\"type\":\"download\",\"source\":\"m1\",\"url\":\""
                            + cleanOriginUrl + "\",\"target\":\"" + m1Base + "mod-1.0.jar\"}",
                    chainLines[0]);
            assertEquals(
                    "[mcloader-injector:event] {\"type\":\"fallback\",\"from\":\"m1\",\"to\":\"m2\",\"url\":\""
                            + cleanOriginUrl + "\",\"target\":\"" + m2Base + "mod-1.0.jar\",\"reason\":\"HTTP 404\"}",
                    chainLines[1]);
            assertTrue(
                    chainLines[2],
                    chainLines[2].startsWith(
                            "[mcloader-injector:event] {\"type\":\"fallback\",\"from\":\"m2\",\"to\":\"official\",\"url\":\""
                                    + cleanOriginUrl + "\",\"target\":\"" + cleanOriginUrl + "\",\"reason\":\""));
            assertFalse(errBytes.toString("UTF-8").contains("token"));
            assertFalse(errBytes.toString("UTF-8").contains("frag"));

            // JSON escaping of special characters in event fields
            errBytes.reset();
            InjectorLog.eventFallback(
                    "m1",
                    "m2",
                    new URL("http://example.invalid/a\"b\\c"),
                    new URL("http://mirror.invalid/a\"b\\c"),
                    "bad\nline\t\"err\"");
            assertEquals(
                    "[mcloader-injector:event] {\"type\":\"fallback\",\"from\":\"m1\",\"to\":\"m2\","
                            + "\"url\":\"http://example.invalid/a\\\"b\\\\c\","
                            + "\"target\":\"http://mirror.invalid/a\\\"b\\\\c\","
                            + "\"reason\":\"bad\\nline\\t\\\"err\\\"\"}",
                    errBytes.toString("UTF-8").trim());

            // 2. Single-source with 302 redirect + unmatched direct URL
            errBytes.reset();
            String singleBase = baseUrl(singleMirror) + "/sm/";
            UrlBridge.install(
                    new String[] {"bmclapi"},
                    new boolean[] {false},
                    new String[][] {{originBase}},
                    new String[][] {{singleBase}},
                    5_000,
                    5_000,
                    null);
            HttpURLConnection forgeConn = (HttpURLConnection) UrlBridge.openConnection(new URL(originBase + "lib.jar"));
            forgeConn.setInstanceFollowRedirects(false);
            assertEquals(200, forgeConn.getResponseCode());
            assertEquals("single-edge-ok", readString(forgeConn.getInputStream()));

            String directUrl = baseUrl(origin) + "/unmatched/plain.txt";
            assertEquals("direct-ok", readString(UrlBridge.openStream(new URL(directUrl))));

            String[] singleLines = errBytes.toString("UTF-8").trim().split("\\R");
            assertEquals(2, singleLines.length);
            assertEquals(
                    "[mcloader-injector:event] {\"type\":\"download\",\"source\":\"bmclapi\",\"url\":\""
                            + originBase + "lib.jar\",\"target\":\"" + singleBase + "lib.jar\"}",
                    singleLines[0]);
            assertEquals(
                    "[mcloader-injector:event] {\"type\":\"download\",\"source\":\"direct\",\"url\":\""
                            + directUrl + "\",\"target\":\"" + directUrl + "\"}",
                    singleLines[1]);
        } finally {
            System.setErr(oldErr);
        }
    }

    private void installTwoSources(
            String primaryId,
            String originPrefix,
            String mirrorPrefix,
            int connectTimeoutMs,
            int readTimeoutMs,
            Path tempDir) {
        UrlBridge.install(
                new String[] {primaryId, "official"},
                new boolean[] {false, true},
                new String[][] {{originPrefix}, {}},
                new String[][] {{mirrorPrefix}, {}},
                connectTimeoutMs,
                readTimeoutMs,
                tempDir);
    }

    private HttpServer newHttpServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        servers.add(server);
        return server;
    }

    private ServerSocket newRawSocket() throws IOException {
        ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        sockets.add(ss);
        return ss;
    }

    private ServerSocket startTruncatingServer(byte[] fullPayload, int bytesToSend) throws IOException {
        ServerSocket ss = newRawSocket();
        Thread worker = new Thread(() -> {
            try (Socket client = ss.accept()) {
                InputStream in = client.getInputStream();
                byte[] reqBuf = new byte[1024];
                in.read(reqBuf);
                OutputStream out = client.getOutputStream();
                String headers = "HTTP/1.1 200 OK\r\n"
                        + "Content-Length: " + fullPayload.length + "\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
                out.write(fullPayload, 0, bytesToSend);
                out.flush();
            } catch (IOException ignored) {
            }
        });
        worker.setDaemon(true);
        worker.start();
        return ss;
    }

    private static int findClosedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private static String baseUrl(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        respondBytes(exchange, status, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void respondBytes(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static String readString(InputStream input) throws IOException {
        return new String(readBytes(input), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream stream = input) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static List<Path> listFiles(Path dir) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) files.add(p);
        }
        return files;
    }

    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) return;
        try {
            if (Files.isDirectory(root)) {
                for (Path child : listFiles(root)) {
                    deleteRecursively(child);
                }
            }
            Files.deleteIfExists(root);
        } catch (IOException ignored) {
        }
    }
}
