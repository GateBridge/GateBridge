package hexacloud.cli;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.config.ClusterStatePersistence;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.PingProtocol;
import hexacloud.core.model.ServerNode;
import hexacloud.core.ports.ClusterPersistencePort;
import hexacloud.core.ports.GatewayBuilderPort;
import hexacloud.core.ports.RunningGatewayPort;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.infra.gateway.GatewayFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Headless production entry point for the standalone GateBridge edge gateway.
 *
 * <p>Configured exclusively through environment variables so the same
 * {@code gatebridge-core-<version>-edge.jar} works under Docker, systemd and
 * Kubernetes. No TUI, no demo nodes and no hardcoded credentials.</p>
 *
 * <pre>
 *   GB_BASE_PORT     base transport port, HTTP listens on base+1   (default 4000 -> 4001)
 *   GB_UPSTREAMS     comma separated host:port or http(s)://host:port (required)
 *   GB_ROUTE         ingress path pattern for the proxy route      (default /proxy/**)
 *   GB_TARGET_PATH   path requested on the upstream                (default /)
 *   GB_PROFILE       STANDARD, BALANCED_1GB, RESILIENT, MAX_PERFORMANCE (default STANDARD)
 *   GB_TIMEOUT_MS    upstream/request timeout in ms                (default 5000)
 *   GB_ADMIN_ENABLED true/false (default: true only when GB_ADMIN_TOKEN is set)
 *   GB_ADMIN_HOST    management listener bind host                 (default 127.0.0.1)
 *   GB_ADMIN_PORT    management listener port                      (default 9090)
 *   GB_ADMIN_TOKEN   required management token (Bearer / X-Admin-Token)
 *
 *   java -jar gatebridge-core-<version>-edge.jar --health   # probe /health
 *   java -jar gatebridge-core-<version>-edge.jar --ready    # probe /ready
 * </pre>
 */
public final class EdgeMain {

    private static final String DEFAULT_ROUTE = "/proxy/**";

    private static final String DEFAULT_TARGET_PATH = "/";

    private EdgeMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0) {
            String command = args[0];
            if ("--health".equals(command)) {
                System.exit(probe("/health") ? 0 : 1);
            }
            if ("--ready".equals(command)) {
                System.exit(probe("/ready") ? 0 : 1);
            }
            if ("--help".equals(command) || "-h".equals(command)) {
                System.out.println("Usage: java -jar gatebridge-core-<version>-edge.jar [--health|--ready]");
                System.out.println("Configuration is read from GB_* environment variables (see docs/deployment.md).");
                return;
            }
            System.err.println("Unknown argument: " + command);
            System.exit(2);
        }
        runGateway();
        Thread.currentThread().join();
    }

    private static void runGateway() {
        DebugUtils.setDebugEnabled(false);
        ClusterStatePersistence.setPersistenceAdapter(new ClusterPersistencePort() {
            @Override public void saveState() {}

            @Override public void loadState() {}

            @Override public boolean isStateLoaded() { return false; }
        });

        int basePort = envInt("GB_BASE_PORT", 4000);
        String route = env("GB_ROUTE", DEFAULT_ROUTE);
        String targetPath = env("GB_TARGET_PATH", DEFAULT_TARGET_PATH);
        int timeoutMs = envInt("GB_TIMEOUT_MS", 5000);
        PerformanceProfile profile = parseProfile(env("GB_PROFILE", PerformanceProfile.STANDARD.name()));
        String clusterName = env("GB_CLUSTER", "gatebridge");

        List<ServerNode> nodes = parseUpstreams(env("GB_UPSTREAMS", ""));
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("GB_UPSTREAMS is required (comma separated host:port entries)");
        }

        String adminToken = firstNonBlank(env("GB_ADMIN_TOKEN", null), System.getProperty("gatebridge.admin.token"));
        String adminEnabledRaw = env("GB_ADMIN_ENABLED", null);
        boolean adminEnabled = adminEnabledRaw != null
                ? Boolean.parseBoolean(adminEnabledRaw)
                : (adminToken != null && !adminToken.isBlank());
        if (adminEnabled && (adminToken == null || adminToken.isBlank())) {
            throw new IllegalArgumentException("GB_ADMIN_TOKEN (or -Dgatebridge.admin.token) is required when GB_ADMIN_ENABLED=true");
        }
        String adminHost = env("GB_ADMIN_HOST", "127.0.0.1");
        int adminPort = envInt("GB_ADMIN_PORT", 9090);

        GatewayBuilderPort builder = GatewayFactory.createGateway("gatebridge", clusterName)
                .port(basePort)
                .enableHttp(true)
                .performanceProfile(profile)
                .requireToken(false, null)
                .rateLimit(0, 0)
                .timeout(timeoutMs)
                .adminEnabled(adminEnabled)
                .adminToken(adminToken)
                .adminHost(adminHost)
                .adminPort(adminPort);

        builder.getCluster().setRoutingMode(Cluster.RoutingMode.HYBRID);
        for (ServerNode node : nodes) {
            builder.registerServer(node);
        }
        builder.routeHost("*", route, clusterName, targetPath);

        RunningGatewayPort gateway = builder.listen();
        Runtime.getRuntime().addShutdownHook(new Thread(gateway::stop, "gatebridge-shutdown"));

        System.out.println("[EdgeMain] gateway ready: http://0.0.0.0:" + (basePort + 1) + route
                + " -> " + Arrays.toString(nodes.stream().map(ServerNode::getFullHost).toArray())
                + targetPath
                + " | profile=" + profile
                + " | timeoutMs=" + timeoutMs
                + " | admin=" + (adminEnabled ? adminHost + ":" + adminPort + " (token required)" : "disabled")
                + " | maxHeap=" + Runtime.getRuntime().maxMemory() / (1024 * 1024) + "MB");
    }

    private static List<ServerNode> parseUpstreams(String raw) {
        List<ServerNode> nodes = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return nodes;
        }
        int index = 1;
        for (String entry : raw.split(",")) {
            String value = entry.trim();
            if (value.isEmpty()) {
                continue;
            }
            String withScheme = value.contains("://") ? value : "http://" + value;
            URI uri;
            try {
                uri = URI.create(withScheme);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid GB_UPSTREAMS entry: '" + value + "'", e);
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                throw new IllegalArgumentException("Invalid GB_UPSTREAMS entry (missing host): '" + value + "'");
            }
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "http";
            int port = uri.getPort();
            if (port <= 0) {
                port = "https".equals(scheme) ? 443 : 80;
            }
            nodes.add(new ServerNode("upstream-" + index++, scheme + "://" + host, port,
                    NodeStatus.ONLINE, false, PingProtocol.NONE, "/", null, null));
        }
        return nodes;
    }

    private static boolean probe(String path) {
        int basePort = envInt("GB_BASE_PORT", 4000);
        int httpPort = envInt("GB_HEALTH_PORT", basePort + 1);
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + httpPort + path))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception e) {
            System.err.println("Probe " + path + " on port " + httpPort + " failed: " + e.getMessage());
            return false;
        }
    }

    private static PerformanceProfile parseProfile(String value) {
        try {
            return PerformanceProfile.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid GB_PROFILE '" + value + "'. Expected one of "
                    + Arrays.toString(PerformanceProfile.values()), e);
        }
    }

    private static String env(String key, String defaultValue) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    private static int envInt(String key, int defaultValue) {
        String value = env(key, null);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer for " + key + ": '" + value + "'", e);
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.trim();
        }
        return b != null && !b.isBlank() ? b.trim() : null;
    }
}
