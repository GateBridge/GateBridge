package hexacloud.infra.server;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

import java.util.UUID;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.server.ServerTransport;
import hexacloud.core.server.TransportState;
import hexacloud.core.server.connection.ConnectionContext;
import hexacloud.core.server.connection.ConnectionContextImpl;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.filter.HttpFilter;
import hexacloud.core.server.filter.HttpFilterChainImpl;
import hexacloud.core.server.filter.HttpRequest;
import hexacloud.core.server.filter.HttpResponse;
import hexacloud.core.server.filter.Order;
import hexacloud.core.server.filter.builtin.IpRestrictionFilter;
import hexacloud.core.server.filter.builtin.RateLimitFilter;
import hexacloud.core.server.filter.builtin.TokenAuthFilter;
import hexacloud.core.server.filter.builtin.CorsFilter;
import hexacloud.core.server.route.RouteRegistry;
import hexacloud.core.server.route.RouteResolution;
import hexacloud.core.server.route.PathResolver;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.concurrent.ThreadManager;
import hexacloud.infra.server.filter.HttpRequestImpl;
import hexacloud.infra.server.filter.HttpResponseImpl;

/**
 * Concrete HTTP implementation of ServerTransport bound to a local port
 * and using virtual threads for routing and rate-limiting incoming traffic.
 * Supports Layer 7 Reverse-Proxy load balancing and passive telemetry extraction.
 */
public class HttpTransport implements ServerTransport {

    private final Object lifecycleLock = new Object();
    private volatile TransportState state = TransportState.NEW;
    private volatile HttpServer server;
    private volatile java.util.concurrent.ExecutorService serverExecutor;
    private volatile ConnectionRegistry connectionRegistry;
    private final HttpErrorHandler errorHandler = new DefaultHttpErrorHandler();
    private volatile ReverseProxyService reverseProxyService;

    private hexacloud.core.server.PerformanceProfile performanceProfile = hexacloud.core.server.PerformanceProfile.STANDARD;

