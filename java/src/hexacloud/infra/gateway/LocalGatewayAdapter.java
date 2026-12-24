package hexacloud.infra.gateway;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterManager;
import hexacloud.core.cluster.event.ClusterEventBusManager;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;
import hexacloud.core.ports.GatewayBuilderPort;
import hexacloud.core.ports.RunningGatewayPort;
import hexacloud.core.ports.NodeBuilderPort;
import hexacloud.core.server.ServerManager;
import hexacloud.infra.network.ThreadPingScheduler;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.config.ClusterConfig;
import hexacloud.core.config.ClusterStatePersistence;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.server.route.RouteRule;

public class LocalGatewayAdapter implements GatewayBuilderPort, RunningGatewayPort {

    private final Map<String, ClusterManager> clusterManagers = new ConcurrentHashMap<>();

    private final ClusterEventBusManager clusterEventManager;

    private final ThreadPingScheduler schedulerPing;

    private String activeClusterName;

    private ServerManager serverManager;

    private int port = ClusterConfig.DEFAULT_SERVER_PORT;

    private int adminPort = Integer.getInteger("gatebridge.admin.port", 9090);

    private String adminHost = System.getProperty("gatebridge.admin.host", "127.0.0.1");

    private boolean adminEnabled = Boolean.parseBoolean(System.getProperty("gatebridge.admin.enabled", "true"));

    private boolean running = false;

    private String gatewayName;

    private boolean tcpProxyEnabled = false;

    private hexacloud.core.server.PerformanceProfile performanceProfile = hexacloud.core.server.PerformanceProfile.STANDARD;

    private String adminToken = System.getProperty("gatebridge.admin.token", System.getenv("GB_ADMIN_TOKEN"));

    private hexacloud.core.ports.SslContextPort sslContextPort;

    private int tcpSoTimeout = 30000;

    private boolean tcpKeepAlive = true;

    private final List<String> scanPackages = new ArrayList<>();

    public static LocalGatewayAdapter builder() {
        LocalGatewayAdapter adapter = new LocalGatewayAdapter("default-gateway");
        adapter.enableHttp(true);
        return adapter;
    }

    @Override
    public LocalGatewayAdapter build() {
        return this;
    }

    public LocalGatewayAdapter start() {
        if (!running) {
            listen(this.port - ClusterConfig.HTTP_PORT_OFFSET);
        }
        return this;
    }

    public LocalGatewayAdapter(String gatewayName) {
        DebugUtils.info("Creating LocalGatewayAdapter for gateway: " + gatewayName);
        this.clusterEventManager = new ClusterEventBusManager();
        
        // Load configurations state from file on startup
        ClusterStatePersistence.loadState();
        this.gatewayName = gatewayName;
        this.schedulerPing = new ThreadPingScheduler(gatewayName, this.clusterEventManager);
    }

    public LocalGatewayAdapter(String gatewayName, int port) {
        this(gatewayName);
        this.port = port;
    }

    public LocalGatewayAdapter(String gatewayName, String initialClusterName) {
        this(gatewayName);
        createCluster(initialClusterName);
    }

    @Override
    public NodeBuilderPort registerNode(String host, int port) {
        return new NodeBuilder(this, requireActiveCluster(), host, port);
    }

    @Override
    public NodeBuilderPort registerNode(String name, String host, int port) {
        return new NodeBuilder(this, requireActiveCluster(), name, host, port);
    }

    @Override
    public LocalGatewayAdapter port(int port) {
        this.port = port;
        return this;
    }

    @Override
    public LocalGatewayAdapter adminPort(int port) {
        this.adminPort = port;
        if (this.serverManager != null) {
            this.serverManager.setAdminPort(port);
        }
        return this;
    }

    @Override
    public LocalGatewayAdapter adminHost(String host) {
        this.adminHost = host;
        if (this.serverManager != null) {
            this.serverManager.setAdminHost(host);
        }
        return this;
    }

