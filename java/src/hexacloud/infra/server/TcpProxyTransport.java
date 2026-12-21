package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.TransportState;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionContextImpl;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.filter.HttpFilter;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.concurrent.ThreadManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Concrete Layer 4 (Network Level) TCP Proxy Implementation of ServerTransport.
 * Accepts raw TCP connections, routes traffic via Round-Robin load balancing across
 * active cluster nodes, measures connection latency, and tunnels bytes bidirectionally using virtual threads.
 */
public class TcpProxyTransport implements ServerTransport {

    private final Object lifecycleLock = new Object();
    private volatile TransportState state = TransportState.NEW;
    private volatile ServerSocket serverSocket;
    private volatile ConnectionRegistry connectionRegistry;
    private final AtomicInteger roundRobinIndex = new AtomicInteger(0);
    private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();
    private static final int MAX_POOL_SIZE = 512;
    private static final java.util.concurrent.atomic.AtomicInteger POOL_SIZE = new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> BUFFER_POOL = new java.util.concurrent.ConcurrentLinkedQueue<>();

    private volatile int tcpSoTimeout = 30000;
    private volatile boolean tcpKeepAlive = true;

    @Override
    public void setConnectionRegistry(ConnectionRegistry registry) {
        this.connectionRegistry = registry;
    }

    public void setSoTimeout(int timeoutMs) {
        this.tcpSoTimeout = timeoutMs;
    }

    @Override
    public void setIdleTimeout(int timeoutMs) {
        this.tcpSoTimeout = timeoutMs;
    }

    public void setKeepAlive(boolean enabled) {
        this.tcpKeepAlive = enabled;
    }

