package hexacloud.infra.server;

import io.undertow.Undertow;
import io.undertow.UndertowOptions;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.server.GatewayMetrics;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.TransportState;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.server.route.RouteResolution;
import hexacloud.core.server.route.PathResolver;
import hexacloud.core.server.filter.HttpFilter;
import hexacloud.core.server.filter.HttpRequest;
import hexacloud.core.server.filter.HttpResponse;
import hexacloud.core.server.filter.Order;
import hexacloud.core.server.filter.builtin.IpRestrictionFilter;
import hexacloud.core.server.filter.builtin.RateLimitFilter;
import hexacloud.core.server.filter.builtin.TokenAuthFilter;
import hexacloud.core.server.filter.builtin.CorsFilter;
import hexacloud.core.server.filter.HttpFilterChainImpl;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.common.FastUtf8PrintWriter;
import hexacloud.core.utils.concurrent.ThreadManager;

import java.io.PrintWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionContextImpl;
import hexacloud.core.server.connection.ConnectionIds;
import hexacloud.core.server.connection.ConnectionRegistry;

public class UndertowHttpTransport implements ServerTransport {

    private final Object lifecycleLock = new Object();

    private volatile TransportState state = TransportState.NEW;

    private volatile Undertow server;

    private volatile ConnectionRegistry connectionRegistry;

    private volatile java.util.concurrent.ExecutorService virtualExecutor;

    private volatile int httpIdleTimeoutMs = Integer.getInteger("gatebridge.http.idleTimeoutMs", 60000);

    private final HttpErrorHandler errorHandler = new DefaultHttpErrorHandler();

    private final java.util.concurrent.atomic.AtomicInteger activeRequests = new java.util.concurrent.atomic.AtomicInteger(0);

    private volatile ReverseProxyService reverseProxyService;

    private volatile PerformanceProfile performanceProfile = PerformanceProfile.STANDARD;

    private final List<HttpFilter> activeFilters = new CopyOnWriteArrayList<>();

    private hexacloud.core.ports.SslContextPort sslContextPort;

    // Cached runtime configuration: read in listen()/setPerformanceProfile(), never per request.
    private volatile int activeRequestsCap;

    private volatile boolean legacySinglePortAdmin;

    private volatile boolean connectionRegistryEnabled = true;

    private volatile boolean socketLifecycleEnabled = true;