    @Override
    public LocalGatewayAdapter adminEnabled(boolean enabled) {
        this.adminEnabled = enabled;
        if (this.serverManager != null) {
            this.serverManager.setAdminEnabled(enabled);
        }
        return this;
    }

    @Override
    public LocalGatewayAdapter adminToken(String token) {
        this.adminToken = token;
        if (this.serverManager != null) {
            this.serverManager.setAdminToken(token);
        }
        return this;
    }

    public int getAdminPort() {
        return this.adminPort;
    }

    public String getAdminHost() {
        return this.adminHost;
    }

    @Override
    public LocalGatewayAdapter sslContext(hexacloud.core.ports.SslContextPort sslContextPort) {
        this.sslContextPort = sslContextPort;
        return this;
    }

    @Override
    public LocalGatewayAdapter scanPackages(String... packages) {
        if (packages != null) {
            for (String pkg : packages) {
                if (pkg != null && !pkg.trim().isEmpty()) {
                    this.scanPackages.add(pkg.trim());
                }
            }
        }
        return this;
    }

    @Override
    public LocalGatewayAdapter pingInterval(int intervalInSeconds) {
        schedulerPing.setInterval(intervalInSeconds);
        return this;
    }

    @Override
    public LocalGatewayAdapter pingFailureThreshold(int count) {
        if (count <= 0) {
            throw new IllegalArgumentException("pingFailureThreshold must be > 0");
        }
        this.schedulerPing.setFailureThreshold(count);
        return this;
    }

    @Override
    public LocalGatewayAdapter pingRecoveryThreshold(int count) {
        if (count <= 0) {
            throw new IllegalArgumentException("pingRecoveryThreshold must be > 0");
        }
        this.schedulerPing.setRecoveryThreshold(count);
        return this;
    }

    public ThreadPingScheduler getSchedulerPing() {
        return this.schedulerPing;
    }

    @Override
    public LocalGatewayAdapter startPingScheduler() {
        schedulerPing.startPingScheduler(() -> this.getClusters().stream()
                .flatMap(cluster -> cluster.getCluster().stream())
                .collect(java.util.stream.Collectors.toList()));
        return this;
    }
    
    @Override
    public LocalGatewayAdapter startPingScheduler(int intervalInSeconds) {
        schedulerPing.setInterval(intervalInSeconds);
        schedulerPing.startPingScheduler(() -> this.getClusters().stream()
                .flatMap(cluster -> cluster.getCluster().stream())
                .collect(java.util.stream.Collectors.toList()));
        return this;
    }
    
	@Override
	public LocalGatewayAdapter registerAllServers() {
        requireActiveClusterManager().registerAllServers();
        return this;
	}

    @Override
    public LocalGatewayAdapter registerServer(int port) {
        requireActiveClusterManager().registerServer(port);
        return this;
    }

    @Override
    public LocalGatewayAdapter registerServer(int port, NodeStatus status) {
        requireActiveClusterManager().registerServer(port, status);
        return this;
    }

    @Override
    public LocalGatewayAdapter registerServer(ServerNode node) {
        requireActiveClusterManager().registerServer(node);
        return this;
    }

	@Override
	public LocalGatewayAdapter deregisterAllServers() {
        requireActiveClusterManager().deregisterAllServers();
        return this;
	}

	@Override
	public LocalGatewayAdapter deregisterServer(String fullHost) {
        requireActiveClusterManager().deregisterServer(fullHost);
        return this;
	}

	@Override
	public LocalGatewayAdapter deregisterLastServer() {
        requireActiveClusterManager().deregisterLastServer();
        return this;
	}

	@Override
	public LocalGatewayAdapter listClusterNodes() {
        requireActiveClusterManager().listClusterNodes();
        return this;
	}

	@Override
	public LocalGatewayAdapter setPingInterval(int pingInterval) {
        schedulerPing.setInterval(pingInterval);
        return this;
	}

