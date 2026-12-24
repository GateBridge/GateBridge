package hexacloud.core.server.filter.builtin;

import com.sun.net.httpserver.HttpServer;
import hexacloud.core.server.filter.HttpFilterChain;
import hexacloud.core.server.filter.HttpRequest;
import hexacloud.core.server.filter.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class ExternalAuthFilterTest {

    private HttpServer server;
    private int port;
    private final AtomicInteger status = new AtomicInteger(200);
    private final Map<String, String> capturedHeaders = new ConcurrentHashMap<>();

    @BeforeEach
    public void setUp() throws Exception {
        capturedHeaders.clear();
        status.set(200);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/verify", exchange -> {
            capturedHeaders.clear();
            exchange.getRequestHeaders().forEach((k, v) -> capturedHeaders.put(k, String.join(",", v)));
            exchange.sendResponseHeaders(status.get(), -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static HttpRequest request(String path, Map<String, String> headers) {
        HttpRequest request = mock(HttpRequest.class);
        when(request.getPath()).thenReturn(path);
        when(request.getHeader(anyString())).thenAnswer(invocation ->
                headers.get((String) invocation.getArgument(0)));
        return request;
    }

    @Test
    public void testSuccessfulAuthForwardsHeadersAndContinuesChain() throws Exception {
        HttpRequest request = request("/api/orders", Map.of(
                "Authorization", "Bearer abc",
                "X-Cluster-Token", "cluster-token",
                "X-Real-IP", "10.0.0.1",
                "X-Forwarded-For", "10.0.0.2",
                "Cookie", "sid=42"));
        FakeResponse response = new FakeResponse();
        AtomicBoolean chained = new AtomicBoolean();
        ExternalAuthFilter filter = new ExternalAuthFilter("http://127.0.0.1:" + port + "/verify", 2000);

        filter.doFilter(request, response, (rq, rs) -> chained.set(true));

        assertTrue(chained.get());
        assertEquals(0, response.status());
        assertEquals("Bearer abc", header("Authorization"));
        assertEquals("cluster-token", header("X-Cluster-Token"));
        assertEquals("10.0.0.1", header("X-Real-IP"));
        assertEquals("10.0.0.2", header("X-Forwarded-For"));
        assertEquals("sid=42", header("Cookie"));
        assertEquals("/api/orders", header("X-Original-URI"));
        assertEquals("http://127.0.0.1:" + port + "/verify", filter.getAuthServiceUrl());
        assertEquals(2000, filter.getTimeoutMs());
    }

    @Test
    public void testMissingHeadersAreNotForwarded() throws Exception {
        HttpRequest request = request("/health", Map.of());
        FakeResponse response = new FakeResponse();
        AtomicBoolean chained = new AtomicBoolean();
        ExternalAuthFilter filter = new ExternalAuthFilter("http://127.0.0.1:" + port + "/verify");

        filter.doFilter(request, response, (rq, rs) -> chained.set(true));

        assertTrue(chained.get());
        assertEquals("/health", header("X-Original-URI"));
        assertNull(header("Authorization"));
        assertNull(header("Cookie"));
        assertEquals(3000, filter.getTimeoutMs());
        assertEquals(3000, new ExternalAuthFilter("http://x", 0).getTimeoutMs());
        assertEquals(3000, new ExternalAuthFilter("http://x", -5).getTimeoutMs());
    }

    @Test
    public void testDeniedAndUnexpectedStatusesReturnGatewayErrors() throws Exception {
        HttpRequest request = request("/secret", Map.of("Authorization", "Bearer nope"));
        ExternalAuthFilter filter = new ExternalAuthFilter("http://127.0.0.1:" + port + "/verify", 2000);

        for (int authStatus : new int[]{401, 403}) {
            status.set(authStatus);
            FakeResponse response = new FakeResponse();
            AtomicBoolean chained = new AtomicBoolean();
            filter.doFilter(request, response, (rq, rs) -> chained.set(true));
            assertFalse(chained.get());
            assertEquals(401, response.status());
            assertTrue(response.body().contains("401 Unauthorized"), response.body());
        }

        status.set(500);
        FakeResponse response = new FakeResponse();
        AtomicBoolean chained = new AtomicBoolean();
        filter.doFilter(request, response, (rq, rs) -> chained.set(true));
        assertFalse(chained.get());
        assertEquals(502, response.status());
        assertTrue(response.body().contains("Unexpected auth service response"), response.body());
    }

    @Test
    public void testUnavailableAuthServiceAndInvalidUrl() throws Exception {
        server.stop(0);
        server = null;
        FakeResponse response = new FakeResponse();
        AtomicBoolean chained = new AtomicBoolean();
        ExternalAuthFilter filter = new ExternalAuthFilter("http://127.0.0.1:" + port + "/verify", 500);

        filter.doFilter(request("/x", Map.of()), response, (rq, rs) -> chained.set(true));

        assertFalse(chained.get());
        assertEquals(502, response.status());
        assertTrue(response.body().contains("Auth service unavailable"), response.body());

        ExternalAuthFilter invalid = new ExternalAuthFilter("not a valid uri", 500);
        assertThrows(IllegalArgumentException.class,
                () -> invalid.doFilter(request("/x", Map.of()), new FakeResponse(), (rq, rs) -> { }));
    }

    private String header(String name) {
        for (Map.Entry<String, String> entry : capturedHeaders.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static final class FakeResponse implements HttpResponse {
        private int status;
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();

        @Override
        public void setHeader(String name, String value) {
        }

        @Override
        public void setStatus(int statusCode) {
            this.status = statusCode;
        }

        @Override
        public void setContentType(String contentType) {
        }

        @Override
        public PrintWriter getWriter() {
            return new PrintWriter(new OutputStreamWriter(body, StandardCharsets.UTF_8), true);
        }

        @Override
        public OutputStream getOutputStream() {
            return body;
        }

        @Override
        public boolean isCommitted() {
            return status != 0;
        }

        int status() {
            return status;
        }

        String body() {
            return body.toString(StandardCharsets.UTF_8);
        }
    }
}
