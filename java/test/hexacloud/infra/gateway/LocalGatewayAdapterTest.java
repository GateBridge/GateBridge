package hexacloud.infra.gateway;

import static org.junit.jupiter.api.Assertions.*;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.server.ServerManager;
import hexacloud.core.server.route.RouteRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;

public class LocalGatewayAdapterTest {

    private LocalGatewayAdapter gateway;
    private String previousStateDir;

    @TempDir
    Path stateDir;

    @BeforeEach
    public void setUp() {
        previousStateDir = System.getProperty("hexacloud.state.dir");
        System.setProperty("hexacloud.state.dir", stateDir.toString());
        ClusterRegistry.getInstance().clear();
        gateway = (LocalGatewayAdapter) GatewayFactory.createGateway("test-gateway");
    }

    @AfterEach
    public void tearDown() {
        ClusterRegistry.getInstance().clear();
        if (previousStateDir == null) {
            System.clearProperty("hexacloud.state.dir");
        } else {
            System.setProperty("hexacloud.state.dir", previousStateDir);
        }
    }

    @Test
    public void testGatewayBuilderSetup() {
        gateway.port(5000)
               .gatewayName("custom-gateway")
               .pingInterval(10)
               .enableHttp(true)
               .enableTelnet(true)
               .enableWs(true);

        assertEquals("custom-gateway", gateway.getGatewayName());
        assertEquals(5000, gateway.getPort());
        assertFalse(gateway.isRunning()); // Should be stopped by default
    }

    @Test
    public void testGatewayDefaultNameFallback() {
        gateway.port(6000);
        assertEquals("test-gateway", gateway.getGatewayName());
        assertNull(gateway.getCluster());
        assertTrue(gateway.getClusters().isEmpty());
    }

    @Test
    public void testCreateMultipleClustersAndSelectActiveCluster() {
        gateway.createCluster("auth-cluster")
               .createCluster("api-cluster")
               .useCluster("auth-cluster");

        assertEquals("auth-cluster", gateway.getCluster().getClusterName());
        assertEquals(2, gateway.getClusters().size());
        assertNotNull(gateway.getCluster("api-cluster"));
    }

    @Test
    public void testRouteHostRegistersRuleInTransportRegistry() throws Exception {
        gateway.createCluster("test-cluster");
        gateway.routeHost("localhost", "/auth/**", "test-cluster");

        ServerManager serverManager = readField(gateway, "serverManager", ServerManager.class);
        RouteRegistry routeRegistry = readField(serverManager, "routeRegistry", RouteRegistry.class);

        assertEquals(1, routeRegistry.getRouteRulesList().size());
        assertTrue(routeRegistry.getRouteRulesList().get(0).matches("localhost:3001", "/auth/a"));
        assertEquals("test-cluster", routeRegistry.getRouteRulesList().get(0).getClusterName());
        assertNull(routeRegistry.getRouteRulesList().get(0).getTargetPath());
        assertEquals(Cluster.RoutingMode.HYBRID, gateway.getCluster().getRoutingMode());
    }

    @Test
    public void testRouteHostOverloadRegistersTargetPath() throws Exception {
        gateway.createCluster("test-cluster");
        gateway.routeHost("localhost", "/auth/**", "test-cluster", "/api");

        ServerManager serverManager = readField(gateway, "serverManager", ServerManager.class);
        RouteRegistry routeRegistry = readField(serverManager, "routeRegistry", RouteRegistry.class);

        assertEquals(1, routeRegistry.getRouteRulesList().size());
        assertEquals("/api", routeRegistry.getRouteRulesList().get(0).getTargetPath());
        assertEquals("/api/a", routeRegistry.getRouteRulesList().get(0).rewritePath("/auth/a"));
    }

    @Test
    public void testAdminConfigurationDelegatesToServerManager() throws Exception {
        gateway.enableHttp(true);
        gateway.adminPort(9191).adminHost("0.0.0.0").adminEnabled(true).adminToken("admin-secret");

        assertEquals(9191, gateway.getAdminPort());
        assertEquals("0.0.0.0", gateway.getAdminHost());
        ServerManager serverManager = readField(gateway, "serverManager", ServerManager.class);
        assertNotNull(serverManager);
        assertTrue(serverManager.isAdminEnabled());
        assertEquals("0.0.0.0", serverManager.getAdminHost());
        assertEquals(9191, serverManager.getAdminPort());
        assertEquals("admin-secret", serverManager.getAdminToken());
    }

    @Test
    public void testAdminConfigurationBeforeServerManagerIsInitialized() throws Exception {
        LocalGatewayAdapter fresh = new LocalGatewayAdapter("fresh-gateway");
        fresh.adminPort(9292).adminHost("127.0.0.2").adminEnabled(false).adminToken("token");
        assertFalse(fresh.isHttpEnabled());
        assertFalse(fresh.isTelnetEnabled());
        assertFalse(fresh.isWsEnabled());
        assertFalse(fresh.isTcpProxyEnabled());
        fresh.enableHttp(true);
        assertTrue(fresh.isHttpEnabled());
        ServerManager serverManager = readField(fresh, "serverManager", ServerManager.class);
        assertEquals(9292, serverManager.getAdminPort());
        assertEquals("127.0.0.2", serverManager.getAdminHost());
        assertFalse(serverManager.isAdminEnabled());
        assertEquals("token", serverManager.getAdminToken());
    }

