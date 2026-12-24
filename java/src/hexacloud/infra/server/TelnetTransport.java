package hexacloud.infra.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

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

/**
 * Concrete Telnet implementation of ServerTransport bound to a local port
 * and using virtual threads for socket connection handling and command routing.
 */
public class TelnetTransport implements ServerTransport {

    private static final int DEFAULT_READ_TIMEOUT_MS = 30000;

    private static final int DEFAULT_MAX_LINE_LENGTH = 8192;

    private static final int ACCEPT_RETRY_DELAY_MS = 50;

    private static final long CAP_LOG_INTERVAL_MS = 5000L;

    private final Object lifecycleLock = new Object();

    private volatile TransportState state = TransportState.NEW;

    private volatile ServerSocket serverSocket;

    private volatile ConnectionRegistry connectionRegistry;

    private volatile ExecutorService threadPool;

    private volatile PerformanceProfile performanceProfile = PerformanceProfile.STANDARD;

    private volatile Integer configuredMaxConnections;

    private volatile int maxLineLength = DEFAULT_MAX_LINE_LENGTH;

    private volatile int readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;

    private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();

    private final AtomicInteger activeConnections = new AtomicInteger(0);

    private final java.util.concurrent.atomic.AtomicLong lastCapLogMs = new java.util.concurrent.atomic.AtomicLong(0L);

    @Override
    public void setConnectionRegistry(ConnectionRegistry registry) {
        this.connectionRegistry = registry;
    }

    @Override
    public void setPerformanceProfile(PerformanceProfile profile) {
        if (profile != null) {
            this.performanceProfile = profile;
        }
    }

