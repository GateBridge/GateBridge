package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.config.ClusterConfig;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.RoutingProtocol;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.TransportState;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionContextImpl;
import hexacloud.core.server.connection.ConnectionIds;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Concrete Layer 4 (Network Level) TCP Proxy Implementation of ServerTransport.
 * Accepts raw TCP connections, routes traffic via Round-Robin load balancing across
 * active cluster nodes, measures connection latency, and tunnels bytes bidirectionally using virtual threads.
 */
public class TcpProxyTransport implements ServerTransport {

    private static final int MAX_POOL_SIZE = 512;

    private static final int TUNNEL_BUFFER_SIZE = 8192;

    private static final int ACCEPT_RETRY_DELAY_MS = 50;

    private static final long NO_NODE_LOG_INTERVAL_MS = 5000L;

    private final Object lifecycleLock = new Object();

    private volatile TransportState state = TransportState.NEW;

    private volatile ServerSocket serverSocket;

    private volatile ConnectionRegistry connectionRegistry;

    private final AtomicInteger roundRobinIndex = new AtomicInteger(0);

    private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();

    private final AtomicInteger activeConnections = new AtomicInteger(0);

    private final AtomicLong lastNoNodeLogMs = new AtomicLong(0L);

    private static final AtomicInteger POOL_SIZE = new AtomicInteger(0);

    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> BUFFER_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    private volatile int tcpSoTimeout = 30000;

    private volatile boolean tcpKeepAlive = true;

    private volatile PerformanceProfile performanceProfile = PerformanceProfile.STANDARD;

    private volatile Integer configuredMaxConnections;

    private volatile int connectMaxAttempts;

    @Override
    public void setConnectionRegistry(ConnectionRegistry registry) {
        this.connectionRegistry = registry;
    }

