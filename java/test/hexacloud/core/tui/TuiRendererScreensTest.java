package hexacloud.core.tui;

import dev.watashi.tui4j.view.View;
import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.ClusterRegistry;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.PingProtocol;
import hexacloud.core.model.RoutingProtocol;
import hexacloud.core.model.ServerNode;
import hexacloud.core.tui.view.ClusterDetailViewRenderer;
import hexacloud.core.tui.view.NodeConfigViewRenderer;
import hexacloud.core.utils.common.DebugUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

public class TuiRendererScreensTest {

    private TerminalUI tui;

    @BeforeEach
    public void setUp() {
        ClusterRegistry.getInstance().clear();
        tui = new TerminalUI("Render Test");
    }

    @AfterEach
    public void tearDown() {
        ClusterRegistry.getInstance().clear();
    }

    private static ServerNode node(String name, int port, NodeStatus status, String runtime,
                                   PingProtocol protocol, String path, String headerName, String headerValue) {
        ServerNode node = new ServerNode(name, "http://127.0.0.1", port, status, false,
                protocol, path, headerName, headerValue, false, false, RoutingProtocol.HTTP);
        node.setRuntime(runtime);
        node.setLatencyMs(12);
        node.setCpuUsage(25.5);
        node.setRamUsage(128.0);
        return node;
    }

    @Test
    public void clusterDetailEmptyAndPopulatedRendering() {
        TuiState state = tui.state();
        state.selectedClusterName = "demo";
        state.targetRequireToken = false;
        state.targetAllowedIps = "";
        state.targetTimeoutMs = 1500;
        state.targetRateLimitRequests = 10;
        state.targetRateLimitDurationSeconds = 30;
        state.globalPingInterval = 5;
        state.nodes = new ArrayList<>();

        ClusterDetailViewRenderer renderer = new ClusterDetailViewRenderer(tui);
        String emptyText = renderer.view(40, 15).plain();
        assertTrue(emptyText.contains("demo - Cluster Console"), emptyText);
        assertTrue(emptyText.contains("No services registered."), emptyText);
        assertTrue(emptyText.contains("No logs recorded for this cluster."), emptyText);
        assertTrue(emptyText.contains("Optional"), emptyText);
        assertTrue(emptyText.contains("Allowed:  Any Client"), emptyText);

        Cluster cluster = ClusterRegistry.getInstance().createCluster("demo");
        cluster.setSecret("super-secret-token-value");
        cluster.setAllowedIps("10.0.0.1,10.0.0.2,10.0.0.3");
        cluster.setTimeoutMs(2000);
        cluster.setRateLimit(20, 60);
        state.selectedClusterName = "demo";
        state.targetRequireToken = true;
        state.targetAllowedIps = cluster.getAllowedIps();
        state.targetTimeoutMs = 2000;
        state.targetRateLimitRequests = 20;
        state.targetRateLimitDurationSeconds = 60;
        state.nodes = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ServerNode n = node("node-" + i, i == 0 ? 0 : 8000 + i,
                    i % 2 == 0 ? NodeStatus.ONLINE : NodeStatus.OFFLINE,
                    i == 1 ? "Java 21" : "", PingProtocol.HTTP, "/ping", null, null);
            state.nodes.add(n);
        }
        state.selectedNodeIndex = 5;
        state.servicesViewportStart = 2;
        state.targetAllowedIps = "10.0.0.1,10.0.0.2,10.0.0.3";
        DebugUtils.info("demo", "http://127.0.0.1:8002", "cluster detail log message");
        DebugUtils.info("other-cluster", null, "unrelated log");

        String populated = renderer.view(120, 40).plain();
        assertTrue(populated.contains("Token Required"), populated);
        assertTrue(populated.contains("super-secre..."), populated);
        assertTrue(populated.contains("10.0.0.1,10..."), populated);
        assertTrue(populated.contains("20 reqs / 60s"), populated);
        assertTrue(populated.contains("cluster detail log message"), populated);
        assertTrue(populated.contains("▲"), populated);
        assertTrue(populated.contains("▼"), populated);

        tui.state().selectedNodeIndex = 9;
        tui.state().servicesViewportStart = 0;
        String scrolled = renderer.view(120, 40).plain();
        assertTrue(scrolled.contains("ONLINE"), scrolled);
        assertTrue(scrolled.contains("▲"), scrolled);
        assertFalse(scrolled.contains("▼"), scrolled);

