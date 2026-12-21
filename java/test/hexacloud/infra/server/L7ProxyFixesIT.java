package hexacloud.infra.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import hexacloud.core.cluster.Cluster;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.HttpEngine;
import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.JdkCompat;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration coverage for the L7 reverse proxy fixes:
 * #31 (response headers / framing), #33 (streaming / body timeout / upload framing)
 * and #169 (hop-by-hop header filtering).
 */
public class L7ProxyFixesIT {

    private static final class Fixture implements AutoCloseable {
        final HttpServer backend;
        final ExecutorService backendExecutor;
        final ServerTransport transport;
        final int gatewayPort;
        final String clusterName;
        final int backendPort;

        Fixture(HttpEngine engine, int timeoutMs, HandlerRegistrar registrar) throws Exception {
            backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            backendPort = backend.getAddress().getPort();
            backendExecutor = Executors.newCachedThreadPool();
            backend.setExecutor(backendExecutor);
            registrar.register(backend);

            gatewayPort = findFreePort();
            clusterName = "l7-fixes-" + System.nanoTime();
            Cluster cluster = new Cluster(clusterName);
            cluster.setRequireToken(false);
            cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
            cluster.setTimeoutMs(timeoutMs);
            cluster.registerServer(new ServerNode("node-1", "http://127.0.0.1", backendPort, NodeStatus.ONLINE, false));

            backend.start();
            transport = engine == HttpEngine.UNDERTOW ? new UndertowHttpTransport() : new HttpTransport();
            transport.listen(gatewayPort, new RouteRegistry(), JdkCompat.immutableList(cluster), new ArrayList<>());
            long deadline = System.currentTimeMillis() + 3000;
            while (!transport.isRunning() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(transport.isRunning(), "Transport failed to start");
        }

        String url(String path) {
            return "http://127.0.0.1:" + gatewayPort + "/clusters/" + clusterName + path;
        }

        @Override
        public void close() {
            try {
                transport.stop();
            } finally {
                backend.stop(0);
                backendExecutor.shutdownNow();
            }
        }
    }

    private interface HandlerRegistrar {
        void register(HttpServer server) throws Exception;
    }

    private static final class RawResponse {
        final int status;
        final String statusLine;
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        final String rawBody;

        RawResponse(String raw) {
            int split = raw.indexOf("\r\n\r\n");
            String head = split >= 0 ? raw.substring(0, split) : raw;
            rawBody = split >= 0 ? raw.substring(split + 4) : "";
            String[] lines = head.split("\r\n");
            statusLine = lines.length > 0 ? lines[0] : "";
            String[] statusParts = statusLine.split(" ");
            status = statusParts.length > 1 ? Integer.parseInt(statusParts[1]) : -1;
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    List<String> values = headers.computeIfAbsent(name, k -> new ArrayList<>());
                    values.add(lines[i].substring(colon + 1).trim());
                }
            }
        }

        String first(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return values == null || values.isEmpty() ? null : values.get(0);
        }

        List<String> all(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return values == null ? Collections.emptyList() : values;
        }

