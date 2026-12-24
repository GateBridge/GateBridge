package hexacloud.infra.network;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.protobuf.services.HealthStatusManager;

import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.PingProtocol;
import hexacloud.core.model.PingResult;
import hexacloud.core.model.ServerNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public class MultiProtocolPingAdapterTest {

    private MultiProtocolPingAdapter adapter;

    @BeforeEach
    public void setUp() {
        adapter = new MultiProtocolPingAdapter();
    }

    @Test
    public void testPingProtocolNone() throws Exception {
        ServerNode node = new ServerNode("http://localhost", 8080, NodeStatus.ONLINE, false, PingProtocol.NONE, "/", null, null);
        CompletableFuture<PingResult> future = adapter.fetchPingAsync("test-cluster", node);
        assertNotNull(future);
        assertEquals(NodeStatus.ONLINE, future.get().status());
        assertFalse(future.get().hasTelemetry());
    }

    @Test
    public void testHttpPingWithoutTelemetryDoesNotFlagTelemetry() throws Exception {
        HttpServer server = startHttpServer("OK");
        try {
            ServerNode node = new ServerNode("http://127.0.0.1", server.getAddress().getPort(), NodeStatus.OFFLINE, false);
            PingResult result = adapter.fetchPingAsync("test-cluster", node).get();

            assertEquals(NodeStatus.ONLINE, result.status());
            assertFalse(result.hasTelemetry());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void testHttpPingWithTelemetryFlagsTelemetry() throws Exception {
        HttpServer server = startHttpServer("{\"language\":\"Java\",\"cpu\":12.5,\"ram\":64.0}");
        try {
            ServerNode node = new ServerNode("http://127.0.0.1", server.getAddress().getPort(), NodeStatus.OFFLINE, false);
            PingResult result = adapter.fetchPingAsync("test-cluster", node).get();

            assertEquals(NodeStatus.ONLINE, result.status());
            assertTrue(result.hasTelemetry());
            assertEquals("Java", node.runtime());
            assertEquals(12.5, node.cpuUsage());
            assertEquals(64.0, node.ramUsage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void testPingProtocolRoutingFailuresGracefully() throws Exception {
        // TCP offline ping should fail gracefully and return OFFLINE instead of throwing exceptions
        ServerNode nodeTcp = new ServerNode("127.0.0.1", 19999, NodeStatus.OFFLINE, false, PingProtocol.TCP, "/", null, null);
        CompletableFuture<PingResult> tcpFuture = adapter.fetchPingAsync("test-cluster", nodeTcp);
        assertEquals(NodeStatus.OFFLINE, tcpFuture.get().status());

        // UDP offline ping should fail gracefully
        ServerNode nodeUdp = new ServerNode("127.0.0.1", 19999, NodeStatus.OFFLINE, false, PingProtocol.UDP, "/", null, null);
        CompletableFuture<PingResult> udpFuture = adapter.fetchPingAsync("test-cluster", nodeUdp);
        assertNotNull(udpFuture.get().status());

        // GRPC offline ping should fail gracefully
        ServerNode nodeGrpc = new ServerNode("127.0.0.1", 19999, NodeStatus.OFFLINE, false, PingProtocol.GRPC, "/", null, null);
        CompletableFuture<PingResult> grpcFuture = adapter.fetchPingAsync("test-cluster", nodeGrpc);
        assertEquals(NodeStatus.OFFLINE, grpcFuture.get().status());
    }

    @Test
    public void testInvalidHostReturnsOfflineFutureInsteadOfThrowingSynchronously() throws Exception {
        ServerNode httpNode = new ServerNode("bad-http", "http://bad host", 8080, NodeStatus.ONLINE, false);
        PingResult httpResult = adapter.fetchPingAsync("test-cluster", httpNode).get();
        assertEquals(NodeStatus.OFFLINE, httpResult.status());

        ServerNode wsNode = new ServerNode("bad-ws", "http://[::1", 8080, NodeStatus.ONLINE, false,
                PingProtocol.WEBSOCKET, "/", null, null);
        PingResult wsResult = adapter.fetchPingAsync("test-cluster", wsNode).get();
        assertEquals(NodeStatus.OFFLINE, wsResult.status());
    }

    @Test
    public void testCloseReleasesResourcesAndAdapterRemainsUsable() throws Exception {
        adapter.close();
        HttpServer server = startHttpServer("OK");
        try {
            ServerNode node = new ServerNode("http://127.0.0.1", server.getAddress().getPort(), NodeStatus.OFFLINE, false);
            PingResult result = adapter.fetchPingAsync("test-cluster", node).get();
            assertEquals(NodeStatus.ONLINE, result.status());
        } finally {
            server.stop(0);
            adapter.close();
        }
    }


    @Test
    public void testUdpPingRequiresResponse() throws Exception {
        try (DatagramSocket server = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            int port = server.getLocalPort();
            Thread responder = new Thread(() -> {
                try {
                    byte[] buffer = new byte[128];
                    DatagramPacket request = new DatagramPacket(buffer, buffer.length);
                    server.receive(request);
                    byte[] reply = ("pong:" + new String(request.getData(), request.getOffset(),
                            request.getLength(), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
                    server.send(new DatagramPacket(reply, reply.length, request.getAddress(), request.getPort()));
                } catch (Exception ignored) {
                }
            }, "udp-ping-test-server");
            responder.setDaemon(true);
            responder.start();

            ServerNode node = new ServerNode("udp-node", "127.0.0.1", port, NodeStatus.OFFLINE, false,
                    PingProtocol.UDP, "/health", null, null);
            PingResult result = adapter.fetchPingAsync("test-cluster", node).get(3, TimeUnit.SECONDS);
            assertEquals(NodeStatus.ONLINE, result.status());
            responder.join(1000);
        }
    }

    @Test
    public void testUdpPingWithoutResponseIsOffline() throws Exception {
        int silentPort;
        try (DatagramSocket silent = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            silentPort = silent.getLocalPort();
        }
        ServerNode node = new ServerNode("udp-silent", "127.0.0.1", silentPort, NodeStatus.ONLINE, false,
                PingProtocol.UDP, "/ping", null, null);
        long start = System.nanoTime();
        PingResult result = adapter.fetchPingAsync("test-cluster", node).get(5, TimeUnit.SECONDS);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertEquals(NodeStatus.OFFLINE, result.status());
        assertTrue(elapsedMs >= 500, "UDP ping must wait for a reply before timing out, elapsed=" + elapsedMs);
    }

    @Test
    public void testGrpcHealthCheckServingAndMissingService() throws Exception {
        HealthStatusManager health = new HealthStatusManager();
        health.setStatus("my.Service", ServingStatus.SERVING);
        Server server = ServerBuilder.forPort(0)
                .addService(health.getHealthService())
                .build()
                .start();
        try {
            int port = server.getPort();
            ServerNode serving = new ServerNode("grpc-node", "127.0.0.1", port, NodeStatus.OFFLINE, false,
                    PingProtocol.GRPC, "/my.Service", null, null);
            PingResult ok = adapter.fetchPingAsync("test-cluster", serving).get(5, TimeUnit.SECONDS);
            assertEquals(NodeStatus.ONLINE, ok.status());

            ServerNode missing = new ServerNode("grpc-missing", "127.0.0.1", port, NodeStatus.ONLINE, false,
                    PingProtocol.GRPC, "/missing.Service", null, null);
            PingResult failed = adapter.fetchPingAsync("test-cluster", missing).get(5, TimeUnit.SECONDS);
            assertEquals(NodeStatus.OFFLINE, failed.status());
        } finally {
            server.shutdownNow();
            server.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    public void testWebSocketPingOnlineOnHandshakeWithoutTelemetry() throws Exception {
        try (ServerSocket wsServer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = wsServer.getLocalPort();
            Thread serverThread = new Thread(() -> {
                try (Socket socket = wsServer.accept()) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(
                            socket.getInputStream(), StandardCharsets.ISO_8859_1));
                    String key = null;
                    String line;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        if (line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18)) {
                            key = line.substring(18).trim();
                        }
                    }
                    String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                    .getBytes(StandardCharsets.ISO_8859_1)));
                    OutputStream out = socket.getOutputStream();
                    out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                            + "Upgrade: websocket\r\n"
                            + "Connection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    // Stay silent long enough that a telemetry-based implementation would time out.
                    Thread.sleep(1500);
                } catch (Exception ignored) {
                }
            }, "ws-ping-test-server");
            serverThread.setDaemon(true);
            serverThread.start();

            ServerNode node = new ServerNode("ws-node", "http://127.0.0.1", port, NodeStatus.OFFLINE, false,
                    PingProtocol.WEBSOCKET, "/", null, null);
            long start = System.nanoTime();
            PingResult result = adapter.fetchPingAsync("test-cluster", node).get(3, TimeUnit.SECONDS);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertEquals(NodeStatus.ONLINE, result.status());
            assertTrue(elapsedMs < 1000, "WS ping should complete on handshake, elapsed=" + elapsedMs);
            serverThread.join(3000);
        }
    }

    private HttpServer startHttpServer(String responseBody) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] response = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        return server;
    }
}