        tui.state().selectedClusterName = "missing";
        tui.state().nodes.clear();
        String missingCluster = renderer.view(80, 24).plain();
        assertTrue(missingCluster.contains("N/A"), missingCluster);

        tui.readOnly(true);
        tui.nodeConfigurationEnabled(false);
        tui.gatewayManagementEnabled(false);
        tui.nodeManagementEnabled(false);
        tui.tokenManagementEnabled(false);
        String readOnly = renderer.view(120, 40).plain();
        assertTrue(readOnly.contains("Controls:"), readOnly);
        assertFalse(readOnly.contains("[Enter] Node Config"), readOnly);
        assertFalse(readOnly.contains("[G] Gateway"), readOnly);
        assertFalse(readOnly.contains("[A] Add"), readOnly);
        assertFalse(readOnly.contains("[I] IPs"), readOnly);
    }

    @Test
    public void nodeConfigEmptyAndPopulatedRendering() {
        TuiState state = tui.state();
        state.selectedClusterName = "cfg";
        state.nodes = new ArrayList<>();
        state.selectedNodeIndex = 0;

        NodeConfigViewRenderer renderer = new NodeConfigViewRenderer(tui);
        String noNode = renderer.view(120, 40).plain();
        assertTrue(noNode.contains("Node Config Panel"), noNode);
        assertFalse(noNode.contains("NODE CONFIGURATION PANEL"), noNode);

        ServerNode rich = node("node-rich", 8080, NodeStatus.ONLINE, "Java 21",
                PingProtocol.HTTP, "/healthz", "X-Key", "secret").withDynamic(true);
        state.nodes.add(rich);
        state.selectedNodeIndex = 0;
        DebugUtils.info("cfg", rich.getFullHost(), "node config log message");

        String online = renderer.view(120, 40).plain();
        assertTrue(online.contains("NODE CONFIGURATION PANEL - http://127.0.0.1:8080"), online);
        assertTrue(online.contains("Ping Proto: HTTP"), online);
        assertTrue(online.contains("Path/Route: /healthz"), online);
        assertTrue(online.contains("Header: X-Key"), online);
        assertTrue(online.contains("Token:  secret"), online);
        assertTrue(online.contains("DYNAMIC"), online);
        assertTrue(online.contains("Java 21"), online);
        assertTrue(online.contains("12 ms"), online);
        assertTrue(online.contains("25.5 %"), online);
        assertTrue(online.contains("128.0 MB"), online);
        assertTrue(online.contains("node config log message"), online);
        assertTrue(online.contains("[P] Toggle Ping"), online);

        ServerNode sparse = node("node-sparse", 9090, NodeStatus.OFFLINE, "",
                PingProtocol.NONE, "/", null, null);
        state.nodes = new ArrayList<>(Arrays.asList(rich, sparse));
        state.selectedNodeIndex = 1;
        DebugUtils.info("cfg", sparse.getFullHost(), "sparse log message");
        String offline = renderer.view(80, 24).plain();
        assertTrue(offline.contains("Ping Proto: NONE"), offline);
        assertTrue(offline.contains("Header: None"), offline);
        assertTrue(offline.contains("Token:  None"), offline);
        assertTrue(offline.contains("STATIC"), offline);
        assertTrue(offline.contains("Latency(RTT): -"), offline);
        assertTrue(offline.contains("CPU Load:     -"), offline);
        assertTrue(offline.contains("RAM Memory:   -"), offline);
        assertTrue(offline.contains("sparse log message"), offline);
        assertTrue(offline.contains("NONE"), offline);

        ServerNode noLogs = node("node-nologs", 7070, NodeStatus.ONLINE, "",
                PingProtocol.HTTP, "/", null, null);
        state.nodes = new ArrayList<>();
        state.nodes.add(noLogs);
        state.selectedNodeIndex = 0;
        tui.readOnly(true);
        String readOnly = renderer.view(120, 40).plain();
        assertTrue(readOnly.contains("No logs recorded for this service."), readOnly);
        assertFalse(readOnly.contains("[E] Change Path"), readOnly);
        assertTrue(readOnly.contains("Status: ONLINE"), readOnly);

        tui.readOnly(false);
        tui.nodeConfigurationEnabled(false);
        String notEditable = renderer.view(120, 40).plain();
        assertFalse(notEditable.contains("[E] Change Path"), notEditable);
        assertTrue(notEditable.contains("Status: ONLINE"), notEditable);

        state.selectedNodeIndex = 5;
        String outOfRange = renderer.view(80, 24).plain();
        assertTrue(outOfRange.contains("Node Config Panel"), outOfRange);
    }
}