    private void refreshRuntimeConfiguration() {
        PerformanceProfile profile = this.performanceProfile != null ? this.performanceProfile : PerformanceProfile.STANDARD;
        String capProp = System.getProperty("gatebridge.active.requests.cap");
        int cap = profile.getActiveRequestsCap();
        if (capProp != null && !capProp.trim().isEmpty()) {
            try {
                cap = Integer.parseInt(capProp.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        activeRequestsCap = cap > 0 ? cap : 0;
        legacySinglePortAdmin = Boolean.parseBoolean(System.getProperty("gatebridge.admin.legacy.singleport", "false"));
        connectionRegistryEnabled = Boolean.parseBoolean(System.getProperty("gatebridge.connection.registry.enabled", "true"));
        socketLifecycleEnabled = Boolean.parseBoolean(System.getProperty("gatebridge.socket.lifecycle.enabled", "true"));
    }

    @Override
    public void setConnectionRegistry(ConnectionRegistry registry) {
        this.connectionRegistry = registry;
    }

    @Override
    public void setIdleTimeout(int timeoutMs) {
        this.httpIdleTimeoutMs = timeoutMs;
    }

    private void rebuildFilters(List<Cluster> clusters, List<HttpFilter> customFilters) {
        activeFilters.clear();
        
        // CORS filter is always the first filter in the chain
        activeFilters.add(new CorsFilter());

        if (clusters != null) {
            for (Cluster cluster : clusters) {
                String allowedIps = cluster.getAllowedIps();
                if (allowedIps != null && !allowedIps.trim().isEmpty()) {
                    activeFilters.add(new IpRestrictionFilter(cluster));
                }
                if (cluster.getRateLimitRequests() > 0 && cluster.getRateLimitDurationSeconds() > 0) {
                    activeFilters.add(new RateLimitFilter(cluster));
                }
                if (cluster.isRequireToken()) {
                    activeFilters.add(new TokenAuthFilter(cluster));
                }
            }
        }
        activeFilters.addAll(customFilters);

        // Sort custom filters by @Order annotation value (if present)
        activeFilters.sort((f1, f2) -> {
            int o1 = f1.getClass().isAnnotationPresent(Order.class) ? f1.getClass().getAnnotation(Order.class).value() : 100;
            int o2 = f2.getClass().isAnnotationPresent(Order.class) ? f2.getClass().getAnnotation(Order.class).value() : 100;
            return Integer.compare(o1, o2);
        });
    }

    @Override
    public void setPerformanceProfile(PerformanceProfile profile) {
        if (profile != null) {
            this.performanceProfile = profile;
            refreshRuntimeConfiguration();
            hexacloud.core.utils.network.HttpClientPoolConfig.applyProfile(profile);
            ReverseProxyService current = this.reverseProxyService;
            if (current != null) {
                current.setPerformanceProfile(profile);
            }
        }
    }

    private ReverseProxyService reverseProxyService() {
        ReverseProxyService current = this.reverseProxyService;
        if (current == null) {
            synchronized (this) {
                current = this.reverseProxyService;
                if (current == null) {
                    hexacloud.core.utils.network.HttpClientPoolConfig.applyProfile(this.performanceProfile);
                    current = new ReverseProxyService(new hexacloud.core.utils.network.PooledHttpProxyClient(), errorHandler);
                    current.setPerformanceProfile(this.performanceProfile);
                    this.reverseProxyService = current;
                }
            }
        }
        return current;
    }

    public hexacloud.core.server.PerformanceProfile getPerformanceProfile() {
        return performanceProfile;
    }

    public void setSslContext(hexacloud.core.ports.SslContextPort sslContextPort) {
        this.sslContextPort = sslContextPort;
    }

    @Override
    public void listen(int port, RouteRegistry registry, List<Cluster> clusters, List<HttpFilter> customFilters) {
        synchronized (lifecycleLock) {
            if (state == TransportState.RUNNING || state == TransportState.STARTING) {
                return;
            }
            state = TransportState.STARTING;
            try {
            refreshRuntimeConfiguration();
            rebuildFilters(clusters, customFilters);
            io.undertow.connector.ByteBufferPool bufferPool = createByteBufferPool();
            Undertow.Builder builder = Undertow.builder()
                    .addHttpListener(port, "0.0.0.0")
                    .setByteBufferPool(bufferPool);
            
            if (sslContextPort != null && sslContextPort.isSslEnabled()) {
                builder.addHttpsListener(sslContextPort.getSslPort(), "0.0.0.0", sslContextPort.getSslContext());
            }
 
            PerformanceProfile profile = this.performanceProfile != null ? this.performanceProfile : PerformanceProfile.STANDARD;
            if (profile == PerformanceProfile.MAX_PERFORMANCE) {
                builder.setServerOption(UndertowOptions.ALWAYS_SET_KEEP_ALIVE, true)
                        .setServerOption(UndertowOptions.BUFFER_PIPELINED_DATA, false)
                        .setServerOption(UndertowOptions.RECORD_REQUEST_START_TIME, false)
                        .setServerOption(UndertowOptions.ENABLE_STATISTICS, false)
                        .setSocketOption(org.xnio.Options.BACKLOG, 16384)
                        .setSocketOption(org.xnio.Options.TCP_NODELAY, true)
                        .setSocketOption(org.xnio.Options.REUSE_ADDRESSES, true)
                        .setIoThreads(Math.max(Runtime.getRuntime().availableProcessors(), 2))
                        .setWorkerThreads(Runtime.getRuntime().availableProcessors() * 8);
            } else {
                builder.setServerOption(UndertowOptions.ALWAYS_SET_KEEP_ALIVE, true)
                        .setServerOption(UndertowOptions.BUFFER_PIPELINED_DATA, false)
                        .setServerOption(UndertowOptions.RECORD_REQUEST_START_TIME, false)
                        .setServerOption(UndertowOptions.ENABLE_STATISTICS, false)
                        .setSocketOption(org.xnio.Options.BACKLOG, 8192)
                        .setSocketOption(org.xnio.Options.TCP_NODELAY, true)
                        .setSocketOption(org.xnio.Options.REUSE_ADDRESSES, true)
                        .setIoThreads(Math.max(Runtime.getRuntime().availableProcessors() / 2, 2))
                        .setWorkerThreads(Runtime.getRuntime().availableProcessors() * 2);
            }

            if (profile.getRequestParseTimeoutMs() > 0) {
                builder.setServerOption(UndertowOptions.REQUEST_PARSE_TIMEOUT, profile.getRequestParseTimeoutMs());
            }
            if (profile.getMaxHeaderSize() > 0) {
                builder.setServerOption(UndertowOptions.MAX_HEADER_SIZE, profile.getMaxHeaderSize());
            }
            int noRequestTimeout = httpIdleTimeoutMs > 0 ? httpIdleTimeoutMs : profile.getNoRequestTimeoutMs();
            if (noRequestTimeout > 0) {
                builder.setServerOption(UndertowOptions.NO_REQUEST_TIMEOUT, noRequestTimeout);
            }
            if (profile.getIdleTimeoutMs() > 0) {
                builder.setServerOption(UndertowOptions.IDLE_TIMEOUT, profile.getIdleTimeoutMs());
            }

            virtualExecutor = ThreadManager.newVirtualThreadPool();

            builder.setHandler(new HttpHandler() {
                @Override
                public void handleRequest(HttpServerExchange exchange) throws Exception {
                    String path = exchange.getRequestPath();
                    if ("/health".equals(path)) {
                        respondJson(exchange, 200, "{\"status\":\"UP\"}");
                        return;
                    }
                    if ("/ready".equals(path)) {
                        boolean ready = GatewayMetrics.isReady();
                        respondJson(exchange, ready ? 200 : 503, ready ? "{\"status\":\"READY\"}" : "{\"status\":\"NOT_READY\"}");
                        return;
                    }

                    RouteResolution resolution = PathResolver.resolve(path, exchange.getRequestHeaders().getFirst(io.undertow.util.Headers.HOST), registry);
                    int cap = activeRequestsCap;
                    if (exchange.isInIoThread()) {
                        if (cap <= 0 || activeRequests.incrementAndGet() <= cap) {
                            exchange.dispatch(virtualExecutor, () -> {
                                GatewayMetrics.requestStarted();
                                try {
                                    processRequest(exchange, registry, resolution);
                                } catch (Exception e) {
                                    handleError(exchange, e);
                                } finally {
                                    GatewayMetrics.requestFinished();
                                    if (cap > 0) activeRequests.decrementAndGet();
                                }
                            });
                        } else {
                            if (cap > 0) activeRequests.decrementAndGet();
                            exchange.setStatusCode(503);
                            exchange.getResponseHeaders().put(io.undertow.util.Headers.CONTENT_TYPE, "text/plain");
                            exchange.getResponseSender().send("503 Service Unavailable - Gateway Overloaded");
                        }
                        return;
                    }
                    GatewayMetrics.requestStarted();
                    try {
                        processRequest(exchange, registry, resolution);
                    } catch (Exception e) {
                        handleError(exchange, e);
                    } finally {
                        GatewayMetrics.requestFinished();
                    }
                }
            });

            server = builder.build();
            server.start();
            state = TransportState.RUNNING;
            GatewayMetrics.setReady(true);
            DebugUtils.info("HTTP Transport (Undertow) successfully bound and listening on port " + port);
            } catch (Exception e) {
                server = null;
                if (virtualExecutor != null) {
                    virtualExecutor.shutdownNow();
                    virtualExecutor = null;
                }
                state = TransportState.STOPPED;
                DebugUtils.error("HTTP Transport (Undertow) failed to start on port " + port, e);
                throw new RuntimeException("HTTP Transport (Undertow) failed to start on port " + port, e);
            }
        }
    }

    private static final io.undertow.util.AttachmentKey<ConnectionContext> CONNECTION_CONTEXT_KEY = io.undertow.util.AttachmentKey.create(ConnectionContext.class);

    io.undertow.connector.ByteBufferPool createByteBufferPool() {
        // Requests are handled on short-lived virtual threads, so a thread-local
        // cache would strand one pooled buffer per request until GC. Cache in the
        // shared pool instead: zero thread-local cache, large global pool.
        return new io.undertow.server.DefaultByteBufferPool(
                false,
                4096,
                2048,
                0,
                0
        );
    }

    String generateConnectionId() {
        return ConnectionIds.next();
    }

    private static void respondJson(HttpServerExchange exchange, int status, String json) {
        exchange.setStatusCode(status);
        exchange.getResponseHeaders().put(io.undertow.util.Headers.CONTENT_TYPE, "application/json; charset=utf-8");
        exchange.getResponseSender().send(json);
    }

    private void processRequest(HttpServerExchange exchange, RouteRegistry registry, RouteResolution resolution) {
        ConnectionContext legacyCtx = null;
        ConnectionContext requestCtx = null;
        boolean registryEnabled = connectionRegistryEnabled;
        boolean socketLifecycleEnabled = this.socketLifecycleEnabled;

        if (registryEnabled && connectionRegistry != null) {
            io.undertow.server.ServerConnection connection = exchange.getConnection();
            if (socketLifecycleEnabled && connection != null) {
                ConnectionContext ctx = connection.getAttachment(CONNECTION_CONTEXT_KEY);
                if (isStaleContext(ctx)) {
                    synchronized (connection) {
                        ctx = connection.getAttachment(CONNECTION_CONTEXT_KEY);
                        if (isStaleContext(ctx)) {
                            final io.undertow.server.ServerConnection ownedConnection = connection;
                            String remoteAddr = exchange.getSourceAddress() != null
                                    ? exchange.getSourceAddress().toString()
                                    : "unknown";
                            ctx = new ConnectionContextImpl(ConnectionIds.next(), "HTTP", remoteAddr, () -> {
                                try {
                                    if (ownedConnection.isOpen()) {
                                        ownedConnection.close();
                                    }
                                } catch (Exception ignored) {
                                }
                            });
                            connection.putAttachment(CONNECTION_CONTEXT_KEY, ctx);
                            connectionRegistry.registerConnection(ctx);
                            ConnectionContext finalCtx = ctx;
                            connection.addCloseListener(conn -> {
                                connectionRegistry.unregisterConnection(finalCtx);
                            });
                        } else {
                            connectionRegistry.touchConnection(ctx);
                        }
                    }
                } else {
                    connectionRegistry.touchConnection(ctx);
                }
                requestCtx = ctx;
            } else {
                String remoteAddr = exchange.getSourceAddress() != null
                        ? exchange.getSourceAddress().toString()
                        : "unknown";
                legacyCtx = new ConnectionContextImpl(ConnectionIds.next(), "HTTP", remoteAddr);
                connectionRegistry.registerConnection(legacyCtx);
                requestCtx = legacyCtx;
            }
        }
        try {
            try {
                UndertowHttpRequestImpl req = new UndertowHttpRequestImpl(exchange);
                UndertowHttpResponseImpl res = new UndertowHttpResponseImpl(exchange);

                // Inline default CorsFilter optimization
                if (activeFilters.size() == 1 && activeFilters.get(0) instanceof CorsFilter) {
                    res.setHeader("Access-Control-Allow-Origin", "*");
                    res.setHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS, PUT, DELETE");
                    res.setHeader("Access-Control-Allow-Headers", "X-Cluster-Token, Content-Type, Authorization");

                    if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
                        res.setStatus(204);
                        res.flushBuffer();
                        exchange.endExchange();
                        return;
                    }

                    executeRoute(req, res, resolution, registry);
                    sendResponse(res, exchange);
                    return;
                }

                BiConsumer<HttpRequest, HttpResponse> routeHandler = (r, s) -> {
                    try {
                        executeRoute(r, s, resolution, registry);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                };

                HttpFilterChainImpl chain = new HttpFilterChainImpl(activeFilters, routeHandler);
                chain.doFilter(req, res);
                sendResponse(res, exchange);

            } catch (Exception e) {
                if (connectionRegistry != null && requestCtx != null) {
                    connectionRegistry.notifyError(requestCtx, e);
                }
                DebugUtils.error("UndertowHttpTransport: Exception caught in filter chain pipeline: " + e.getMessage(), e);
                try {
                    UndertowHttpResponseImpl res = new UndertowHttpResponseImpl(exchange);
                    errorHandler.handleException(res, e);
                    sendResponse(res, exchange);
                } catch (Exception ignored) {}
            }
        } finally {
            if (connectionRegistry != null && legacyCtx != null) {
                connectionRegistry.unregisterConnection(legacyCtx);
            }
        }
    }

    private void sendResponse(UndertowHttpResponseImpl res, HttpServerExchange exchange) {
        res.flushBuffer();
        if (res.hasBody()) {
            byte[] bytes = res.getBodyBytes();
            io.undertow.util.HeaderValues currentContentType = exchange.getResponseHeaders().get(io.undertow.util.Headers.CONTENT_TYPE);
            String current = currentContentType != null ? currentContentType.getFirst() : null;
            if (current == null || current.isEmpty() || current.startsWith("text/plain")) {
                if (FastUtf8PrintWriter.startsWithJson(bytes, 0, bytes.length)) {
                    exchange.getResponseHeaders().put(io.undertow.util.Headers.CONTENT_TYPE, "application/json; charset=utf-8");
                } else if (current == null) {
                    exchange.getResponseHeaders().put(io.undertow.util.Headers.CONTENT_TYPE, "text/plain");
                }
            }
            exchange.getResponseHeaders().put(io.undertow.util.Headers.CONTENT_LENGTH, String.valueOf(bytes.length));
            exchange.getResponseSender().send(java.nio.ByteBuffer.wrap(bytes));
        } else {
            exchange.endExchange();
        }
    }

    private void executeRoute(HttpRequest r, HttpResponse s, RouteResolution resolution, RouteRegistry registry) throws Exception {
        boolean allowLegacySinglePortAdmin = this.legacySinglePortAdmin;

        if (resolution.isProxy()) {
            Cluster targetCluster = ClusterRegistry.getInstance().getCluster(resolution.targetClusterName());
            if (targetCluster == null) {
                errorHandler.handleStatus(s, 404, "Unknown Cluster: " + resolution.targetClusterName());
                return;
            }

            if (allowLegacySinglePortAdmin) {
                RouteRegistry clusterRegistry = targetCluster.getRouteRegistry();
                String clusterRouteKey = resolution.resolveTargetRouteKey();
                if (clusterRegistry != null && clusterRouteKey != null) {
                    BiConsumer<String, PrintWriter> handler = clusterRegistry.getRoutes().get(clusterRouteKey);
                    if (handler != null) {
                        if (clusterRouteKey.equals("/V1/GET_NODES_JSON")) {
                            s.setContentType("application/json");
                        } else {
                            s.setContentType("text/plain");
                        }
                        try (PrintWriter out = s.getWriter()) {
                            String query = r.getQuery();
                            String args = query != null ? query : "";
                            handler.accept(args, out);
                        }
                        return;
                    }
                }
            }

            reverseProxyService().proxyRequest(r, s, targetCluster, resolution.targetSubpath(), targetCluster.getTimeoutMs(), resolution.matchedRouteRule());

        } else if (resolution.isLocal()) {
            if (allowLegacySinglePortAdmin || !registry.isRouteAdmin(resolution.localRouteName()) || registry.isRoutePublic(resolution.localRouteName())) {
                BiConsumer<String, PrintWriter> handler = registry.getRoutes().get(resolution.localRouteName());
                if (handler != null) {
                    s.setContentType(registry.getRouteContentType(resolution.localRouteName()));
                    try (PrintWriter out = s.getWriter()) {
                        String query = r.getQuery();
                        String args = query != null ? query : "";
                        handler.accept(args, out);
                    }
                    return;
                }
            }
            errorHandler.handleStatus(s, 404, "Management Endpoints Disabled on Data Port");
        } else {
            errorHandler.handleStatus(s, 404, "Unknown Route: " + r.getPath());
        }
    }

    private boolean isStaleContext(ConnectionContext ctx) {
        if (ctx == null || !ctx.isAlive()) {
            return true;
        }
        return connectionRegistry != null && !connectionRegistry.containsConnection(ctx.getConnectionId());
    }

    private void handleError(HttpServerExchange exchange, Exception e) {
        GatewayMetrics.requestErrored();
        DebugUtils.error("UndertowHttpTransport: Exception caught in pipeline: " + e.getMessage(), e);
        try {
            UndertowHttpResponseImpl res = new UndertowHttpResponseImpl(exchange);
            errorHandler.handleException(res, e);
            res.flushBuffer();
            exchange.endExchange();
        } catch (Exception ignored) {}
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            if (state == TransportState.STOPPED || state == TransportState.NEW) {
                state = TransportState.STOPPED;
                closeReverseProxyService();
                return;
            }
            state = TransportState.STOPPING;
            Undertow currentServer = this.server;
            this.server = null;
            if (currentServer != null) {
                currentServer.stop();
            }
            java.util.concurrent.ExecutorService executor = this.virtualExecutor;
            this.virtualExecutor = null;
            if (executor != null) {
                executor.shutdownNow();
            }
            GatewayMetrics.setReady(false);
            closeReverseProxyService();
            state = TransportState.STOPPED;
            DebugUtils.info("HTTP Transport (Undertow) stopped.");
        }
    }

    private void closeReverseProxyService() {
        ReverseProxyService current = this.reverseProxyService;
        if (current != null) {
            current.close();
            this.reverseProxyService = null;
        }
    }

    @Override
    public boolean isRunning() {
        return state == TransportState.RUNNING;
    }

}