    @Override
    public LocalGatewayAdapter stopPingScheduler() {
        schedulerPing.stopPingScheduler();
        return this;
    }

    private void ensureServerManagerInitialized() {
        if(this.serverManager == null) {
            this.serverManager = new ServerManager(getClusters(), this.clusterEventManager);
            this.serverManager.setPerformanceProfile(this.performanceProfile);
            this.serverManager.enableTcpProxy(this.tcpProxyEnabled);
            this.serverManager.tcpSoTimeout(this.tcpSoTimeout);
            this.serverManager.tcpKeepAlive(this.tcpKeepAlive);
            this.serverManager.setAdminPort(this.adminPort);
            this.serverManager.setAdminHost(this.adminHost);
            this.serverManager.setAdminEnabled(this.adminEnabled);
            this.serverManager.setAdminToken(this.adminToken);
        }
    }

    private void autoRegisterEventListeners() {
        List<String> packages = new ArrayList<>(this.scanPackages);
        if (packages.isEmpty()) {
            String basePkg = hexacloud.core.utils.common.PathUtils.getAppBasePackage();
            if (!basePkg.isEmpty()) {
                packages.add(basePkg);
            }
            packages.add("hexacloud");
        }

        for (String pkg : packages) {
            try {
                List<Class<? extends hexacloud.core.event.EventController>> listeners =
                        hexacloud.core.utils.reflection.ClassScanner.scanPackage(pkg, hexacloud.core.event.EventController.class);
                for (Class<? extends hexacloud.core.event.EventController> clazz : listeners) {
                    try {
                        hexacloud.core.event.EventController listener = clazz.getDeclaredConstructor().newInstance();
                        this.clusterEventManager.registerListener(listener);
                        DebugUtils.info("EventScanner: Auto-discovered and registered listener: " + clazz.getName());
                    } catch (Exception e) {
                        DebugUtils.error("EventScanner: Failed to auto-instantiate listener " + clazz.getName(), e);
                    }
                }
            } catch (Exception e) {
                DebugUtils.error("EventScanner: Failed to scan package " + pkg + " for EventControllers", e);
            }
        }
    }

    @Override
    public LocalGatewayAdapter enableTelnet(boolean enabled) {
        ensureServerManagerInitialized();
        this.serverManager.enableTelnet(enabled);
        return this;
    }

    @Override
    public LocalGatewayAdapter enableHttp(boolean enabled) {
        ensureServerManagerInitialized();
        this.serverManager.enableHttp(enabled);
        return this;
    }

    @Override
    public LocalGatewayAdapter enableWs(boolean enabled) {
        ensureServerManagerInitialized();
        this.serverManager.enableWs(enabled);
        return this;
    }

    @Override
    public LocalGatewayAdapter listen(int port) {
        this.port = port;
        ensureServerManagerInitialized();
        autoRegisterEventListeners();
        this.serverManager.autoRegisterControllers(this.scanPackages);
        this.serverManager.setSslContext(this.sslContextPort);
        for (Cluster cluster : getClusters()) {
            cluster.endBootstrapPhase(); // Transition clusters to runtime
        }
        DebugUtils.info("LocalGatewayAdapter: Starting server listeners on port " + port);
        this.serverManager.listen(port);
        this.running = true;

        System.out.println("=================================================");
        System.out.println("GATEBRIDGE NODE STARTED: " + getGatewayName());
        boolean adminActive = this.serverManager.isAdminEnabled()
                && this.serverManager.getAdminToken() != null
                && !this.serverManager.getAdminToken().isBlank();
        System.out.println("Admin Endpoint: " + (adminActive
                ? this.serverManager.getAdminHost() + ":" + this.serverManager.getAdminPort() + " (token required)"
                : "disabled"));
        System.out.println("Transports: HTTP=" + isHttpEnabled() + ", WS=" + isWsEnabled() + ", Telnet=" + isTelnetEnabled() + ", TCP Proxy=" + this.serverManager.isTcpProxyEnabled());
        System.out.println("Active Clusters:");
        for (Cluster cluster : getClusters()) {
            System.out.println("   - Cluster: " + cluster.getClusterName() + " | RoutingMode: " + cluster.getRoutingMode() + " | Nodes: " + cluster.getCluster().size());
        }
        System.out.println("=================================================");

        return this;
    }

