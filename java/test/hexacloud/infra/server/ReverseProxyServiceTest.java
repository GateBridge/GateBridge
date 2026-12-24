package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.server.filter.HttpRequest;
import hexacloud.core.server.filter.HttpResponse;
import hexacloud.core.utils.network.HttpProxyClient;
import hexacloud.core.utils.network.ProxyResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class ReverseProxyServiceTest {

    private static HttpRequest request(String method, String query) throws Exception {
        HttpRequest req = mock(HttpRequest.class);
        when(req.getMethod()).thenReturn(method);
        when(req.getQuery()).thenReturn(query);
        when(req.getHeaders()).thenReturn(Collections.emptyMap());
        when(req.getClientIp()).thenReturn("10.0.0.1");
        when(req.getHeader("Host")).thenReturn("example.com");
        when(req.getScheme()).thenReturn("https");
        when(req.getBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
        return req;
    }

    private static Cluster clusterWithNode(String name, String host, int port) {
        Cluster cluster = new Cluster(name);
        cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
        cluster.registerServer(new ServerNode("node-1", host, port, NodeStatus.ONLINE, false));
        return cluster;
    }

    private static Map<String, List<String>> header(String name, String value) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        map.put(name, value == null ? null : Collections.singletonList(value));
        return map;
    }

    @Test
    public void testTelemetryOnlyClusterBlocksUnmatchedRequest() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        HttpErrorHandler errorHandler = mock(HttpErrorHandler.class);
        ReverseProxyService service = new ReverseProxyService(client, errorHandler);
        Cluster cluster = clusterWithNode("telemetry", "http://localhost", 8080);
        cluster.setRoutingMode(Cluster.RoutingMode.TELEMETRY_ONLY);
        FakeResponse response = new FakeResponse();

        service.proxyRequest(request("GET", null), response, cluster, "/api", 1000);

        verify(errorHandler).handleStatus(eq(response), eq(403), contains("telemetry"));
        verifyNoInteractions(client);
    }

    @Test
    public void testTelemetryOnlyClusterAllowsMatchedRouteRule() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, Collections.emptyMap(),
                        new ByteArrayInputStream("ok".getBytes(StandardCharsets.UTF_8))));
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        Cluster cluster = clusterWithNode("telemetry", "http://localhost", 8080);
        cluster.setRoutingMode(Cluster.RoutingMode.TELEMETRY_ONLY);
        FakeResponse response = new FakeResponse();

        service.proxyRequest(request("GET", null), response, cluster, "/api", 1000, true);

        assertEquals(200, response.status);
        assertEquals("ok", response.bodyText());
    }

    @Test
    public void testNoActiveNodesReturns503() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        HttpErrorHandler errorHandler = mock(HttpErrorHandler.class);
        ReverseProxyService service = new ReverseProxyService(client, errorHandler);
        Cluster cluster = new Cluster("empty");
        cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
        FakeResponse response = new FakeResponse();

        service.proxyRequest(request("GET", null), response, cluster, "/api", 1000);

        verify(errorHandler).handleStatus(eq(response), eq(503), contains("empty"));
        verifyNoInteractions(client);
    }

    @Test
    public void testFullProxyPreservesHeadersTelemetryAndBody() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        Cluster cluster = clusterWithNode("c1", "http://localhost", 8080);
        ServerNode node = cluster.getCluster().get(0);
        Map<String, List<String>> upstreamHeaders = new LinkedHashMap<>();
        upstreamHeaders.put("Content-Type", Collections.singletonList("text/plain"));
        upstreamHeaders.put("Content-Length", Collections.singletonList("5"));
        upstreamHeaders.put("Connection", Arrays.asList("close", "X-Drop"));
        upstreamHeaders.put("Keep-Alive", Collections.singletonList("timeout=5"));
        upstreamHeaders.put("X-Drop", Collections.singletonList("secret"));
        upstreamHeaders.put("X-Multi", Arrays.asList("a", "b"));
        upstreamHeaders.put("X-Null-Value", Arrays.asList((String) null));
        upstreamHeaders.put("X-Telemetry-CPU", Collections.singletonList("42.5%"));
        upstreamHeaders.put("X-Node-RAM", Collections.singletonList(" 7 % "));
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, upstreamHeaders,
                        new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8))));
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        HttpRequest req = request("GET", "x=1");
        FakeResponse response = new FakeResponse();

        service.proxyRequest(req, response, cluster, "/sub", 1000);

        ArgumentCaptor<Map<String, List<String>>> headersCaptor = ArgumentCaptor.forClass(Map.class);
        verify(client).execute(eq("http://127.0.0.1:8080/sub?x=1"), eq("GET"),
                headersCaptor.capture(), any(), eq(1000));
        Map<String, List<String>> sent = headersCaptor.getValue();
        assertEquals(Collections.singletonList("10.0.0.1"), sent.get("X-Forwarded-For"));
        assertEquals(Collections.singletonList("example.com"), sent.get("X-Forwarded-Host"));
        assertEquals(Collections.singletonList("https"), sent.get("X-Forwarded-Proto"));

        assertEquals(200, response.status);
        assertEquals("hello", response.bodyText());
        assertTrue(response.flushed.get() >= 1);
        assertEquals(42.5, node.cpuUsage(), 0.0001);
        assertEquals(7.0, node.ramUsage(), 0.0001);
        assertTrue(node.latencyMs() >= 0);
        assertEquals(Collections.singletonList("text/plain"), response.headers.get("Content-Type"));
        assertEquals(Arrays.asList("a", "b"), response.headers.get("X-Multi"));
        assertFalse(response.headers.containsKey("Connection"));
        assertFalse(response.headers.containsKey("Keep-Alive"));
        assertFalse(response.headers.containsKey("X-Drop"));
        assertFalse(response.headers.containsKey("X-Null-Value"));
    }

    @Test
    public void testTelemetryFallbacksAndInvalidValues() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        Cluster cluster = clusterWithNode("c1", "http://localhost", 8080);
        ServerNode node = cluster.getCluster().get(0);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("X-Telemetry-CPU", Collections.singletonList("not-a-number"));
        headers.put("X-Node-CPU", Collections.singletonList("33%"));
        headers.put("X-Telemetry-RAM", Collections.singletonList(""));
        headers.put("X-Node-RAM", Collections.singletonList("55.25"));
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, headers, InputStream.nullInputStream()));
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        service.proxyRequest(request("GET", null), new FakeResponse(), cluster, "/x", 1000);
        assertEquals(33.0, node.cpuUsage(), 0.0001);
        assertEquals(55.25, node.ramUsage(), 0.0001);

        Map<String, List<String>> invalid = new LinkedHashMap<>();
        invalid.put("X-Telemetry-CPU", Collections.singletonList("   "));
        invalid.put("X-Node-RAM", Collections.singletonList("nope"));
        invalid.put("X-Telemetry-RAM", null);
        invalid.put("X-Node-CPU", Collections.emptyList());
        ServerNode secondNode = new ServerNode("node-2", "http://localhost", 8080, NodeStatus.ONLINE, false);
        Cluster secondCluster = new Cluster("c2");
        secondCluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
        secondCluster.registerServer(secondNode);
        reset(client);
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, invalid, InputStream.nullInputStream()));
        service.proxyRequest(request("GET", null), new FakeResponse(), secondCluster, "/x", 1000);
        assertEquals(0.0, secondNode.cpuUsage(), 0.0001);
        assertEquals(0.0, secondNode.ramUsage(), 0.0001);
    }

    @Test
    public void testNoBodyStatusClosesBodyAndFiltersContentLength() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        Cluster cluster = clusterWithNode("c1", "http://localhost", 8080);
        AtomicBoolean closed = new AtomicBoolean();
        InputStream body = new InputStream() {
            @Override
            public int read() {
                return -1;
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Content-Length", Collections.singletonList("10"));
        headers.put("X-Other", Collections.singletonList("yes"));
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(204, headers, body));
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        FakeResponse response = new FakeResponse();

        service.proxyRequest(request("GET", null), response, cluster, "/x", 1000);

        assertEquals(204, response.status);
        assertTrue(closed.get());
        assertFalse(response.headers.containsKey("Content-Length"));
        assertEquals(Collections.singletonList("yes"), response.headers.get("X-Other"));
        assertFalse(response.flushed.get() > 0);
    }

    @Test
    public void testHeadRequestClosesBodyWithoutWriting() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        Cluster cluster = clusterWithNode("c1", "http://localhost", 8080);
        AtomicBoolean closed = new AtomicBoolean();
        InputStream body = new InputStream() {
            @Override
            public int read() {
                return 'x';
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, header("Content-Length", "5"), body));
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        HttpRequest req = request("HEAD", null);
        FakeResponse response = new FakeResponse();

        service.proxyRequest(req, response, cluster, "/x", 1000);

        assertTrue(closed.get());
        assertEquals(200, response.status);
        assertTrue(response.body.size() == 0);
    }

    @Test
    public void testNullBodyAndGenericStreamCopy() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        Cluster cluster = clusterWithNode("c1", "http://localhost", 8080);
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, Collections.emptyMap(), null));
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        FakeResponse noBody = new FakeResponse();
        service.proxyRequest(request("GET", null), noBody, cluster, "/x", 1000);
        assertEquals(200, noBody.status);
        assertTrue(noBody.body.size() == 0);

        reset(client);
        byte[] payload = "streamed-body".getBytes(StandardCharsets.UTF_8);
        InputStream source = new ByteArrayInputStream(payload) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 3));
            }
        };
        AtomicBoolean inputClosed = new AtomicBoolean();
        InputStream wrapped = new InputStream() {
            @Override
            public int read() throws IOException {
                return source.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return source.read(b, off, len);
            }

            @Override
            public void close() throws IOException {
                inputClosed.set(true);
                source.close();
            }
        };
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, Collections.emptyMap(), wrapped));
        FakeResponse streamed = new FakeResponse();
        service.proxyRequest(request("GET", null), streamed, cluster, "/x", 1000);
        assertEquals("streamed-body", streamed.bodyText());
        assertTrue(inputClosed.get());
        assertTrue(streamed.flushed.get() >= 2);
    }

    @Test
    public void testDefaultHeadersAndSubpathHandling() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt()))
                .thenReturn(new ProxyResponse(200, Collections.emptyMap(), InputStream.nullInputStream()));
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        Cluster cluster = clusterWithNode("c1", "https://localhost", 8443);
        HttpRequest req = mock(HttpRequest.class);
        when(req.getMethod()).thenReturn("GET");
        when(req.getHeaders()).thenReturn(null);
        when(req.getBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(req.getScheme()).thenReturn("   ");
        FakeResponse response = new FakeResponse();

        service.proxyRequest(req, response, cluster, "relative", 1000);

        ArgumentCaptor<Map<String, List<String>>> headersCaptor = ArgumentCaptor.forClass(Map.class);
        verify(client).execute(eq("https://127.0.0.1:8443/relative"), eq("GET"),
                headersCaptor.capture(), any(), eq(1000));
        Map<String, List<String>> sent = headersCaptor.getValue();
        assertEquals(Collections.singletonList("http"), sent.get("X-Forwarded-Proto"));
        assertFalse(sent.containsKey("X-Forwarded-For"));
        assertFalse(sent.containsKey("X-Forwarded-Host"));
    }

    @Test
    public void testExceptionIsForwardedToErrorHandler() throws Exception {
        HttpProxyClient client = mock(HttpProxyClient.class);
        IOException failure = new IOException("upstream down");
        when(client.execute(anyString(), anyString(), anyMap(), any(), anyInt())).thenThrow(failure);
        HttpErrorHandler errorHandler = mock(HttpErrorHandler.class);
        ReverseProxyService service = new ReverseProxyService(client, errorHandler);
        Cluster cluster = clusterWithNode("c1", "http://localhost", 8080);
        FakeResponse response = new FakeResponse();
        AtomicBoolean requestBodyClosed = new AtomicBoolean();
        HttpRequest req = request("GET", null);
        when(req.getBody()).thenReturn(new ByteArrayInputStream(new byte[0]) {
            @Override
            public void close() {
                requestBodyClosed.set(true);
            }
        });

        service.proxyRequest(req, response, cluster, "/x", 1000);

        verify(errorHandler).handleException(eq(response), same(failure));
        assertTrue(requestBodyClosed.get());
    }

    @Test
    public void testPerformanceProfileAndClose() {
        HttpProxyClient client = mock(HttpProxyClient.class);
        ReverseProxyService service = new ReverseProxyService(client, mock(HttpErrorHandler.class));
        service.setPerformanceProfile(null);
        verify(client, never()).setMaxConnections(anyInt());
        service.setPerformanceProfile(PerformanceProfile.BALANCED_1GB);
        verify(client).setMaxConnections(PerformanceProfile.BALANCED_1GB.getConnectionPoolSize());
        service.close();
        verify(client).close();

        ReverseProxyService defaults = new ReverseProxyService(null, null);
        defaults.setPerformanceProfile(PerformanceProfile.STANDARD);
        defaults.close();
    }

    private static final class FakeResponse implements HttpResponse {
        int status;
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final AtomicInteger flushed = new AtomicInteger();

        @Override
        public void setHeader(String name, String value) {
            List<String> values = new ArrayList<>();
            values.add(value);
            headers.put(name, values);
        }

        @Override
        public void addHeader(String name, String value) {
            headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
        }

        @Override
        public void setStatus(int statusCode) {
            this.status = statusCode;
        }

        @Override
        public void setContentType(String contentType) {
            setHeader("Content-Type", contentType);
        }

        @Override
        public PrintWriter getWriter() {
            return new PrintWriter(body, true, StandardCharsets.UTF_8);
        }

        @Override
        public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    body.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    body.write(b, off, len);
                }

                @Override
                public void flush() {
                    flushed.incrementAndGet();
                }
            };
        }

        @Override
        public boolean isCommitted() {
            return status != 0;
        }

        String bodyText() {
            return body.toString(StandardCharsets.UTF_8);
        }
    }
}