    @Override
    public void setIdleTimeout(int timeoutMs) {
        if (timeoutMs > 0) {
            this.readTimeoutMs = timeoutMs;
        }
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
    public void listen(int port, RouteRegistry registry, List<hexacloud.core.cluster.Cluster> clusters, List<HttpFilter> customFilters) {
        synchronized (lifecycleLock) {
            if (state == TransportState.RUNNING || state == TransportState.STARTING) {
                return;
            }
            state = TransportState.STARTING;
            DebugUtils.info("Telnet Transport starting to listen on port " + port);
            hexacloud.core.cluster.Cluster defaultCluster = clusters != null && !clusters.isEmpty() ? clusters.get(0) : null;
            try {
                configuredMaxConnections = SocketConfigurer.optionalIntProperty("gatebridge.telnet.max.connections");
                maxLineLength = Math.max(64, SocketConfigurer.intProperty("gatebridge.telnet.maxLineLength", DEFAULT_MAX_LINE_LENGTH));
                Integer readTimeoutProp = SocketConfigurer.optionalIntProperty("gatebridge.telnet.readTimeoutMs");
                if (readTimeoutProp != null && readTimeoutProp > 0) {
                    readTimeoutMs = readTimeoutProp;
                }
                ServerSocket bound = SocketConfigurer.openServerSocket(port);
                this.serverSocket = bound;
                this.threadPool = ThreadManager.newVirtualThreadPool();
                state = TransportState.RUNNING;
                Thread listener = new Thread(() -> serverListen(bound, port, registry, defaultCluster),
                        "TelnetServer-Listener-" + port);
                listener.setDaemon(true);
                listener.start();
                DebugUtils.info("Telnet Transport successfully bound and listening on port " + port);
            } catch (IOException ex) {
                this.serverSocket = null;
                if (this.threadPool != null) {
                    this.threadPool.shutdownNow();
                    this.threadPool = null;
                }
                state = TransportState.STOPPED;
                DebugUtils.error("Telnet Transport failed to open port " + port, ex);
                throw new RuntimeException("Telnet Transport failed to bind on port " + port, ex);
            }
        }
    }

    private void serverListen(ServerSocket serverSocket, int port, RouteRegistry registry, hexacloud.core.cluster.Cluster cluster) {
        ExecutorService pool = this.threadPool;
        try {
            while (state == TransportState.RUNNING && !serverSocket.isClosed()) {
                try {
                    Socket socket = serverSocket.accept();
                    if (!reserveConnection()) {
                        closeQuietly(socket);
                        logCapRateLimited(port);
                        continue;
                    }
                    try {
                        SocketConfigurer.configureClientSocket(socket, true, readTimeoutMs);
                        activeSockets.add(socket);
                        DebugUtils.info("Telnet Transport accepted new connection from " + socket.getRemoteSocketAddress());
                        pool.execute(() -> {
                            try {
                                conn(socket, registry, cluster);
                            } finally {
                                activeConnections.decrementAndGet();
                            }
                        });
                    } catch (RejectedExecutionException rejected) {
                        activeConnections.decrementAndGet();
                        activeSockets.remove(socket);
                        closeQuietly(socket);
                        if (state == TransportState.RUNNING) {
                            DebugUtils.error("Telnet Transport rejected connection because executor is shut down", rejected);
                        } else {
                            break;
                        }
                    } catch (RuntimeException runtimeFailure) {
                        activeConnections.decrementAndGet();
                        activeSockets.remove(socket);
                        closeQuietly(socket);
                        DebugUtils.error("Telnet Transport failed to prepare accepted connection", runtimeFailure);
                    }
                } catch (IOException ex) {
                    if (state == TransportState.RUNNING && !serverSocket.isClosed()) {
                        DebugUtils.error("Telnet Transport failed to accept connection on port " + port, ex);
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

    private void logCapRateLimited(int port) {
        long now = System.currentTimeMillis();
        long last = lastCapLogMs.get();
        if (last == 0L || now - last >= CAP_LOG_INTERVAL_MS) {
            if (lastCapLogMs.compareAndSet(last, now)) {
                DebugUtils.error("Telnet Transport connection cap reached on port " + port + "; closing excess connection.");
            }
        }
    }

    private void conn(Socket socket, RouteRegistry registry, hexacloud.core.cluster.Cluster cluster) {
        ConnectionContext ctx = null;
        if (connectionRegistry != null) {
            String remoteAddr = socket.getRemoteSocketAddress() != null
                    ? socket.getRemoteSocketAddress().toString()
                    : (socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "unknown");
            ctx = new ConnectionContextImpl(
                    ConnectionIds.next(),
                    "TELNET",
                    remoteAddr,
                    () -> closeQuietly(socket)
            );
            connectionRegistry.registerConnection(ctx);
        }

        try {
            PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
            String clientIp = socket.getInetAddress().getHostAddress();

            String line = readBoundedLine(socket.getInputStream(), maxLineLength);
            if (connectionRegistry != null && ctx != null && line != null) {
                connectionRegistry.touchConnection(ctx);
            }
            if (line == null || line.trim().isEmpty()) {
                DebugUtils.info("Telnet received empty connection request from " + socket.getRemoteSocketAddress());
                return;
            }

            DebugUtils.info("Telnet received raw command line: '" + line + "'");

            String[] tokens = splitTokens(line, 3);
            String command;
            String args;

            hexacloud.core.cluster.Cluster targetCluster = cluster;
            RouteRegistry targetRegistry = registry;

            if (tokens.length >= 2) {
                String token = tokens[0];
                for (hexacloud.core.cluster.Cluster c : hexacloud.core.cluster.ClusterRegistry.getInstance().getClusters()) {
                    if (token.equals(c.getSecret())) {
                        targetCluster = c;
                        targetRegistry = c.getRouteRegistry();
                        break;
                    }
                }
            }

            if (!targetCluster.isIpAllowed(clientIp)) {
                out.println("ERROR: IP not allowed");
                return;
            }

            if (!targetCluster.checkRateLimit(clientIp)) {
                out.println("ERROR: Too many requests");
                return;
            }

            if (targetCluster.isRequireToken()) {
                if (tokens.length < 2) {
                    out.println("ERROR: Authentication required");
                    return;
                }
                String token = tokens[0];
                if (!targetCluster.authenticate(token)) {
                    out.println("ERROR: Unauthorized");
                    return;
                }
                command = tokens[1].toUpperCase();
                args = tokens.length > 2 ? tokens[2].trim() : "";
            } else {
                command = tokens[0].toUpperCase();
                String firstTokenArgs = tokens.length > 1 ? tokens[1].trim() : "";
                args = tokens.length > 2 ? (firstTokenArgs + " " + tokens[2].trim()).trim() : firstTokenArgs;
            }

            BiConsumer<String, PrintWriter> handler = targetRegistry.getRoutes().get(command);

            if (handler == null) {
                DebugUtils.error("Telnet: Unknown command '" + command + "' received from client.");
                out.println("Unknown command " + command);
                return;
            }

            DebugUtils.info("Telnet: Executing route handler for command '" + command + "' with args '" + args + "'");
            handler.accept(args, out);
            DebugUtils.info("Telnet: Successfully completed request handler for command '" + command + "'");

        } catch (Exception ex) {
            if (connectionRegistry != null && ctx != null) {
                connectionRegistry.notifyError(ctx, ex);
            }
            DebugUtils.error("Failed to process request from client", ex);
        } finally {
            if (connectionRegistry != null && ctx != null) {
                connectionRegistry.unregisterConnection(ctx);
            }
            activeSockets.remove(socket);
            closeQuietly(socket);
        }
    }

    /**
     * Reads a single line using a hard byte limit so a client cannot grow memory
     * without bound by never sending a newline.
     */
    private static String readBoundedLine(InputStream in, int maxBytes) throws IOException {
        byte[] chunk = new byte[1024];
        ByteArrayOutputStream line = new ByteArrayOutputStream(Math.min(128, maxBytes));
        boolean sawAny = false;
        while (true) {
            int n = in.read(chunk, 0, chunk.length);
            if (n == -1) {
                return sawAny ? decodeLine(line) : null;
            }
            sawAny = true;
            for (int i = 0; i < n; i++) {
                byte byteVal = chunk[i];
                if (byteVal == '\n') {
                    return decodeLine(line);
                }
                if (line.size() >= maxBytes) {
                    throw new IOException("Telnet command line exceeds maximum length of " + maxBytes + " bytes");
                }
                line.write(byteVal);
            }
        }
    }

    private static String decodeLine(ByteArrayOutputStream line) {
        byte[] bytes = line.toByteArray();
        int len = bytes.length;
        if (len > 0 && bytes[len - 1] == '\r') {
            len--;
        }
        return new String(bytes, 0, len, StandardCharsets.UTF_8);
    }

    private static String[] splitTokens(String line, int maxTokens) {
        int len = line.length();
        String[] tokens = new String[maxTokens];
        int count = 0;
        int pos = 0;
        while (count < maxTokens - 1) {
            while (pos < len && line.charAt(pos) == ' ') pos++;
            if (pos >= len) break;
            int start = pos;
            while (pos < len && line.charAt(pos) != ' ') pos++;
            tokens[count++] = line.substring(start, pos);
        }
        if (count < maxTokens) {
            while (pos < len && line.charAt(pos) == ' ') pos++;
            if (pos < len) {
                tokens[count++] = line.substring(pos);
            }
        }
        if (count == 0) {
            return new String[0];
        }
        String[] result = new String[count];
        System.arraycopy(tokens, 0, result, 0, count);
        return result;
    }

    private void closeQuietly(Socket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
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
            if (currentServer != null && !currentServer.isClosed()) {
                try {
                    currentServer.close();
                } catch (IOException e) {
                    DebugUtils.error("Error closing Telnet server socket", e);
                }
            }
            for (Socket socket : activeSockets) {
                closeQuietly(socket);
            }
            activeSockets.clear();
            ExecutorService pool = this.threadPool;
            this.threadPool = null;
            if (pool != null) {
                pool.shutdownNow();
            }
            state = TransportState.STOPPED;
            DebugUtils.info("Telnet Transport stopped.");
        }
    }

    @Override
    public boolean isRunning() {
        return state == TransportState.RUNNING;
    }
}