    @Override
    public LocalGatewayAdapter listen() {
        listen(this.port);
        return this;
    }

    @Override
    public LocalGatewayAdapter stop() {
        if (serverManager != null) {
            serverManager.stop();
        }
        schedulerPing.stopPingScheduler();
        this.running = false;
        return this;
    }

    @Override
    public String getClusterName() {
        Cluster cluster = getCluster();
        return cluster != null ? cluster.getClusterName() : null;
    }

    @Override
    public int getPort() {
        return this.port;
    }

    @Override
    public ClusterEventBusManager eventManager() {
        return this.clusterEventManager;
    }

    @Override
    public LocalGatewayAdapter registerController(hexacloud.core.server.route.RouteController controller) {
        ensureServerManagerInitialized();
        this.serverManager.registerRouteController(controller);
        return this;
    }

    @Override
    public LocalGatewayAdapter createCluster(String clusterName) {
        if (clusterName == null || clusterName.trim().isEmpty()) {
            throw new IllegalArgumentException("clusterName must not be empty");
        }
        String name = clusterName.trim();
        Cluster cluster = ClusterRegistry.getInstance().getCluster(name);
        if (cluster == null) {
            cluster = new Cluster(name, this.clusterEventManager);
        }
        final Cluster selectedCluster = cluster;
        this.clusterManagers.computeIfAbsent(name, ignored -> new ClusterManager(selectedCluster, this.clusterEventManager));
        this.activeClusterName = name;
        if (this.serverManager == null) {
            ensureServerManagerInitialized();
        }
        return this;
    }

    @Override
    public LocalGatewayAdapter useCluster(String clusterName) {
        Cluster cluster = clusterName != null ? ClusterRegistry.getInstance().getCluster(clusterName) : null;
        if (cluster == null) {
            throw new IllegalArgumentException("Unknown cluster: " + clusterName);
        }
        this.clusterManagers.computeIfAbsent(cluster.getClusterName(), ignored -> new ClusterManager(cluster, this.clusterEventManager));
        this.activeClusterName = cluster.getClusterName();
        return this;
    }

    @Override
    public Cluster getCluster(String clusterName) {
        if (clusterName == null) {
            return null;
        }
        ClusterManager manager = this.clusterManagers.get(clusterName);
        return manager != null ? manager.getCluster() : null;
    }

    @Override
    public List<Cluster> getClusters() {
        List<Cluster> clusters = new ArrayList<>();
        for (ClusterManager manager : this.clusterManagers.values()) {
            clusters.add(manager.getCluster());
        }
        return Collections.unmodifiableList(clusters);
    }

    @Override
    public LocalGatewayAdapter routeHost(String host, String pathPattern, String clusterName) {
        return routeHost(host, pathPattern, clusterName, null);
    }

    @Override
    public LocalGatewayAdapter routeHost(String host, String pathPattern, String clusterName, String targetPath) {
        ensureServerManagerInitialized();
        this.serverManager.addRouteRule(new RouteRule(host, pathPattern, clusterName, targetPath));
        Cluster targetCluster = ClusterRegistry.getInstance().getCluster(clusterName);
        if (targetCluster != null && targetCluster.getRoutingMode() == Cluster.RoutingMode.TELEMETRY_ONLY) {
            targetCluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
        }
        return this;
    }

    @Override
    public LocalGatewayAdapter registerFilter(hexacloud.core.server.filter.HttpFilter filter) {
        ensureServerManagerInitialized();
        this.serverManager.registerFilter(filter);
        return this;
    }

    @Override
    public LocalGatewayAdapter authService(String authServiceUrl) {
        return authService(authServiceUrl, 3000);
    }