        boolean has(String name) {
            return headers.containsKey(name.toLowerCase(Locale.ROOT));
        }
    }

    private static int findFreePort() throws Exception {
        for (int i = 0; i < 50; i++) {
            try (ServerSocket socket = new ServerSocket(0)) {
                int port = socket.getLocalPort();
                if (port < 65000) {
                    return port;
                }
            }
        }
        throw new IllegalStateException("No free port found");
    }

    private static RawResponse rawRequest(int port, String rawRequest) throws Exception {
        boolean headRequest = rawRequest.startsWith("HEAD ");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(7000);
            OutputStream out = socket.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            InputStream in = socket.getInputStream();
            try {
                while ((read = in.read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                    if (responseComplete(buffer.toString(StandardCharsets.ISO_8859_1.name()), headRequest)) {
                        break;
                    }
                }
            } catch (java.net.SocketTimeoutException ignored) {
                // Some assertions intentionally inspect an incomplete/aborted response.
            }
            return new RawResponse(buffer.toString(StandardCharsets.ISO_8859_1.name()));
        }
    }

    private static boolean responseComplete(String data, boolean headRequest) {
        int headerEnd = data.indexOf("\r\n\r\n");
        if (headerEnd < 0) {
            return false;
        }
        String head = data.substring(0, headerEnd);
        String[] lines = head.split("\r\n");
        if (lines.length == 0) {
            return false;
        }
        String[] statusParts = lines[0].split(" ");
        int status = statusParts.length > 1 ? Integer.parseInt(statusParts[1]) : 0;
        if (headRequest || status == 204 || status == 304 || (status >= 100 && status < 200)) {
            return true;
        }
        int contentLength = -1;
        boolean chunked = false;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim();
            String value = lines[i].substring(colon + 1).trim();
            if ("Content-Length".equalsIgnoreCase(name)) {
                try {
                    contentLength = Integer.parseInt(value);
                } catch (NumberFormatException ignored) {
                }
            } else if ("Transfer-Encoding".equalsIgnoreCase(name)
                    && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            }
        }
        int bodyStart = headerEnd + 4;
        if (chunked) {
            return data.endsWith("\r\n0\r\n\r\n") || data.substring(bodyStart).equals("0\r\n\r\n");
        }
        if (contentLength >= 0) {
            return data.length() - bodyStart >= contentLength;
        }
        return false;
    }

    private static String getRequest(int port, String path) {
        return "GET " + path + " HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Connection: close\r\n\r\n";
    }

    private void runCoreProxyFixes(HttpEngine engine) throws Exception {
        CountDownLatch streamFirstChunkReceived = new CountDownLatch(1);
        AtomicReference<String> uploadSeen = new AtomicReference<>();
        AtomicReference<String> hopRequestSeen = new AtomicReference<>();

        try (Fixture fixture = new Fixture(engine, 700, server -> {
            server.createContext("/headers", exchange -> {
                exchange.getResponseHeaders().add("Set-Cookie", "a=1; Path=/");
                exchange.getResponseHeaders().add("Set-Cookie", "b=2; Path=/");
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("X-Custom", "kept");
                byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.createContext("/chunked", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("chunk-data".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            });
            server.createContext("/stream", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                out.write("event1\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                boolean released = false;
                try {
                    released = streamFirstChunkReceived.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                out.write(("event2:" + released + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.close();
            });
            server.createContext("/upload", exchange -> {
                String cl = exchange.getRequestHeaders().getFirst("Content-Length");
                String te = exchange.getRequestHeaders().getFirst("Transfer-Encoding");
                String body = readAll(exchange.getRequestBody());
                String result = "cl=" + cl + "|te=" + te + "|body=" + body;
                uploadSeen.set(result);
                byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.createContext("/hop", exchange -> {
                RecordedHeaders seen = new RecordedHeaders(exchange);
                String result = "remove=" + seen.first("X-Remove-Me")
                        + "|keep=" + seen.first("X-Keep-Me")
                        + "|proxyAuth=" + seen.first("Proxy-Authorization")
                        + "|te=" + seen.first("TE")
                        + "|trailer=" + seen.first("Trailer")
                        + "|keepAlive=" + seen.first("Keep-Alive");
                hopRequestSeen.set(result);
                exchange.getResponseHeaders().set("Connection", "X-Remove-Response");
                exchange.getResponseHeaders().set("X-Remove-Response", "secret");
                exchange.getResponseHeaders().set("Keep-Alive", "timeout=5");
                exchange.getResponseHeaders().set("Proxy-Authenticate", "Basic realm=x");
                exchange.getResponseHeaders().set("TE", "trailers");
                exchange.getResponseHeaders().set("Trailer", "X-Checksum");
                exchange.getResponseHeaders().set("X-Keep-Response", "visible");
                byte[] bytes = "hop-ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.createContext("/no-content", exchange -> {
                exchange.getResponseHeaders().set("X-No-Content", "yes");
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            });
            server.createContext("/head", exchange -> {
                exchange.getResponseHeaders().set("X-Head", "yes");
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().set("Content-Length", "11");
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                } else {
                    byte[] bytes = "01234567890".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bytes);
                    }
                }
            });
        })) {
            String basePath = "/clusters/" + fixture.clusterName;

            // #31: upstream headers are forwarded, repeated headers are preserved,
            // and a known Content-Length is not mixed with Transfer-Encoding: chunked.
            RawResponse headersResp = rawRequest(fixture.gatewayPort, getRequest(fixture.gatewayPort, basePath + "/headers"));
            assertEquals(200, headersResp.status, "headers status");
            assertEquals("application/json", headersResp.first("Content-Type"), "Content-Type should be forwarded");
            assertEquals("kept", headersResp.first("X-Custom"), "custom response header should be forwarded");
            assertEquals(2, headersResp.all("Set-Cookie").size(), "duplicate Set-Cookie headers must be preserved");
            assertTrue(headersResp.all("Set-Cookie").contains("a=1; Path=/"));
            assertTrue(headersResp.all("Set-Cookie").contains("b=2; Path=/"));
            assertTrue(headersResp.has("Content-Length"), "upstream Content-Length should be forwarded");
            assertFalse(headersResp.has("Transfer-Encoding"),
                    "Content-Length and Transfer-Encoding must not both be sent");
            assertEquals("{\"ok\":true}", headersResp.rawBody, "fixed-length body should be intact");

            // Upstream chunked responses must never gain a Content-Length; they are
            // framed as chunked or (when the client asked for Connection: close) by EOF.
            RawResponse chunked = rawRequest(fixture.gatewayPort, getRequest(fixture.gatewayPort, basePath + "/chunked"));
            assertEquals(200, chunked.status);
            assertFalse(chunked.has("Content-Length"), "chunked response must not carry Content-Length");
            if (chunked.has("Transfer-Encoding")) {
                assertEquals("chunked", lower(chunked.first("Transfer-Encoding")));
                assertTrue(decodeChunked(chunked.rawBody).contains("chunk-data"));
            } else {
                assertEquals("close", lower(chunked.first("Connection")));
                assertTrue(chunked.rawBody.contains("chunk-data"));
            }

            // #33 streaming: the first chunk must reach the client before the upstream completes.
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            HttpResponse<InputStream> streamResp = client.send(
                    HttpRequest.newBuilder(URI.create(fixture.url("/stream"))).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, streamResp.statusCode());
            InputStream streamIn = streamResp.body();
            String line1 = readLine(streamIn);
            assertEquals("event1", line1);
            streamFirstChunkReceived.countDown();
            String line2 = readLine(streamIn);
            assertEquals("event2:true", line2,
                    "first streamed chunk was buffered until the upstream completed");
            streamIn.close();

            // #33 upload: a request with Content-Length reaches the upstream with Content-Length.
            String uploadRequest = "POST " + basePath + "/upload HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + fixture.gatewayPort + "\r\n"
                    + "Content-Length: 5\r\n"
                    + "X-Upload-Test: yes\r\n"
                    + "Connection: close\r\n\r\nhello";
            RawResponse uploadResp = rawRequest(fixture.gatewayPort, uploadRequest);
            assertEquals(200, uploadResp.status);
            assertEquals("cl=5|te=null|body=hello", uploadResp.rawBody,
                    "known-length upload must not be converted to chunked");

            // #33 hop-by-hop request and response headers are stripped.
            String hopRequest = "GET " + basePath + "/hop HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + fixture.gatewayPort + "\r\n"
                    + "Connection: close, X-Remove-Me\r\n"
                    + "X-Remove-Me: secret\r\n"
                    + "X-Keep-Me: visible\r\n"
                    + "Proxy-Authorization: Basic abc\r\n"
                    + "TE: trailers\r\n"
                    + "Trailer: X-Checksum\r\n"
                    + "Keep-Alive: timeout=5\r\n\r\n";
            RawResponse hopResp = rawRequest(fixture.gatewayPort, hopRequest);
            assertEquals(200, hopResp.status);
            assertEquals("remove=null|keep=visible|proxyAuth=null|te=null|trailer=null|keepAlive=null",
                    hopRequestSeen.get(), "hop-by-hop request headers must not be forwarded");
            assertEquals("visible", hopResp.first("X-Keep-Response"));
            assertFalse(hopResp.has("X-Remove-Response"), "Connection-named response header must be stripped");
            assertFalse(hopResp.has("Keep-Alive"), "Keep-Alive response header must be stripped");
            assertFalse(hopResp.has("Proxy-Authenticate"), "Proxy-Authenticate response header must be stripped");
            assertFalse(hopResp.has("TE"), "TE response header must be stripped");
            assertFalse(hopResp.has("Trailer"), "Trailer response header must be stripped");
            assertEquals("hop-ok", hopResp.rawBody);

            // Framing for bodyless status codes and HEAD.
            RawResponse noContent = rawRequest(fixture.gatewayPort, getRequest(fixture.gatewayPort, basePath + "/no-content"));
            assertEquals(204, noContent.status);
            assertEquals("yes", noContent.first("X-No-Content"));
            assertFalse(noContent.has("Transfer-Encoding"), "204 must not be chunked");
            assertFalse(noContent.has("Content-Length"), "204 must not advertise a body");
            assertEquals("", noContent.rawBody, "204 must not have a body");

            String headRequest = "HEAD " + basePath + "/head HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + fixture.gatewayPort + "\r\n"
                    + "Connection: close\r\n\r\n";
            RawResponse headResp = rawRequest(fixture.gatewayPort, headRequest);
            assertEquals(200, headResp.status);
            assertEquals("yes", headResp.first("X-Head"));
            assertEquals("11", headResp.first("Content-Length"), "HEAD keeps upstream Content-Length");
            assertFalse(headResp.has("Transfer-Encoding"), "HEAD must not be chunked");
            assertEquals("", headResp.rawBody, "HEAD must not include a body");
        }
    }

    @Test
    public void testCoreProxyFixesJdkEngine() throws Exception {
        runCoreProxyFixes(HttpEngine.JDK_DEFAULT);
    }

    @Test
    public void testCoreProxyFixesUndertowEngine() throws Exception {
        runCoreProxyFixes(HttpEngine.UNDERTOW);
    }

    @Test
    public void testBodyReadTimeoutAppliesAfterHeaders() throws Exception {
        CountDownLatch releaseStall = new CountDownLatch(1);
        try (Fixture fixture = new Fixture(HttpEngine.JDK_DEFAULT, 700, server -> {
            server.createContext("/stall", exchange -> {
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                out.write("first\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                try {
                    releaseStall.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                try {
                    out.write("second\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    out.close();
                } catch (IOException ignored) {
                    // The proxy is expected to have closed the upstream stream already.
                }
            });
        })) {
            HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            HttpResponse<InputStream> resp = client.send(
                    HttpRequest.newBuilder(URI.create(fixture.url("/stall"))).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, resp.statusCode());
            InputStream in = resp.body();
            try {
                assertEquals("first", readLine(in));
                long start = System.nanoTime();
                String line = readLine(in);
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                assertNotEquals("second", line, "stalled body should be cut by the cluster timeout");
                assertTrue(elapsedMs < 2200, "body timeout took too long: " + elapsedMs + " ms");
            } finally {
                releaseStall.countDown();
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    @Test
    public void testHttpClientPoolNotFrozenByPingAdapterConstruction() throws Exception {
        // Constructing the ping adapter (done by LocalGatewayAdapter/ThreadPingScheduler)
        // must not create an HttpClient before the performance profile is resolved.
        hexacloud.infra.network.MultiProtocolPingAdapter adapter =
                new hexacloud.infra.network.MultiProtocolPingAdapter();
        java.lang.reflect.Field clientField = adapter.getClass().getDeclaredField("client");
        clientField.setAccessible(true);
        assertNull(clientField.get(adapter), "ping adapter must create its HttpClient lazily");
    }

    private static final class RecordedHeaders {
        private final HttpExchange exchange;

        RecordedHeaders(HttpExchange exchange) {
            this.exchange = exchange;
        }

        String first(String name) {
            return exchange.getRequestHeaders().getFirst(name);
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        if (b == -1 && line.size() == 0) {
            return null;
        }
        return new String(line.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String decodeChunked(String rawBody) throws IOException {
        StringBuilder result = new StringBuilder();
        int index = 0;
        while (index < rawBody.length()) {
            int lineEnd = rawBody.indexOf("\r\n", index);
            if (lineEnd < 0) {
                break;
            }
            int length = Integer.parseInt(rawBody.substring(index, lineEnd).trim(), 16);
            if (length == 0) {
                break;
            }
            int start = lineEnd + 2;
            result.append(rawBody, start, start + length);
            index = start + length + 2;
        }
        return result.toString();
    }
}
