package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.RoutingProtocol;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionLifecycleListener;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.JdkCompat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #43: TCP proxy failover across eligible nodes, no lifecycle noise when
 * no node is available, and connection cap enforcement.
 */
public class TcpProxyFailoverIT {

    private final AtomicBoolean running = new AtomicBoolean(true);
    private ExecutorService executor = Executors.newCachedThreadPool();
    private ServerSocket backend;
    private TcpProxyTransport proxy;

    @AfterEach
    public void tearDown() {
        running.set(false);
        if (proxy != null) {
            proxy.stop();
        }
        closeQuietly(backend);
        if (executor != null) {
            executor.shutdownNow();
        }
        System.clearProperty("gatebridge.tcp.max.connections");
    }

    private int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private int startEchoBackend() throws Exception {
        int port = freePort();
        backend = new ServerSocket(port);
        executor.execute(() -> {
            while (running.get() && !backend.isClosed()) {
                try {
                    Socket socket = backend.accept();
                    executor.execute(() -> {
                        try (Socket s = socket;
                             BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
                             PrintWriter out = new PrintWriter(s.getOutputStream(), true)) {
                            String line;
                            while ((line = in.readLine()) != null) {
                                out.println("ECHO:" + line);
                            }
                        } catch (IOException ignored) {
                        }
                    });
                } catch (IOException e) {
                    if (!running.get()) {
                        return;
                    }
                }
            }
        });
        return port;
    }

    private ServerNode tcpNode(String id, int port) {
        return new ServerNode(id, "http://127.0.0.1", port, NodeStatus.ONLINE, false)
                .withRoutingProtocol(RoutingProtocol.TCP);
    }

    private void startProxy(Cluster cluster, int proxyPort) {
        proxy = new TcpProxyTransport();
        proxy.listen(proxyPort, new RouteRegistry(), JdkCompat.immutableList(cluster), Collections.emptyList());
        assertTrue(proxy.isRunning());
    }

    private String send(int port, String message) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(4000);
            PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            out.println(message);
            return in.readLine();
        }
    }

    @Test
    public void testFailsOverFromDeadNodeToHealthyNode() throws Exception {
        int healthyPort = startEchoBackend();
        int deadPort = freePort();
        int proxyPort = freePort();

        Cluster cluster = new Cluster("failover-cluster");
        cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
        cluster.registerServer(tcpNode("dead-node", deadPort));
        cluster.registerServer(tcpNode("healthy-node", healthyPort));

        startProxy(cluster, proxyPort);

        // Even if the dead node is selected first, the proxy must try the next eligible node.
        for (int i = 0; i < 5; i++) {
            assertEquals("ECHO:ping-" + i, send(proxyPort, "ping-" + i));
        }
    }

    @Test
    public void testNoNodeAvailableDoesNotEmitLifecycleEvents() throws Exception {
        int proxyPort = freePort();
        Cluster cluster = new Cluster("empty-cluster");
        cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);

        ConnectionRegistry registry = new ConnectionRegistry();
        AtomicInteger connects = new AtomicInteger();
        AtomicInteger disconnects = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        registry.addLifecycleListener(new ConnectionLifecycleListener() {
            @Override public void onConnect(ConnectionContext context) { connects.incrementAndGet(); }
            @Override public void onHeartbeat(ConnectionContext context) {}
            @Override public void onDisconnect(ConnectionContext context) { disconnects.incrementAndGet(); }
            @Override public void onError(ConnectionContext context, Throwable cause) { errors.incrementAndGet(); }
        });

        proxy = new TcpProxyTransport();
        proxy.setConnectionRegistry(registry);
        proxy.listen(proxyPort, new RouteRegistry(), JdkCompat.immutableList(cluster), Collections.emptyList());
        assertTrue(proxy.isRunning());

        try (Socket socket = new Socket("127.0.0.1", proxyPort)) {
            socket.setSoTimeout(2000);
            int read;
            try {
                read = socket.getInputStream().read();
            } catch (IOException expected) {
                read = -1;
            }
            assertEquals(-1, read, "client should be closed when no node is eligible");
        } catch (SocketTimeoutException e) {
            fail("proxy did not close the client promptly when no node is eligible");
        }

        Thread.sleep(100);
        assertEquals(0, connects.get(), "no onConnect should fire when there is no node");
        assertEquals(0, disconnects.get(), "no onDisconnect should fire when there is no node");
        assertEquals(0, errors.get());
        assertEquals(0, registry.getActiveConnectionCount());
    }

    @Test
    public void testConnectionCapClosesExcessConnection() throws Exception {
        System.setProperty("gatebridge.tcp.max.connections", "1");
        int healthyPort = startEchoBackend();
        int proxyPort = freePort();

        Cluster cluster = new Cluster("cap-cluster");
        cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
        cluster.registerServer(tcpNode("healthy-node", healthyPort));

        startProxy(cluster, proxyPort);

        try (Socket first = new Socket("127.0.0.1", proxyPort)) {
            first.setSoTimeout(3000);
            PrintWriter out = new PrintWriter(first.getOutputStream(), true);
            BufferedReader in = new BufferedReader(new InputStreamReader(first.getInputStream()));
            out.println("hold");
            assertEquals("ECHO:hold", in.readLine());

            try (Socket second = new Socket("127.0.0.1", proxyPort)) {
                second.setSoTimeout(2000);
                int read;
                try {
                    read = second.getInputStream().read();
                } catch (IOException expected) {
                    read = -1;
                }
                assertEquals(-1, read, "connection over the cap must be closed immediately");
            }
        }
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