    private void configureSocket(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(tcpKeepAlive);
            if (tcpSoTimeout > 0) {
                socket.setSoTimeout(tcpSoTimeout);
            }
            socket.setReceiveBufferSize(65536);
            socket.setSendBufferSize(65536);
        } catch (Exception ignored) {}
    }

    @Override
    public void listen(int port, RouteRegistry registry, List<Cluster> clusters, List<HttpFilter> customFilters) {
        synchronized (lifecycleLock) {
            if (state == TransportState.RUNNING || state == TransportState.STARTING) {
                return;
            }
            state = TransportState.STARTING;
            DebugUtils.info("TcpProxyTransport starting to listen on port " + port);
            try {
                ServerSocket bound = new ServerSocket(port);
                this.serverSocket = bound;
                state = TransportState.RUNNING;
                Thread listener = new Thread(() -> serverListen(bound, port, clusters),
                        "TcpProxyServer-Listener-" + port);
                listener.setDaemon(true);
                listener.start();
                DebugUtils.info("TcpProxyTransport successfully bound and listening on port " + port);
            } catch (IOException ex) {
                state = TransportState.STOPPED;
                DebugUtils.error("TcpProxyTransport failed to bind on port " + port, ex);
                throw new RuntimeException("TcpProxyTransport failed to bind on port " + port, ex);
            }
        }
    }

    private void serverListen(ServerSocket serverSocket, int port, List<Cluster> clusters) {
        try {
            while (state == TransportState.RUNNING && !serverSocket.isClosed()) {
                try {
                    Socket clientSocket = serverSocket.accept();
                    configureSocket(clientSocket);
                    activeSockets.add(clientSocket);
                    ThreadManager.startVirtual("TcpProxy-Client-" + clientSocket.getRemoteSocketAddress(),
                            () -> handleConnection(clientSocket, clusters));
                } catch (IOException ex) {
                    if (state == TransportState.RUNNING && !serverSocket.isClosed()) {
                        DebugUtils.error("TcpProxyTransport transient error accepting connection on port " + port, ex);
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        break;
                    }
                }
            }
        } finally {
            synchronized (lifecycleLock) {
                if (state == TransportState.RUNNING && this.serverSocket == serverSocket) {
                    state = TransportState.STOPPED;
                }
            }
            if (serverSocket != null && !serverSocket.isClosed()) {
                try {
                    serverSocket.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void handleConnection(Socket clientSocket, List<Cluster> clusters) {
        ConnectionContext ctx = null;
        if (connectionRegistry != null) {
            String remoteAddr = clientSocket.getRemoteSocketAddress() != null
                    ? clientSocket.getRemoteSocketAddress().toString()
                    : (clientSocket.getInetAddress() != null ? clientSocket.getInetAddress().getHostAddress() : "unknown");
            ctx = new ConnectionContextImpl(
                    UUID.randomUUID().toString(),
                    "TCP",
                    remoteAddr,
                    () -> closeQuietly(clientSocket)
            );
            connectionRegistry.registerConnection(ctx);
        }

        Socket nodeSocket = null;
        try {
            // Collect all ONLINE TCP nodes across all clusters
            List<ServerNode> activeNodes = clusters.stream()
                    .filter(c -> c != null && c.getRoutingMode() != Cluster.RoutingMode.TELEMETRY_ONLY)
                    .flatMap(c -> c.getCluster().stream())
                    .filter(n -> n != null && n.status() == NodeStatus.ONLINE
                              && n.routingProtocol() == hexacloud.core.model.RoutingProtocol.TCP)
                    .collect(Collectors.toList());

            if (activeNodes.isEmpty()) {
                DebugUtils.info("TcpProxyTransport: No active TCP nodes available.");
                return;
            }

            // Thread-safe Round-Robin node selection
            int index = (roundRobinIndex.getAndIncrement() & Integer.MAX_VALUE) % activeNodes.size();
            ServerNode selectedNode = activeNodes.get(index);

            String targetHost = selectedNode.getHostWithoutProtocol();
            int targetPort = selectedNode.port();

            // Connect to backend node and measure latency
            long startNanos = System.nanoTime();
            int timeout = 5000;
            nodeSocket = new Socket();
            configureSocket(nodeSocket);
            nodeSocket.connect(new InetSocketAddress(targetHost, targetPort), timeout);
            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;

            // Update passive telemetry & latency metric on the owning cluster
            selectedNode.setLatencyMs((int) latencyMs);
            for (Cluster c : clusters) {
                if (c.getCluster().stream().anyMatch(n -> n != null && n.getId().equals(selectedNode.getId()))) {
                    c.updateTelemetryServer(selectedNode.host(), selectedNode.port(), null, null, null, (int) latencyMs, null);
                    break;
                }
            }

            activeSockets.add(nodeSocket);

            Socket finalNodeSocket = nodeSocket;
            InputStream clientIn = clientSocket.getInputStream();
            OutputStream clientOut = clientSocket.getOutputStream();
            InputStream nodeIn = finalNodeSocket.getInputStream();
            OutputStream nodeOut = finalNodeSocket.getOutputStream();

            final ConnectionContext finalCtx = ctx;
            final AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
            final int idleTimeoutMs = this.tcpSoTimeout;

            // Bidirectional tunneling using virtual threads. Each direction half-closes
            // the opposite peer on EOF; sockets are closed only after both directions end.
            Thread t1 = ThreadManager.startVirtual("TcpProxy-ClientToNode",
                    () -> tunnel(clientIn, nodeOut, clientSocket, finalNodeSocket, finalCtx,
                            lastActivityNanos, idleTimeoutMs));
            Thread t2 = ThreadManager.startVirtual("TcpProxy-NodeToClient",
                    () -> tunnel(nodeIn, clientOut, finalNodeSocket, clientSocket, finalCtx,
                            lastActivityNanos, idleTimeoutMs));

            // Wait for both tunneling threads to finish so cleanup can unregister active sockets
            try {
                t1.join();
                t2.join();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                DebugUtils.info("TcpProxyTransport: Connection handler thread was interrupted.");
            }

        } catch (Exception e) {
            if (connectionRegistry != null && ctx != null) {
                connectionRegistry.notifyError(ctx, e);
            }
            DebugUtils.error("TcpProxyTransport: Exception during socket proxying", e);
        } finally {
            if (connectionRegistry != null && ctx != null) {
                connectionRegistry.unregisterConnection(ctx);
            }
            if (nodeSocket != null) {
                closeQuietly(nodeSocket);
                activeSockets.remove(nodeSocket);
            }
            closeQuietly(clientSocket);
            activeSockets.remove(clientSocket);
        }
    }

    private void tunnel(InputStream in, OutputStream out, Socket inSocket, Socket outSocket) {
        tunnel(in, out, inSocket, outSocket, null);
    }

    private void tunnel(InputStream in, OutputStream out, Socket inSocket, Socket outSocket, ConnectionContext ctx) {
        tunnel(in, out, inSocket, outSocket, ctx, null, 0);
    }

    private void tunnel(InputStream in, OutputStream out, Socket inSocket, Socket outSocket,
                        ConnectionContext ctx, AtomicLong lastActivityNanos, int idleTimeoutMs) {
        byte[] buffer = BUFFER_POOL.poll();
        if (buffer != null) {
            POOL_SIZE.decrementAndGet();
        } else {
            buffer = new byte[8192];
        }
        try {
            while (true) {
                int bytesRead;
                try {
                    bytesRead = in.read(buffer);
                } catch (SocketTimeoutException ste) {
                    if (lastActivityNanos != null && idleTimeoutMs > 0) {
                        long idleMs = (System.nanoTime() - lastActivityNanos.get()) / 1_000_000L;
                        if (idleMs >= idleTimeoutMs) {
                            closeQuietly(inSocket);
                            closeQuietly(outSocket);
                            return;
                        }
                    }
                    continue;
                }
                if (bytesRead == -1) {
                    // Propagate half-close so the opposite peer can finish sending its response.
                    shutdownOutputQuietly(outSocket);
                    return;
                }
                if (bytesRead > 0) {
                    out.write(buffer, 0, bytesRead);
                    out.flush();
                    if (lastActivityNanos != null) {
                        lastActivityNanos.set(System.nanoTime());
                    }
                    if (connectionRegistry != null && ctx != null) {
                        connectionRegistry.touchConnection(ctx);
                    }
                }
            }
        } catch (IOException ignored) {
            // Peer reset or a socket closed by stop()/idle handling: wake the opposite direction.
            closeQuietly(inSocket);
            closeQuietly(outSocket);
        } finally {
            if (POOL_SIZE.incrementAndGet() <= MAX_POOL_SIZE) {
                BUFFER_POOL.offer(buffer);
            } else {
                POOL_SIZE.decrementAndGet();
            }
        }
    }

    private void shutdownOutputQuietly(Socket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.shutdownOutput();
            } catch (IOException ignored) {
            }
        }
    }

    private void closeQuietly(Socket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.close();
            } catch (IOException ignored) {}
        }
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            if (state == TransportState.STOPPED || state == TransportState.NEW) {
                state = TransportState.STOPPED;
                return;
            }
            state = TransportState.STOPPING;
            ServerSocket currentServer = this.serverSocket;
            this.serverSocket = null;
            if (currentServer != null) {
                try {
                    currentServer.close();
                } catch (IOException e) {
                    DebugUtils.error("Error closing TcpProxyTransport server socket", e);
                }
            }
            for (Socket s : activeSockets) {
                closeQuietly(s);
            }
            activeSockets.clear();
            state = TransportState.STOPPED;
            DebugUtils.info("TcpProxyTransport stopped.");
        }
    }

    @Override
    public boolean isRunning() {
        return state == TransportState.RUNNING;
    }
}