    @Override
    public void setPerformanceProfile(PerformanceProfile profile) {
        if (profile != null) {
            this.performanceProfile = profile;
            hexacloud.core.utils.network.HttpClientPoolConfig.applyProfile(profile);
        }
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

    private int effectiveMaxConnections() {
        return SocketConfigurer.effectiveMaxConnections(configuredMaxConnections, performanceProfile);
    }

    private boolean reserveConnection() {
        int cap = effectiveMaxConnections();
        if (cap <= 0) {
            activeConnections.incrementAndGet();
            return true;
        }
        while (true) {
            int current = activeConnections.get();
            if (current >= cap) {
                return false;
            }
            if (activeConnections.compareAndSet(current, current + 1)) {
                return true;
            }
        }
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
                configuredMaxConnections = SocketConfigurer.optionalIntProperty("gatebridge.tcp.max.connections");
                connectMaxAttempts = Math.max(0, SocketConfigurer.intProperty("gatebridge.tcp.connect.maxAttempts", 0));
                ServerSocket bound = SocketConfigurer.openServerSocket(port);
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
                    if (!reserveConnection()) {
                        closeQuietly(clientSocket);
                        DebugUtils.error("TcpProxyTransport: connection cap reached on port " + port + "; rejecting client.");
                        continue;
                    }
                    try {
                        SocketConfigurer.configureClientSocket(clientSocket, tcpKeepAlive, tcpSoTimeout);
                        activeSockets.add(clientSocket);
                        String threadName = "TcpProxy-Client-" + clientSocket.getRemoteSocketAddress();
                        ThreadManager.startVirtual(threadName, () -> {
                            try {
                                handleConnection(clientSocket, clusters);
                            } finally {
                                activeConnections.decrementAndGet();
                            }
                        });
                    } catch (RuntimeException spawnFailure) {
                        activeConnections.decrementAndGet();
                        activeSockets.remove(clientSocket);
                        closeQuietly(clientSocket);
                        DebugUtils.error("TcpProxyTransport: failed to start client handler", spawnFailure);
                    }
                } catch (IOException ex) {
                    if (state == TransportState.RUNNING && !serverSocket.isClosed()) {
                        DebugUtils.error("TcpProxyTransport transient error accepting connection on port " + port, ex);
                        SocketConfigurer.sleepAfterAcceptError(ACCEPT_RETRY_DELAY_MS);
                        if (Thread.currentThread().isInterrupted()) {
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

    private static final class NodeTarget {
        final ServerNode node;

        final Cluster cluster;

        NodeTarget(ServerNode node, Cluster cluster) {
            this.node = node;
            this.cluster = cluster;
        }
    }

    private void handleConnection(Socket clientSocket, List<Cluster> clusters) {
        ConnectionContext ctx = null;
        Socket nodeSocket = null;
        try {
            // One pass over the cluster snapshots: collect eligible TCP nodes together
            // with their owning cluster. No streams and no second cluster scan.
            List<NodeTarget> eligible = new ArrayList<>();
            if (clusters != null) {
                for (int cIdx = 0; cIdx < clusters.size(); cIdx++) {
                    Cluster cluster = clusters.get(cIdx);
                    if (cluster == null || cluster.getRoutingMode() == Cluster.RoutingMode.TELEMETRY_ONLY) {
                        continue;
                    }
                    List<ServerNode> nodes = cluster.getClusterSnapshot();
                    for (int i = 0; i < nodes.size(); i++) {
                        ServerNode node = nodes.get(i);
                        if (node != null && node.status() == NodeStatus.ONLINE
                                && node.routingProtocol() == RoutingProtocol.TCP) {
                            eligible.add(new NodeTarget(node, cluster));
                        }
                    }
                }
            }

            if (eligible.isEmpty()) {
                logNoNodeRateLimited();
                return;
            }

            if (connectionRegistry != null) {
                String remoteAddr = clientSocket.getRemoteSocketAddress() != null
                        ? clientSocket.getRemoteSocketAddress().toString()
                        : (clientSocket.getInetAddress() != null ? clientSocket.getInetAddress().getHostAddress() : "unknown");
                ctx = new ConnectionContextImpl(
                        ConnectionIds.next(),
                        "TCP",
                        remoteAddr,
                        () -> closeQuietly(clientSocket)
                );
                connectionRegistry.registerConnection(ctx);
            }

            int count = eligible.size();
            int start = (roundRobinIndex.getAndIncrement() & Integer.MAX_VALUE) % count;
            int maxAttempts = count;
            if (connectMaxAttempts > 0 && connectMaxAttempts < count) {
                maxAttempts = connectMaxAttempts;
            }

            Exception lastConnectFailure = null;
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                NodeTarget target = eligible.get((start + attempt) % count);
                ServerNode candidate = target.node;
                String targetHost = candidate.getHostWithoutProtocol();
                int targetPort = candidate.port();
                int timeout = target.cluster != null ? target.cluster.getTimeoutMs() : ClusterConfig.DEFAULT_CONNECT_TIMEOUT_MS;
                if (timeout <= 0) {
                    timeout = ClusterConfig.DEFAULT_CONNECT_TIMEOUT_MS;
                }

                long startNanos = System.nanoTime();
                Socket candidateSocket = new Socket();
                try {
                    SocketConfigurer.configureBackendSocket(candidateSocket, tcpKeepAlive, tcpSoTimeout);
                    candidateSocket.connect(new InetSocketAddress(targetHost, targetPort), timeout);
                    long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;

                    if (target.cluster != null) {
                        target.cluster.reportNodeSuccess(candidate.getId());
                    }
                    candidate.setLatencyMs((int) latencyMs);

                    nodeSocket = candidateSocket;
                    break;
                } catch (Exception connectFailure) {
                    lastConnectFailure = connectFailure;
                    closeQuietly(candidateSocket);
                    if (target.cluster != null) {
                        target.cluster.reportNodeFailure(candidate.getId(), connectFailure);
                    }
                    DebugUtils.error("TcpProxyTransport: failed to connect to node " + candidate.getId()
                            + " (" + targetHost + ":" + targetPort + "), trying next eligible node", connectFailure);
                }
            }

            if (nodeSocket == null) {
                if (lastConnectFailure != null) {
                    throw lastConnectFailure;
                }
                throw new IOException("No TCP backend node could be connected");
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

    private void logNoNodeRateLimited() {
        long now = System.currentTimeMillis();
        long last = lastNoNodeLogMs.get();
        if (last == 0L || now - last >= NO_NODE_LOG_INTERVAL_MS) {
            if (lastNoNodeLogMs.compareAndSet(last, now)) {
                DebugUtils.info("TcpProxyTransport: No active TCP nodes available.");
            }
        }
    }

    private void tunnel(InputStream in, OutputStream out, Socket inSocket, Socket outSocket,
                        ConnectionContext ctx, AtomicLong lastActivityNanos, int idleTimeoutMs) {
        byte[] buffer = BUFFER_POOL.poll();
        if (buffer != null) {
            POOL_SIZE.decrementAndGet();
        } else {
            buffer = new byte[TUNNEL_BUFFER_SIZE];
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