    @Test
    public void testPingThresholdValidationAndSchedulerLifecycle() {
        assertThrows(IllegalArgumentException.class, () -> gateway.pingFailureThreshold(0));
        assertThrows(IllegalArgumentException.class, () -> gateway.pingFailureThreshold(-1));
        assertThrows(IllegalArgumentException.class, () -> gateway.pingRecoveryThreshold(0));
        assertThrows(IllegalArgumentException.class, () -> gateway.pingRecoveryThreshold(-2));

        assertSame(gateway, gateway.pingFailureThreshold(3));
        assertSame(gateway, gateway.pingRecoveryThreshold(2));
        assertEquals(3, gateway.getSchedulerPing().getFailureThreshold());
        assertEquals(2, gateway.getSchedulerPing().getRecoveryThreshold());
        assertSame(gateway, gateway.pingInterval(12));
        assertSame(gateway, gateway.setPingInterval(15));

        gateway.createCluster("scheduler-cluster");
        assertSame(gateway, gateway.startPingScheduler());
        assertSame(gateway, gateway.startPingScheduler(20));
        assertSame(gateway, gateway.stopPingScheduler());
    }

    @Test
    public void testClusterNodeManagementDelegation() {
        gateway.createCluster("nodes-cluster");

        assertSame(gateway, gateway.registerServer(7101));
        assertEquals(1, gateway.getCluster().getCluster().size());
        assertSame(gateway, gateway.registerServer(7102, hexacloud.core.model.NodeStatus.ONLINE));
        assertEquals(2, gateway.getCluster().getCluster().size());
        assertSame(gateway, gateway.registerServer(new hexacloud.core.model.ServerNode(
                "127.0.0.1", 7103, hexacloud.core.model.NodeStatus.OFFLINE, false)));
        assertEquals(3, gateway.getCluster().getCluster().size());
        assertSame(gateway, gateway.listClusterNodes());

        assertSame(gateway, gateway.deregisterServer("127.0.0.1:7103"));
        assertEquals(2, gateway.getCluster().getCluster().size());
        assertSame(gateway, gateway.deregisterLastServer());
        assertEquals(1, gateway.getCluster().getCluster().size());
        assertSame(gateway, gateway.deregisterAllServers());
        assertTrue(gateway.getCluster().getCluster().isEmpty());
        assertSame(gateway, gateway.registerAllServers());
        assertEquals(1, gateway.getCluster().getCluster().size());
    }

    @Test
    public void testClusterOperationsRequireActiveCluster() {
        assertThrows(IllegalStateException.class, () -> gateway.rateLimit(10, 5));
        assertThrows(IllegalStateException.class, () -> gateway.requireToken(true, "secret"));
        assertThrows(IllegalStateException.class, () -> gateway.allowedIps("127.0.0.1"));
        assertThrows(IllegalStateException.class, () -> gateway.timeout(1000));
        assertThrows(IllegalStateException.class, () -> gateway.registerServer(7000));
        assertThrows(IllegalStateException.class, () -> gateway.deregisterServer("127.0.0.1:7000"));
    }

    @Test
    public void testClusterValidationAndSelection() {
        assertThrows(IllegalArgumentException.class, () -> gateway.createCluster(null));
        assertThrows(IllegalArgumentException.class, () -> gateway.createCluster("   "));
        assertThrows(IllegalArgumentException.class, () -> gateway.useCluster("missing"));
        assertNull(gateway.getCluster("missing"));
        assertNull(gateway.getCluster((String) null));

        gateway.createCluster("cluster-one").createCluster("cluster-two");
        gateway.useCluster("cluster-one");
        assertEquals("cluster-one", gateway.getClusterName());
        gateway.requireToken(true, "secret").allowedIps("10.0.0.0/8").timeout(2500).rateLimit(75, 15);
        assertTrue(gateway.getCluster().isRequireToken());
        assertEquals("secret", gateway.getCluster().getSecret());
        assertEquals("10.0.0.0/8", gateway.getCluster().getAllowedIps());
        assertEquals(2500, gateway.getCluster().getTimeoutMs());
        assertEquals(75, gateway.getCluster().getRateLimitRequests());
        assertEquals(15, gateway.getCluster().getRateLimitDurationSeconds());
    }

