package hexacloud.infra.server;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.BiConsumer;

import io.undertow.Undertow;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.StatusCodes;

import hexacloud.core.server.GatewayMetrics;
import hexacloud.core.server.route.RouteRegistry;

/**
 * Dedicated management listener ({@code /v1/*} routes and {@code /metrics}).
 *
 * <p>Every request must present the configured administration token, either as
 * {@code Authorization: Bearer <token>} or {@code X-Admin-Token: <token>}.
 * Without a token the listener is never started by {@code ServerManager}, and
 * if this transport is constructed directly with an empty token every request
 * is rejected with 401.</p>
 */
public class UndertowManagementTransport {

    private final String host;

    private final int port;

    private final RouteRegistry routeRegistry;

    private final String adminToken;

    private Undertow server;

    private volatile boolean listening = false;

    public UndertowManagementTransport(String host, int port, RouteRegistry routeRegistry) {
        this(host, port, routeRegistry, resolveConfiguredToken());
    }

    public UndertowManagementTransport(String host, int port, RouteRegistry routeRegistry, String adminToken) {
        this.host = host != null ? host : "127.0.0.1";
        this.port = port;
        this.routeRegistry = routeRegistry;
        this.adminToken = adminToken;
    }

    private static String resolveConfiguredToken() {
        String token = System.getProperty("gatebridge.admin.token");
        if (token == null || token.isBlank()) {
            token = System.getenv("GB_ADMIN_TOKEN");
        }
        return token;
    }

    public synchronized void start() {
        if (listening) return;

        this.server = Undertow.builder()
                .addHttpListener(port, host)
                .setHandler(new ManagementHttpHandler(routeRegistry, adminToken))
                .build();

        this.server.start();
        this.listening = true;
    }

    public synchronized void stop() {
        if (!listening || server == null) return;
        server.stop();
        listening = false;
    }

    public String getHost() { return host; }

    public int getPort() { return port; }

    public boolean isListening() { return listening; }

    private static boolean tokenMatches(String expected, String supplied) {
        if (expected == null || expected.isEmpty() || supplied == null || supplied.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static class ManagementHttpHandler implements HttpHandler {
        private final RouteRegistry routeRegistry;

        private final String adminToken;

        public ManagementHttpHandler(RouteRegistry routeRegistry, String adminToken) {
            this.routeRegistry = routeRegistry;
            this.adminToken = adminToken;
        }

        private String suppliedToken(HttpServerExchange exchange) {
            String auth = exchange.getRequestHeaders().getFirst(Headers.AUTHORIZATION);
            if (auth != null && auth.length() > 7 && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return auth.substring(7).trim();
            }
            String header = exchange.getRequestHeaders().getFirst("X-Admin-Token");
            return header != null ? header.trim() : null;
        }

        private void unauthorized(HttpServerExchange exchange) {
            String message = (adminToken == null || adminToken.isEmpty())
                    ? "401 Unauthorized - Management token is not configured"
                    : "401 Unauthorized - Missing or invalid management token";
            exchange.setStatusCode(StatusCodes.UNAUTHORIZED);
            exchange.getResponseHeaders().put(Headers.WWW_AUTHENTICATE, "Bearer realm=\"gatebridge-admin\"");
            exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json; charset=utf-8");
            exchange.getResponseSender().send("{\"error\":\"" + message + "\"}");
        }

        @Override
        public void handleRequest(HttpServerExchange exchange) throws Exception {
            if (exchange.isInIoThread()) {
                exchange.dispatch(this);
                return;
            }

            if (!tokenMatches(adminToken, suppliedToken(exchange))) {
                unauthorized(exchange);
                return;
            }

            String path = exchange.getRequestPath();
            if ("/metrics".equals(path)) {
                exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain; version=0.0.4; charset=utf-8");
                exchange.setStatusCode(StatusCodes.OK);
                exchange.getResponseSender().send(GatewayMetrics.renderPrometheus());
                return;
            }

            BiConsumer<String, PrintWriter> handler = routeRegistry != null ? routeRegistry.getRoutes().get(path) : null;

            if (handler == null) {
                exchange.setStatusCode(StatusCodes.NOT_FOUND);
                exchange.getResponseSender().send("Management Route Not Found: " + path);
                return;
            }

            if ("/v1/get_nodes_json".equalsIgnoreCase(path)) {
                exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "application/json");
            } else {
                exchange.getResponseHeaders().put(Headers.CONTENT_TYPE, "text/plain");
            }

            java.io.StringWriter sw = new java.io.StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            String query = exchange.getQueryString();
            handler.accept(query != null ? query : "", pw);
            pw.flush();

            exchange.setStatusCode(StatusCodes.OK);
            exchange.getResponseSender().send(sw.toString());
        }
    }
}
