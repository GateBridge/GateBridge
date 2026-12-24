package hexacloud.core.utils.network;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class PooledHttpProxyClientTest {

    private HttpServer server;
    private int port;
    private AtomicInteger connectionCount = new AtomicInteger(0);

    @BeforeEach
    public void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        port = server.getAddress().getPort();
        server.createContext("/test", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                connectionCount.incrementAndGet();
                byte[] resp = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            }
        });
        server.start();
    }

    @AfterEach
    public void tearDown() {
        if (server != null) server.stop(0);
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.ISO_8859_1);
    }

    private static void write(OutputStream out, String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    @Test
    public void testPersistentConnectionExecution() throws Exception {
        PooledHttpProxyClient client = new PooledHttpProxyClient();
        String targetUrl = "http://127.0.0.1:" + port + "/test";

        ProxyResponse resp1 = client.execute(targetUrl, "GET", new HashMap<>(), null, 2000);
        assertEquals(200, resp1.statusCode());
        assertEquals("{\"status\":\"ok\"}", readAll(resp1.bodyStream()));

        ProxyResponse resp2 = client.execute(targetUrl, "GET", new HashMap<>(), null, 2000);
        assertEquals(200, resp2.statusCode());
        assertEquals("{\"status\":\"ok\"}", readAll(resp2.bodyStream()));
        assertEquals(2, connectionCount.get());
        client.close();
    }

    @Test
    public void testUrlStringPrefixReplacement() {
        String url1 = "http://localhost:3001/hello";
        String replaced1 = url1.startsWith("http://localhost:") ? "http://127.0.0.1:" + url1.substring(17) : url1;
        assertEquals("http://127.0.0.1:3001/hello", replaced1);

        String url2 = "https://localhost:8443/secure";
        String replaced2 = url2.startsWith("https://localhost:") ? "https://127.0.0.1:" + url2.substring(18) : url2;
        assertEquals("https://127.0.0.1:8443/secure", replaced2);

        String url3 = "http://example.com/api";
        String replaced3 = url3.startsWith("http://localhost:") ? "http://127.0.0.1:" + url3.substring(17) : url3;
        assertEquals("http://example.com/api", replaced3);
    }

    @Test
    public void testKeepAliveConnectionIsReusedAcrossRequests() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            String body = req.target;
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: " + body.length()
                    + "\r\nConnection: keep-alive\r\n\r\n" + body);
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse first = client.execute(raw.url("/one?x=1"), "GET", null, null, 2000);
            assertEquals("/one?x=1", readAll(first.bodyStream()));
            ProxyResponse second = client.execute(raw.url("/two"), "GET", null, null, 2000);
            assertEquals("/two", readAll(second.bodyStream()));
            assertEquals(1, raw.connectionCount());
            assertEquals(1, raw.requests().get(0).target.startsWith("/one") ? 1 : 0);
            client.close();
        }
    }

    @Test
    public void testPathDefaultsAndFragmentRemoval() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            byte[] body = "ok".getBytes(StandardCharsets.ISO_8859_1);
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse r1 = client.execute("http://127.0.0.1:" + raw.port(), "GET", null, null, 2000);
            readAll(r1.bodyStream());
            ProxyResponse r2 = client.execute("http://127.0.0.1:" + raw.port() + "?q=1#frag",
                    "GET", null, null, 2000);
            readAll(r2.bodyStream());
            ProxyResponse r3 = client.execute("HTTP://127.0.0.1:" + raw.port() + "/a#frag",
                    "GET", null, null, 2000);
            readAll(r3.bodyStream());
            assertEquals("/", raw.requests().get(0).target);
            assertEquals("/?q=1", raw.requests().get(1).target);
            assertEquals("/a", raw.requests().get(2).target);
            client.close();
        }
    }

    @Test
    public void testChunkedResponseWithExtensionsAndTrailers() throws Exception {
        AtomicInteger requestNumber = new AtomicInteger();
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            int n = requestNumber.incrementAndGet();
            if (n == 1) {
                write(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: keep-alive\r\n\r\n"
                        + "5\r\nhello\r\n6;ext=1\r\n world\r\n0\r\nX-Trailer: yes\r\n\r\n");
            } else {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: keep-alive\r\n\r\ndone");
            }
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse first = client.execute(raw.url("/chunked"), "GET", null, null, 2000);
            assertEquals(200, first.statusCode());
            assertTrue(first.bodyStream() instanceof PooledHttpProxyClient.PooledBodyStream);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertEquals(11L, ((PooledHttpProxyClient.PooledBodyStream) first.bodyStream()).transferTo(out, false));
            assertEquals("hello world", out.toString(StandardCharsets.ISO_8859_1));
            assertEquals(-1, first.bodyStream().read());

            ProxyResponse second = client.execute(raw.url("/again"), "GET", null, null, 2000);
            assertEquals("done", readAll(second.bodyStream()));
            assertEquals(1, raw.connectionCount());
            client.close();
        }
    }

    @Test
    public void testChunkedBodyReadsSingleBytesAndArrays() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                        + "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            InputStream body = client.execute(raw.url("/c"), "GET", null, null, 2000).bodyStream();
            assertEquals('a', body.read());
            assertEquals('b', body.read());
            byte[] rest = new byte[6];
            int total = 0;
            while (total < 4) {
                int read = body.read(rest, total, 4 - total);
                if (read < 0) {
                    break;
                }
                total += read;
            }
            assertEquals(4, total);
            assertEquals("cdef", new String(rest, 0, 4, StandardCharsets.ISO_8859_1));
            assertEquals(-1, body.read(rest, 0, 4));
            assertEquals(0, body.read(rest, 0, 0));
            assertNotNull(body);
            body.close();
            body.close();
            client.close();
        }
    }

    @Test
    public void testChunkedResponseMalformedCases() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nZZ\r\nabc\r\n"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            InputStream body = client.execute(raw.url("/bad-chunk"), "GET", null, null, 2000).bodyStream();
            IOException error = assertThrows(IOException.class, body::read);
            assertTrue(error.getMessage().contains("Malformed chunk size"));
            client.close();
        }
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabcX\r\n0\r\n\r\n"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            InputStream body = client.execute(raw.url("/bad-terminator"), "GET", null, null, 2000).bodyStream();
            IOException error = assertThrows(IOException.class, () -> readAll(body));
            assertTrue(error.getMessage().contains("chunk terminator"));
            client.close();
        }
    }

    @Test
    public void testHttp10UntilCloseBodyAndReusableHeader() throws Exception {
        AtomicInteger requestNumber = new AtomicInteger();
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            if (requestNumber.incrementAndGet() == 1) {
                write(out, "HTTP/1.0 200 OK\r\n\r\nuntil-close");
                socket.close();
            } else {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            }
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse first = client.execute(raw.url("/old"), "GET", null, null, 2000);
            assertEquals("until-close", readAll(first.bodyStream()));
            assertEquals(1, raw.connectionCount());
            ProxyResponse second = client.execute(raw.url("/new"), "GET", null, null, 2000);
            assertEquals("ok", readAll(second.bodyStream()));
            assertEquals(2, raw.connectionCount());
            client.close();
        }
    }

    @Test
    public void testNoBodyResponsesKeepConnectionReusable() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            if ("HEAD".equals(req.method)) {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 500\r\nConnection: keep-alive\r\n\r\n");
            } else if (req.target.equals("/no-content")) {
                write(out, "HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n");
            } else if (req.target.equals("/not-modified")) {
                write(out, "HTTP/1.1 304 Not Modified\r\nConnection: keep-alive\r\n\r\n");
            } else {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nok");
            }
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse head = client.execute(raw.url("/head"), "HEAD", null, null, 2000);
            assertEquals(200, head.statusCode());
            assertEquals(-1, head.bodyStream().read());
            ProxyResponse empty = client.execute(raw.url("/no-content"), "GET", null, null, 2000);
            assertEquals(204, empty.statusCode());
            assertEquals(-1, empty.bodyStream().read());
            ProxyResponse notModified = client.execute(raw.url("/not-modified"), "GET", null, null, 2000);
            assertEquals(304, notModified.statusCode());
            assertEquals(-1, notModified.bodyStream().read());
            ProxyResponse ok = client.execute(raw.url("/ok"), "GET", null, null, 2000);
            assertEquals("ok", readAll(ok.bodyStream()));
            assertEquals(1, raw.connectionCount());
            assertEquals(200, client.execute(raw.url("/zero"), "GET", Collections.emptyMap(), null, 2000).statusCode());
            client.close();
        }
    }

    @Test
    public void testInformationalResponsesAreSkipped() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 100 Continue\r\nX-Info: one\r\n\r\n"
                        + "HTTP/1.1 103 Early Hints\r\n\r\n"
                        + "HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nok"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse response = client.execute(raw.url("/info"), "GET", null, null, 2000);
            assertEquals(201, response.statusCode());
            assertEquals("ok", readAll(response.bodyStream()));
            assertFalse(response.headers().containsKey("X-Info"));
            client.close();
        }
    }

    @Test
    public void testPostFixedLengthFiltersHeadersAndJoinsMultiValues() throws Exception {
        AtomicInteger serverPort = new AtomicInteger();
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            assertEquals("POST", req.method);
            assertEquals("hello", req.body);
            assertEquals("127.0.0.1:" + serverPort.get(), req.header("Host"));
            assertNull(req.header("X-Remove"));
            assertNull(req.header("Keep-Alive"));
            assertNull(req.header("Proxy-Connection"));
            assertEquals("a, b", req.header("X-Multi"));
            assertEquals("still-here", req.header("X-Keep"));
            write(out, "HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nok");
        })) {
            Map<String, List<String>> headers = new LinkedHashMap<>();
            headers.put("Host", Collections.singletonList("spoofed.example"));
            headers.put("Connection", Arrays.asList("keep-alive", "X-Remove"));
            headers.put("X-Remove", Collections.singletonList("secret"));
            headers.put("Keep-Alive", Collections.singletonList("timeout=5"));
            headers.put("Proxy-Connection", Collections.singletonList("keep-alive"));
            headers.put("Expect", Collections.singletonList("100-continue"));
            headers.put("Content-Length", Collections.singletonList("5"));
            headers.put("X-Multi", Arrays.asList("a", "b"));
            headers.put("X-Keep", Collections.singletonList("still-here"));
            headers.put("Empty", Collections.singletonList(""));
            serverPort.set(raw.port());
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse response = client.execute(raw.url("/submit"), "POST", headers,
                    new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)), 2000);
            assertEquals(201, response.statusCode());
            assertEquals("ok", readAll(response.bodyStream()));
            client.close();
        }
    }

    @Test
    public void testPostChunkedRequest() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            assertEquals("PUT", req.method);
            assertEquals("chunked-body", req.body);
            assertNull(req.header("Content-Length"));
            assertEquals("chunked", req.header("Transfer-Encoding"));
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            Map<String, List<String>> headers = new HashMap<>();
            headers.put("X-Trace", Collections.singletonList("trace"));
            ProxyResponse response = client.execute(raw.url("/upload"), "PUT", headers,
                    new ByteArrayInputStream("chunked-body".getBytes(StandardCharsets.UTF_8)), 2000);
            assertEquals("ok", readAll(response.bodyStream()));
            client.close();
        }
    }

    @Test
    public void testPostZeroLengthAndDeleteWithBodyFlags() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            if ("POST".equals(req.method)) {
                assertEquals("", req.body);
                assertEquals("0", req.header("Content-Length"));
            } else if ("PATCH".equals(req.method)) {
                assertEquals("", req.body);
            }
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            Map<String, List<String>> headers = new HashMap<>();
            headers.put("Content-Length", Collections.singletonList("0"));
            ProxyResponse a = client.execute(raw.url("/zero"), "POST", headers, null, 2000);
            assertEquals(200, a.statusCode());
            ProxyResponse b = client.execute(raw.url("/patch"), "PATCH", null, null, 2000);
            assertEquals(200, b.statusCode());
            ProxyResponse c = client.execute(raw.url("/delete"), "DELETE", null, null, 2000);
            assertEquals(200, c.statusCode());
            client.close();
            assertEquals(0, raw.requests().get(0).body.length());
        }
    }

    @Test
    public void testStalePooledConnectionIsRetriedWithFreshConnection() throws Exception {
        AtomicInteger connectionsResponded = new AtomicInteger();
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            connectionsResponded.incrementAndGet();
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nok");
            if (conn == 1) {
                socket.close();
            }
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertEquals("ok", readAll(client.execute(raw.url("/first"), "GET", null, null, 2000).bodyStream()));
            ProxyResponse second = client.execute(raw.url("/second"), "GET", null, null, 2000);
            assertEquals(200, second.statusCode());
            assertEquals("ok", readAll(second.bodyStream()));
            assertEquals(2, raw.connectionCount());
            assertEquals(2, connectionsResponded.get());
            client.close();
        }
    }

    @Test
    public void testNonRetryablePostFailsOnStaleConnection() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            if (conn == 1) {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n");
                socket.close();
            } else {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            }
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            client.execute(raw.url("/warm"), "GET", null, null, 2000);
            Map<String, List<String>> headers = Collections.singletonMap(
                    "Content-Length", Collections.singletonList("5"));
            assertThrows(IOException.class, () -> client.execute(raw.url("/post"), "POST", headers,
                    new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)), 2000));
            assertEquals(1, raw.connectionCount());
            client.close();
        }
    }

    @Test
    public void testResponseHeaderParsingAndTrimming() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nX-Multi: one\r\nX-Multi: two\r\n"
                        + "NoColonHeader\r\nEmptyName: x\r\n : blank\r\nX-Empty:\r\n\r\nok"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            ProxyResponse response = client.execute(raw.url("/headers"), "GET", null, null, 2000);
            assertEquals(200, response.statusCode());
            assertEquals(Arrays.asList("one", "two"), response.headers().get("X-Multi"));
            assertEquals(Collections.singletonList(""), response.headers().get("X-Empty"));
            assertFalse(response.headers().containsKey("NoColonHeader"));
            assertFalse(response.headers().containsKey(""));
            assertEquals("ok", readAll(response.bodyStream()));
            client.close();
        }
    }

    @Test
    public void testTimeoutAndCloseBehaviour() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            Thread.sleep(400);
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertThrows(SocketTimeoutException.class,
                    () -> client.execute(raw.url("/slow"), "GET", null, null, 100));
            client.close();
            client.close();
            assertThrows(IOException.class,
                    () -> client.execute(raw.url("/after-close"), "GET", null, null, 100));
        }
    }

    @Test
    public void testMalformedResponsesAndInvalidUrls() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "NOT A HTTP RESPONSE\r\n\r\n"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertThrows(IOException.class, () -> client.execute(raw.url("/bad"), "GET", null, null, 500));
            assertThrows(IOException.class, () -> client.execute("ftp://127.0.0.1/x", "GET", null, null, 500));
            assertThrows(IOException.class, () -> client.execute("http://127.0.0.1:70000/x", "GET", null, null, 500));
            assertThrows(IOException.class, () -> client.execute("http://127.0.0.1:abc/x", "GET", null, null, 500));
            assertThrows(IOException.class, () -> client.execute(null, "GET", null, null, 500));
            client.close();
        }
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 abc Bad\r\nContent-Length: 0\r\n\r\n"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertThrows(IOException.class, () -> client.execute(raw.url("/bad-code"), "GET", null, null, 500));
            client.close();
        }
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            StringBuilder response = new StringBuilder("HTTP/1.1 200 OK\r\n");
            for (int i = 0; i < 300; i++) {
                response.append("X-H").append(i).append(": v\r\n");
            }
            response.append("Content-Length: 0\r\n\r\n");
            write(out, response.toString());
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            IOException error = assertThrows(IOException.class,
                    () -> client.execute(raw.url("/too-many"), "GET", null, null, 1000));
            assertTrue(error.getMessage().contains("too many headers"));
            client.close();
        }
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 200 OK\r\nX-Long: " + new String(new char[17000]).replace('\0', 'a')
                        + "\r\n\r\n"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            IOException error = assertThrows(IOException.class,
                    () -> client.execute(raw.url("/long-line"), "GET", null, null, 1000));
            assertTrue(error.getMessage().contains("exceeds"));
            client.close();
        }
    }

    @Test
    public void testEarlyClosedConnections() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> socket.close())) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertThrows(IOException.class, () -> client.execute(raw.url("/eof"), "GET", null, null, 1000));
            client.close();
        }
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nab");
            socket.close();
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            InputStream body = client.execute(raw.url("/short"), "GET", null, null, 1000).bodyStream();
            assertEquals('a', body.read());
            assertEquals('b', body.read());
            assertThrows(IOException.class, body::read);
            client.close();
        }
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 200 OK\r\nX-Header"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertThrows(IOException.class, () -> client.execute(raw.url("/headers-eof"), "GET", null, null, 1000));
            client.close();
        }
    }

    @Test
    public void testPostBodyErrors() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) ->
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"))) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            Map<String, List<String>> headers = Collections.singletonMap(
                    "Content-Length", Collections.singletonList("5"));
            assertThrows(IOException.class, () -> client.execute(raw.url("/short-body"), "POST", headers,
                    new ByteArrayInputStream("ab".getBytes(StandardCharsets.UTF_8)), 1000));
            client.close();
        }
    }

    @Test
    public void testMaxIdleConnectionsAndConcurrentRelease() throws Exception {
        CountDownLatch bothConnected = new CountDownLatch(2);
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            if (bothConnected.getCount() > 0) {
                bothConnected.countDown();
                bothConnected.await(2, TimeUnit.SECONDS);
            }
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nok");
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            client.setMaxConnections(1);
            assertEquals(1, client.getMaxConnections());
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                List<Future<String>> futures = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    final String path = "/c" + i;
                    futures.add(pool.submit(() -> readAll(client.execute(raw.url(path), "GET", null, null, 2000).bodyStream())));
                }
                for (Future<String> future : futures) {
                    assertEquals("ok", future.get(5, TimeUnit.SECONDS));
                }
            } finally {
                pool.shutdownNow();
            }
            assertEquals("ok", readAll(client.execute(raw.url("/third"), "GET", null, null, 2000).bodyStream()));
            assertEquals(2, raw.connectionCount());
            client.close();
        }
    }

    @Test
    public void testConnectionCloseResponseIsNotReused() throws Exception {
        AtomicInteger count = new AtomicInteger();
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            if (count.incrementAndGet() == 1) {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok");
                socket.close();
            } else {
                write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            }
        })) {
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertEquals("ok", readAll(client.execute(raw.url("/one"), "GET", null, null, 2000).bodyStream()));
            assertEquals("ok", readAll(client.execute(raw.url("/two"), "GET", null, null, 2000).bodyStream()));
            assertEquals(2, raw.connectionCount());
            client.close();
        }
    }

    @Test
    public void testHeaderWithNullAndEmptyValuesSkipped() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((conn, req, socket, out) -> {
            assertNull(req.header("Null-Header"));
            assertNull(req.header("Empty-List"));
            assertEquals("v", req.header("Present"));
            write(out, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
        })) {
            Map<String, List<String>> headers = new HashMap<>();
            headers.put("Null-Header", null);
            headers.put("Empty-List", Collections.emptyList());
            headers.put("Present", Collections.singletonList("v"));
            PooledHttpProxyClient client = new PooledHttpProxyClient();
            assertEquals("ok", readAll(client.execute(raw.url("/h"), "GET", headers, null, 2000).bodyStream()));
            client.close();
        }
    }
}