    @Override
    public LocalGatewayAdapter authService(String authServiceUrl, int timeoutMs) {
        if (authServiceUrl == null || authServiceUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("authServiceUrl must not be null or empty");
        }
        return registerFilter(new hexacloud.core.server.filter.builtin.ExternalAuthFilter(authServiceUrl, timeoutMs));
    }

    @Override
    public LocalGatewayAdapter rateLimit(int requests, int durationSeconds) {
        requireActiveCluster().setRateLimit(requests, durationSeconds);
        return this;
    }

    @Override
    public LocalGatewayAdapter requireToken(boolean requireToken, String secret) {
        Cluster cluster = requireActiveCluster();
        cluster.setRequireToken(requireToken);
        cluster.setSecret(secret);
        return this;
    }

    @Override
    public LocalGatewayAdapter allowedIps(String allowedIps) {
        requireActiveCluster().setAllowedIps(allowedIps);
        return this;
    }

    @Override
    public LocalGatewayAdapter timeout(int timeoutMs) {
        requireActiveCluster().setTimeoutMs(timeoutMs);
        return this;
    }

    @Override
    public LocalGatewayAdapter performanceProfile(hexacloud.core.server.PerformanceProfile profile) {
        if (profile != null) {
            this.performanceProfile = profile;
            // Apply early: the JDK reads the connection pool size property once,
            // when the first HttpClient is created (possibly before listen()).
            hexacloud.core.utils.network.HttpClientPoolConfig.applyProfile(profile);
            if (this.serverManager != null) {
                this.serverManager.setPerformanceProfile(profile);
            }
        }
        return this;
    }

    public PerformanceProfile getPerformanceProfile() {
        return this.performanceProfile;
    }

    @Override
    public boolean isTelnetEnabled() {
        return serverManager != null && serverManager.isTelnetEnabled();
    }

    @Override
    public boolean isHttpEnabled() {
        return serverManager != null && serverManager.isHttpEnabled();
    }

    @Override
    public boolean isWsEnabled() {
        return serverManager != null && serverManager.isWsEnabled();
    }

    @Override
    public boolean isTcpProxyEnabled() {
        return serverManager != null && serverManager.isTcpProxyEnabled();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public LocalGatewayAdapter gatewayName(String name) {
        this.gatewayName = name;
        return this;
    }

    @Override
    public String getGatewayName() {
        return this.gatewayName != null ? this.gatewayName : "gw-" + port;
    }

    @Override
    public Cluster getCluster() {
        if (this.activeClusterName == null) {
            return null;
        }
        return ClusterRegistry.getInstance().getCluster(this.activeClusterName);
    }

    @Override
    public LocalGatewayAdapter enableTcpProxy(boolean enabled) {
        this.tcpProxyEnabled = enabled;
        ensureServerManagerInitialized();
        this.serverManager.enableTcpProxy(enabled);
        return this;
    }

    @Override
    public LocalGatewayAdapter tcpSoTimeout(int timeoutMs) {
        this.tcpSoTimeout = timeoutMs;
        ensureServerManagerInitialized();
        this.serverManager.tcpSoTimeout(timeoutMs);
        return this;
    }

    @Override
    public LocalGatewayAdapter tcpKeepAlive(boolean enabled) {
        this.tcpKeepAlive = enabled;
        ensureServerManagerInitialized();
        this.serverManager.tcpKeepAlive(enabled);
        return this;
    }

    private Cluster requireActiveCluster() {
        Cluster cluster = getCluster();
        if (cluster == null) {
            throw new IllegalStateException("No active cluster. Call createCluster(name) or useCluster(name) before configuring cluster nodes or policies.");
        }
        return cluster;
    }

    private ClusterManager requireActiveClusterManager() {
        Cluster cluster = requireActiveCluster();
        return this.clusterManagers.computeIfAbsent(cluster.getClusterName(), ignored -> new ClusterManager(cluster, this.clusterEventManager));
    }
}
