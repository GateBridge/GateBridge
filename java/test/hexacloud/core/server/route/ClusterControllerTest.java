package hexacloud.core.server.route;

import static org.junit.jupiter.api.Assertions.*;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.cluster.event.ClusterEventBusManager;
import hexacloud.core.config.ClusterConfig;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;
import hexacloud.core.utils.json.JsonSerializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.PrintWriter;
import java.io.StringWriter;

@ExtendWith(MockitoExtension.class)
public class ClusterControllerTest {

    @Mock
    private ClusterEventBusManager eventManager;

    private Cluster cluster;
    private ClusterController controller;

    @BeforeEach
    public void setUp() {
        ClusterRegistry.getInstance().clear();
        cluster = new Cluster("controller-test-cluster", eventManager);
        controller = new ClusterController(cluster);
    }

    @AfterEach
    public void tearDown() {
        ClusterRegistry.getInstance().clear();
    }

    private static String invoke(java.util.function.BiConsumer<String, PrintWriter> handler, String args) {
        StringWriter buffer = new StringWriter();
        handler.accept(args, new PrintWriter(buffer, true));
        return buffer.toString().trim();
    }

    @Test
    public void testGetNodesEmptyAndPopulated() {
        assertEquals("", invoke(controller::getNodes, ""));

        cluster.registerServer(new ServerNode("127.0.0.1", 8080, NodeStatus.ONLINE, false));
        assertEquals("http://127.0.0.1:8080=ONLINE;", invoke(controller::getNodes, ""));
    }

    @Test
    public void testRegisterValidAndInvalidPort() {
        String ok = invoke(controller::register, "8080");
        assertTrue(ok.startsWith("SUCCESS: Node port 8080 registered."));
        assertEquals(1, cluster.getCluster().size());

        String invalid = invoke(controller::register, "not-a-port");
        assertTrue(invalid.startsWith("ERROR: Invalid port format: not-a-port"));
        assertEquals(1, cluster.getCluster().size());
    }

    @Test
    public void testTelemetryValidationAndUpdateErrors() {
        assertTrue(invoke(controller::telemetry, null).startsWith("ERROR: Missing arguments."));
        assertTrue(invoke(controller::telemetry, "   ").startsWith("ERROR: Missing arguments."));
        assertTrue(invoke(controller::telemetry, "host=127.0.0.1").startsWith("ERROR: Missing or invalid host/port"));
        assertTrue(invoke(controller::telemetry, "host=127.0.0.1&port=9999")
                .startsWith("ERROR: Node not registered: 127.0.0.1:9999"));
    }

    @Test
    public void testTelemetryUpdatesRegisteredNode() {
        cluster.registerServer(new ServerNode("127.0.0.1", 7001, NodeStatus.OFFLINE, false));
        String response = invoke(controller::telemetry,
                "host=127.0.0.1&port=7001&status=ONLINE&cpu=12.5&ram=42.5&language=Java&latency=9");

        assertTrue(response.startsWith("SUCCESS: Telemetry updated for 127.0.0.1:7001"));
        ServerNode node = cluster.getCluster().get(0);
        assertEquals(NodeStatus.ONLINE, node.status());
        assertEquals(12.5, node.cpuUsage());
        assertEquals(42.5, node.ramUsage());
        assertEquals("Java", node.runtime());
        assertEquals(9, node.latencyMs());
    }

    @Test
    public void testDeregisterValidationAndRemoval() {
        assertTrue(invoke(controller::deregister, null).startsWith("ERROR: Missing host address."));
        assertTrue(invoke(controller::deregister, "  ").startsWith("ERROR: Missing host address."));

        cluster.registerServer(new ServerNode("127.0.0.1", 8080, NodeStatus.ONLINE, false));
        String response = invoke(controller::deregister, " 127.0.0.1:8080 ");
        assertTrue(response.startsWith("SUCCESS: Node 127.0.0.1:8080 deregistered."));
        assertTrue(cluster.getCluster().isEmpty());
    }

    @Test
    public void testCreateClusterAndListClusters() {
        assertTrue(invoke(controller::createCluster, null).startsWith("ERROR: Missing cluster name."));
        assertTrue(invoke(controller::createCluster, "  ").startsWith("ERROR: Missing cluster name."));

        String created = invoke(controller::createCluster, "extra-cluster");
        assertTrue(created.startsWith("SUCCESS: Cluster 'extra-cluster' created."));
        assertNotNull(ClusterRegistry.getInstance().getCluster("extra-cluster"));

        String listed = invoke(controller::listClusters, "");
        assertTrue(listed.contains("controller-test-cluster;"));
        assertTrue(listed.contains("extra-cluster;"));
    }

    @Test
    public void testGetClusterConfigAndSetters() {
        cluster.setTimeoutMs(1234);
        cluster.setAllowedIps("10.0.0.1");
        cluster.setRateLimit(80, 12);
        cluster.setRequireToken(true);
        cluster.setSecret("secret-value");

        String config = invoke(controller::getClusterConfig, "");
        assertTrue(config.contains("requireToken=true;"));
        assertTrue(config.contains("timeoutMs=1234;"));
        assertTrue(config.contains("allowedIps=10.0.0.1;"));
        assertTrue(config.contains("rateLimitRequests=80;"));
        assertTrue(config.contains("rateLimitDurationSeconds=12;"));

        assertTrue(invoke(controller::setAllowedIps, " 10.0.0.2 ").startsWith("SUCCESS: Allowed IPs updated."));
        assertEquals("10.0.0.2", cluster.getAllowedIps());

        assertTrue(invoke(controller::setTimeout, "not-a-number").startsWith("ERROR: Invalid timeout:"));
        assertTrue(invoke(controller::setTimeout, " 2500 ").startsWith("SUCCESS: Timeout updated."));
        assertEquals(2500, cluster.getTimeoutMs());

        assertTrue(invoke(controller::setRateLimit, "100").startsWith("ERROR: Expected format:"));
        assertTrue(invoke(controller::setRateLimit, "100 nope").startsWith("ERROR: Invalid format."));
        assertTrue(invoke(controller::setRateLimit, "150 30").startsWith("SUCCESS: Rate limit updated."));
        assertEquals(150, cluster.getRateLimitRequests());
        assertEquals(30, cluster.getRateLimitDurationSeconds());
    }

    @Test
    public void testGetGlobalConfig() {
        String config = invoke(controller::getGlobalConfig, "");
        assertEquals("maxClusterSize=" + ClusterConfig.MAX_CLUSTER_SIZE
                + ";maxWorkers=" + ClusterConfig.MAX_WORKERS
                + ";pingInterval=" + ClusterConfig.DEFAULT_PING_INTERVAL_SECONDS
                + ";httpVersion=" + ClusterConfig.HTTP_VERSION.name() + ";", config);
    }

    @Test
    public void testGetNodesJsonReturnsSerializedCluster() {
        cluster.registerServer(new ServerNode("127.0.0.1", 8080, NodeStatus.ONLINE, false));
        String json = invoke(controller::getNodesJson, "");
        assertEquals(JsonSerializer.serialize(cluster.getCluster()), json);
        assertTrue(json.startsWith("["));
        assertTrue(json.contains("http://127.0.0.1"));
    }
}
