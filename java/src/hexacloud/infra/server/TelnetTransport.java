package hexacloud.infra.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;
import java.util.List;
import hexacloud.core.server.filter.HttpFilter;

import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.TransportState;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionContextImpl;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.concurrent.ThreadManager;

/**
 * Concrete Telnet implementation of ServerTransport bound to a local port
 * and using virtual threads for socket connection handling and command routing.
 */
public class TelnetTransport implements ServerTransport {

    private final Object lifecycleLock = new Object();
    private volatile TransportState state = TransportState.NEW;
    private volatile ServerSocket serverSocket;
    private volatile ConnectionRegistry connectionRegistry;
    private volatile ExecutorService threadPool;
    private final Set<Socket> activeSockets = ConcurrentHashMap.newKeySet();

    @Override
    public void setConnectionRegistry(ConnectionRegistry registry) {
        this.connectionRegistry = registry;
    }

    @Override
    public void listen(int port, RouteRegistry registry, java.util.List<hexacloud.core.cluster.Cluster> clusters, List<HttpFilter> customFilters) {
        synchronized (lifecycleLock) {
            if (state == TransportState.RUNNING || state == TransportState.STARTING) {
                return;
            }
            state = TransportState.STARTING;
            DebugUtils.info("Telnet Transport starting to listen on port " + port);
            hexacloud.core.cluster.Cluster defaultCluster = clusters != null && !clusters.isEmpty() ? clusters.get(0) : null;
            try {
                int backlog = Integer.getInteger("gatebridge.socket.backlog", 1024);
                ServerSocket bound = new ServerSocket(port, backlog);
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
                    activeSockets.add(socket);
                    DebugUtils.info("Telnet Transport accepted new connection from " + socket.getRemoteSocketAddress());
                    pool.execute(() -> conn(socket, registry, cluster));
                } catch (IOException ex) {
                    if (state == TransportState.RUNNING && !serverSocket.isClosed()) {
                        DebugUtils.error("Telnet Transport failed to accept connection on port " + port, ex);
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

    private void conn(Socket socket, RouteRegistry registry, hexacloud.core.cluster.Cluster cluster) {
        ConnectionContext ctx = null;
        if (connectionRegistry != null) {
            String remoteAddr = socket.getRemoteSocketAddress() != null
                    ? socket.getRemoteSocketAddress().toString()
                    : (socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "unknown");
            ctx = new ConnectionContextImpl(
                    UUID.randomUUID().toString(),
                    "TELNET",
                    remoteAddr,
                    () -> {
                        try {
                            socket.close();
                        } catch (IOException ignored) {}
                    }
            );
            connectionRegistry.registerConnection(ctx);
        }

        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
            String clientIp = socket.getInetAddress().getHostAddress();

            String line = in.readLine();
            if (connectionRegistry != null && ctx != null && line != null) {
                connectionRegistry.touchConnection(ctx);
            }
            if(line == null || line.trim().isEmpty()) {
                DebugUtils.info("Telnet received empty connection request from " + socket.getRemoteSocketAddress());
                return;
            }

            DebugUtils.info("Telnet received raw command line: '" + line + "'");

            String[] tokens = line.split(" ", 3);
            String command;
            String args;

            hexacloud.core.cluster.Cluster targetCluster = cluster;
            RouteRegistry targetRegistry = registry;

            if(tokens.length >= 2) {
                String token = tokens[0];
                for (hexacloud.core.cluster.Cluster c : hexacloud.core.cluster.ClusterRegistry.getInstance().getClusters()) {
                    if (token.equals(c.getSecret())) {
                        targetCluster = c;
                        targetRegistry = c.getRouteRegistry();
                        break;
                    }
                }
            }

            if(!targetCluster.isIpAllowed(clientIp)) {
                out.println("ERROR: IP not allowed");
                return;
            }

            if(!targetCluster.checkRateLimit(clientIp)) {
                out.println("ERROR: Too many requests");
                return;
            }

            if(targetCluster.isRequireToken()) {
                if(tokens.length < 2) {
                    out.println("ERROR: Authentication required");
                    return;
                }
                String token = tokens[0];
                if(!targetCluster.authenticate(token)) {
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

            if(handler == null) {
                DebugUtils.error("Telnet: Unknown command '" + command + "' received from client.");
                out.println("Unknown command " + command);
                return;
            }

            DebugUtils.info("Telnet: Executing route handler for command '" + command + "' with args '" + args + "'");
            handler.accept(args, out);
            DebugUtils.info("Telnet: Successfully completed request handler for command '" + command + "'");

        } catch(Exception ex) {
            if (connectionRegistry != null && ctx != null) {
                connectionRegistry.notifyError(ctx, ex);
            }
            DebugUtils.error("Failed to process request from client", ex);
        } finally {
            if (connectionRegistry != null && ctx != null) {
                connectionRegistry.unregisterConnection(ctx);
            }
            activeSockets.remove(socket);
            try {
                socket.close();
            } catch(IOException ex) {
                DebugUtils.error("Failed to close client socket", ex);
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
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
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