    @Test
    public void testAuthServiceValidationAndRegistration() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> gateway.authService(null));
        assertThrows(IllegalArgumentException.class, () -> gateway.authService("   "));
        assertThrows(IllegalArgumentException.class, () -> gateway.authService("   ", 500));

        assertSame(gateway, gateway.authService("http://127.0.0.1:9999/auth"));
        assertSame(gateway, gateway.authService("http://127.0.0.1:9999/auth", 1200));
        ServerManager serverManager = readField(gateway, "serverManager", ServerManager.class);
        assertEquals(2, serverManager.getCustomFilters().size());
        assertInstanceOf(hexacloud.core.server.filter.builtin.ExternalAuthFilter.class,
                serverManager.getCustomFilters().get(0));
    }

    @Test
    public void testPerformanceProfileTcpxAndScanPackages() throws Exception {
        gateway.enableHttp(true);
        assertSame(gateway, gateway.performanceProfile(null));
        assertEquals(hexacloud.core.server.PerformanceProfile.STANDARD, gateway.getPerformanceProfile());

        assertSame(gateway, gateway.performanceProfile(hexacloud.core.server.PerformanceProfile.BALANCED_1GB));
        assertEquals(hexacloud.core.server.PerformanceProfile.BALANCED_1GB, gateway.getPerformanceProfile());
        ServerManager serverManager = readField(gateway, "serverManager", ServerManager.class);
        assertEquals(hexacloud.core.server.PerformanceProfile.BALANCED_1GB,
                serverManager.getPerformanceProfile());

        assertSame(gateway, gateway.enableTcpProxy(true));
        assertTrue(gateway.isTcpProxyEnabled());
        assertSame(gateway, gateway.tcpSoTimeout(1234));
        assertSame(gateway, gateway.tcpKeepAlive(false));
        assertEquals(Integer.valueOf(1234), readField(serverManager, "tcpSoTimeout", Integer.class));
        assertFalse(readField(serverManager, "tcpKeepAlive", Boolean.class));

        assertSame(gateway, gateway.sslContext(null));
        assertSame(gateway, gateway.scanPackages((String[]) null));
        assertSame(gateway, gateway.scanPackages(null, "  ", "hexacloud.infra.gateway"));
        @SuppressWarnings("unchecked")
        java.util.List<String> scanPackages = readField(gateway, "scanPackages", java.util.List.class);
        assertEquals(java.util.List.of("hexacloud.infra.gateway"), scanPackages);
    }

    @Test
    public void testGatewayIdentityAndStartStop() throws Exception {
        LocalGatewayAdapter unnamed = new LocalGatewayAdapter("temporary").port(5111);
        assertEquals("temporary", unnamed.getGatewayName());
        assertSame(unnamed, unnamed.gatewayName("renamed"));
        assertEquals("renamed", unnamed.getGatewayName());
        unnamed.gatewayName(null);
        assertEquals("gw-5111", unnamed.getGatewayName());
        assertSame(unnamed, unnamed.stop());

        gateway.createCluster("lifecycle-cluster");
        assertSame(gateway, gateway.start());
        assertTrue(gateway.isRunning());
        assertSame(gateway, gateway.stop());
        assertFalse(gateway.isRunning());
    }

    private static <T> T readField(Object target, String fieldName, Class<T> fieldType) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return fieldType.cast(field.get(target));
    }

    @Test
    public void testCustomScanPackages() throws Exception {
        // Positive case: Scan the package where our test classes reside
        gateway.scanPackages("hexacloud.infra.gateway");
        gateway.createCluster("test-scan-cluster");
        gateway.listen();

        TestScanListener.handled = false;
        gateway.eventManager().dispatch(new TestCustomScanEvent());
        assertTrue(TestScanListener.handled, "Listener in scanned package should have received the event");

        ServerManager serverManager = readField(gateway, "serverManager", ServerManager.class);
        RouteRegistry routeRegistry = readField(serverManager, "routeRegistry", RouteRegistry.class);
        assertTrue(routeRegistry.getRoutes().containsKey("TEST_SCAN_CMD"), "Controller in scanned package should be registered");

        gateway.stop();

        // Negative case: Scan a package that does NOT contain our test classes
        LocalGatewayAdapter negativeGateway = (LocalGatewayAdapter) GatewayFactory.createGateway("negative-gateway");
        negativeGateway.scanPackages("hexacloud.core.ports");
        negativeGateway.createCluster("negative-cluster");
        negativeGateway.listen();

        TestScanListener.handled = false;
        negativeGateway.eventManager().dispatch(new TestCustomScanEvent());
        assertFalse(TestScanListener.handled, "Listener in unscanned package should NOT have received the event");

        ServerManager negServerManager = readField(negativeGateway, "serverManager", ServerManager.class);
        RouteRegistry negRouteRegistry = readField(negServerManager, "routeRegistry", RouteRegistry.class);
        assertFalse(negRouteRegistry.getRoutes().containsKey("TEST_SCAN_CMD"), "Controller in unscanned package should NOT be registered");

        negativeGateway.stop();
    }
}

class TestCustomScanEvent implements hexacloud.core.event.Event {}

class TestScanListener implements hexacloud.core.event.EventController {
    public static boolean handled = false;

    @hexacloud.core.event.Subscribe
    public void onEvent(TestCustomScanEvent event) {
        handled = true;
    }
}

class TestScanController implements hexacloud.core.server.route.RouteController {
    public TestScanController() {}

    @hexacloud.core.server.route.RouteMapping("TEST_SCAN_CMD")
    public void handle(String args, java.io.PrintWriter out) {
        out.println("Scanned!");
    }
}