    @Override
    public void setConnectionRegistry(ConnectionRegistry registry) {
        this.connectionRegistry = registry;
    }
    private final List<HttpFilter> activeFilters = new CopyOnWriteArrayList<>();
    private hexacloud.core.ports.SslContextPort sslContextPort;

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
    public void setPerformanceProfile(hexacloud.core.server.PerformanceProfile profile) {
        if (profile != null) {
            this.performanceProfile = profile;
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
                    current = new ReverseProxyService(new hexacloud.core.utils.network.JdkHttpProxyClient(), errorHandler);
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
            rebuildFilters(clusters, customFilters);
            DebugUtils.info("HTTP Transport (JDK) starting on port " + port + " with profile: " + performanceProfile);
            if (sslContextPort != null && sslContextPort.isSslEnabled()) {
                com.sun.net.httpserver.HttpsServer httpsServer = com.sun.net.httpserver.HttpsServer.create(
                    new java.net.InetSocketAddress(port), 2048
                );
                httpsServer.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(sslContextPort.getSslContext()));
                server = httpsServer;
            } else {
                server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(port), 2048);
            }
            serverExecutor = ThreadManager.newVirtualThreadPool();
            server.setExecutor(serverExecutor);
            server.createContext("/", new HttpHandler() {
                @Override
                public void handle(HttpExchange exchange) throws IOException {
                    ConnectionContext ctx = null;
                    if (connectionRegistry != null) {
                        String remoteAddr = exchange.getRemoteAddress() != null
                                ? exchange.getRemoteAddress().toString()
                                : "unknown";
                        ctx = new ConnectionContextImpl(UUID.randomUUID().toString(), "HTTP", remoteAddr);
                        connectionRegistry.registerConnection(ctx);
                    }

                    try {
                        // CORS Configuration
                        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS, PUT, DELETE");
                        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "X-Cluster-Token, Content-Type, Authorization");

                        if ("OPTIONS".equals(exchange.getRequestMethod())) {
                            exchange.sendResponseHeaders(204, -1);
                            return;
                        }

                        try {
                            String path = exchange.getRequestURI().getPath();
                            RouteResolution resolution = PathResolver.resolve(path, exchange.getRequestHeaders().getFirst("Host"), registry);
                            boolean allowLegacySinglePortAdmin = Boolean.getBoolean("gatebridge.admin.legacy.singleport");
                            boolean isLocalAllowed = resolution.isLocal() && (allowLegacySinglePortAdmin || !registry.isRouteAdmin(resolution.localRouteName()) || registry.isRoutePublic(resolution.localRouteName()));
                            boolean canUseFastPath = isLocalAllowed && isFastPathEnabled() 
                                    && registry.isRouteFastPath(resolution.localRouteName())
                                    && (activeFilters.isEmpty() || (activeFilters.size() == 1 && activeFilters.get(0) instanceof CorsFilter));

                            if (canUseFastPath) {
                                BiConsumer<String, PrintWriter> handler = registry.getRoutes().get(resolution.localRouteName());
                                if (handler != null) {
                                    java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                                    try (PrintWriter out = new PrintWriter(new java.io.BufferedWriter(new java.io.OutputStreamWriter(baos, java.nio.charset.StandardCharsets.UTF_8)))) {
                                        String query = exchange.getRequestURI().getQuery();
                                        String args = query != null ? query : "";
                                        handler.accept(args, out);
                                    }
                                    byte[] responseBytes = baos.toByteArray();
                                    String bodyStr = new String(responseBytes, java.nio.charset.StandardCharsets.UTF_8).trim();
                                    String routeNameUpper = resolution.localRouteName().toUpperCase();
                                    String contentType = "text/plain";
                                    if (routeNameUpper.equals("/") || routeNameUpper.endsWith("_JSON") || routeNameUpper.endsWith("/HEALTH") ||
                                       bodyStr.startsWith("{") || bodyStr.startsWith("[")) {
                                        contentType = "application/json; charset=utf-8";
                                    }
                                    exchange.getResponseHeaders().set("Content-Type", contentType);
                                    exchange.sendResponseHeaders(200, responseBytes.length);
                                    exchange.getResponseBody().write(responseBytes);
                                    return;
                                }
                            }
                            HttpRequestImpl req = new HttpRequestImpl(exchange);
                            HttpResponseImpl res = new HttpResponseImpl(exchange);

                            // Inline default CorsFilter optimization
                            if (activeFilters.size() == 1 && activeFilters.get(0) instanceof CorsFilter) {
                                res.setHeader("Access-Control-Allow-Origin", "*");
                                res.setHeader("Access-Control-Allow-Methods", "GET, POST, OPTIONS, PUT, DELETE");
                                res.setHeader("Access-Control-Allow-Headers", "X-Cluster-Token, Content-Type, Authorization");

                                if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
                                    res.setStatus(204);
                                    res.finish();
                                    return;
                                }

                                executeRoute(req, res, resolution, registry);
                                res.finish();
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
                            res.finish();

                        } catch (Exception e) {
                            DebugUtils.error("HttpTransport: Exception caught in filter chain pipeline: " + e.getMessage(), e);
                            try {
                                HttpResponseImpl res = new HttpResponseImpl(exchange);
                                errorHandler.handleException(res, e);
                                res.finish();
                            } catch (Exception ignored) {}
                        }
                    } finally {
                        if (connectionRegistry != null && ctx != null) {
                            connectionRegistry.unregisterConnection(ctx);
                        }
                    }
                }
            });

            server.start();
            state = TransportState.RUNNING;
            } catch (Exception e) {
                server = null;
                if (serverExecutor != null) {
                    serverExecutor.shutdownNow();
                    serverExecutor = null;
                }
                state = TransportState.STOPPED;
                DebugUtils.error("HttpTransport: Failed to start HTTP server on port " + port, e);
                throw new RuntimeException("HttpTransport start failed on port " + port, e);
            }
        }
    }

    private void executeRoute(HttpRequest r, HttpResponse s, RouteResolution resolution, RouteRegistry registry) throws Exception {
        if (resolution.isProxy()) {
            Cluster targetCluster = ClusterRegistry.getInstance().getCluster(resolution.targetClusterName());
            if (targetCluster == null) {
                errorHandler.handleStatus(s, 404, "Unknown Cluster: " + resolution.targetClusterName());
                return;
            }

            // Check if there is an internal cluster administration route
            RouteRegistry clusterRegistry = targetCluster.getRouteRegistry();
            String clusterRouteKey = resolution.resolveTargetRouteKey();
            if (clusterRegistry != null && clusterRouteKey != null && clusterRegistry.getRoutes().containsKey(clusterRouteKey)) {
                BiConsumer<String, PrintWriter> handler = clusterRegistry.getRoutes().get(clusterRouteKey);
                String keyUpper = clusterRouteKey.toUpperCase();
                if (keyUpper.equals("/") || keyUpper.endsWith("_JSON") || keyUpper.endsWith("/HEALTH")) {
                    s.setContentType("application/json; charset=utf-8");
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

            reverseProxyService().proxyRequest(r, s, targetCluster, resolution.targetSubpath(), targetCluster.getTimeoutMs(), resolution.matchedRouteRule());

        } else if (resolution.isLocal()) {
            boolean allowLegacySinglePortAdmin = Boolean.getBoolean("gatebridge.admin.legacy.singleport");
            if (allowLegacySinglePortAdmin || !registry.isRouteAdmin(resolution.localRouteName()) || registry.isRoutePublic(resolution.localRouteName())) {
                BiConsumer<String, PrintWriter> handler = registry.getRoutes().get(resolution.localRouteName());
                String keyUpper = resolution.localRouteName().toUpperCase();
                if (keyUpper.equals("/") || keyUpper.endsWith("_JSON") || keyUpper.endsWith("/HEALTH")) {
                    s.setContentType("application/json; charset=utf-8");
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
            errorHandler.handleStatus(s, 404, "Management Endpoints Disabled on Data Port");
        } else {
            errorHandler.handleStatus(s, 404, "Unknown Route: " + r.getPath());
        }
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
            HttpServer currentServer = this.server;
            this.server = null;
            if (currentServer != null) {
                currentServer.stop(0);
            }
            java.util.concurrent.ExecutorService executor = this.serverExecutor;
            this.serverExecutor = null;
            if (executor != null) {
                executor.shutdownNow();
            }
            closeReverseProxyService();
            state = TransportState.STOPPED;
            DebugUtils.info("HTTP Transport stopped.");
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

    private boolean isFastPathEnabled() {
        String fastPathProp = System.getProperty("gatebridge.fastpath.enabled");
        if (fastPathProp != null && !fastPathProp.trim().isEmpty()) {
            return Boolean.parseBoolean(fastPathProp.trim());
        }
        return performanceProfile != null && performanceProfile.isFastPathEnabled();
    }
}
