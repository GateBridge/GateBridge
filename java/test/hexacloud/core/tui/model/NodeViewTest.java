package hexacloud.core.tui.model;

import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.PingProtocol;
import hexacloud.core.model.RoutingProtocol;
import hexacloud.core.model.ServerNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class NodeViewTest {

    @Test
    public void testFromCopiesAllServerNodeFields() {
        ServerNode node = new ServerNode("node-1", "http://example.com", 8080, NodeStatus.ONLINE,
                false, PingProtocol.HTTP, "/health", "X-Auth", "secret", true, false, RoutingProtocol.HTTP);
        node.setLatencyMs(17);
        node.setCpuUsage(42.5);
        node.setRamUsage(256.0);
        node.setRuntime("Java 21");

        NodeView view = NodeView.from(node);
        assertNotNull(view);
        assertEquals("node-1", view.id());
        assertEquals("node-1", view.getId());
        assertEquals("node-1", view.name());
        assertEquals("node-1", view.getName());
        assertEquals("http://example.com", view.host());
        assertEquals("http://example.com", view.getHost());
        assertEquals(8080, view.port());
        assertEquals(8080, view.getPort());
        assertEquals(NodeStatus.ONLINE, view.status());
        assertEquals(NodeStatus.ONLINE, view.getStatus());
        assertFalse(view.isExternal());
        assertEquals(PingProtocol.HTTP, view.pingProtocol());
        assertEquals(PingProtocol.HTTP, view.getPingProtocol());
        assertEquals("/health", view.pingPath());
        assertEquals("/health", view.getPingPath());
        assertEquals("X-Auth", view.pingHeaderName());
        assertEquals("X-Auth", view.getPingHeaderName());
        assertEquals("secret", view.pingHeaderValue());
        assertEquals("secret", view.getPingHeaderValue());
        assertTrue(view.isDynamic());
        assertFalse(view.telemetryOnly());
        assertEquals(RoutingProtocol.HTTP, view.routingProtocol());
        assertEquals(RoutingProtocol.HTTP, view.getRoutingProtocol());
        assertEquals(17, view.latencyMs());
        assertEquals(17, view.getLatencyMs());
        assertEquals(42.5, view.cpuUsage(), 0.0001);
        assertEquals(42.5, view.getCpuUsage(), 0.0001);
        assertEquals(256.0, view.ramUsage(), 0.0001);
        assertEquals(256.0, view.getRamUsage(), 0.0001);
        assertEquals("Java 21", view.runtime());
        assertEquals("Java 21", view.getRuntime());
        assertEquals("GATEWAY", view.role());
        assertEquals("GATEWAY", view.getRole());
        assertEquals("GATEWAY", view.nodeRole());
        assertEquals("http://example.com:8080", view.getFullHost());
        assertEquals("example.com", view.getHostWithoutProtocol());

        NodeView second = NodeView.from(node);
        assertEquals(view, second);
        assertEquals(view.hashCode(), second.hashCode());
        assertEquals(view, view);
        assertNotEquals(view, null);
        assertNotEquals(view, "node-1");
        assertTrue(view.toString().contains("node-1"));
        assertTrue(view.toString().contains("http://example.com"));
        assertEquals("", new NodeView(null, null, null, 0, null, false, null, null, null, null,
                false, false, null, 0, 0, 0, null, null).getHostWithoutProtocol());
    }

    @Test
    public void testFromNullAndRoleCalculation() {
        assertNull(NodeView.from(null));

        ServerNode external = new ServerNode("ext", "https://ext.example", 443, NodeStatus.OFFLINE,
                true, PingProtocol.NONE, null, null, null);
        NodeView externalView = NodeView.from(external);
        assertEquals("EXTERNAL", externalView.role());

        ServerNode telemetry = new ServerNode("tel", "http://10.0.0.2", 9000, NodeStatus.ONLINE,
                false, PingProtocol.TCP, "/ping", null, null, false, true);
        NodeView telemetryView = NodeView.from(telemetry);
        assertEquals("TELEMETRY", telemetryView.role());
        assertEquals("/ping", telemetryView.pingPath());
        assertEquals("http://10.0.0.2:9000", telemetryView.getFullHost());
        assertEquals("10.0.0.2", telemetryView.getHostWithoutProtocol());
    }

    @Test
    public void testConstructorDefaultsAndEqualityDifferences() {
        NodeView defaults = new NodeView(null, null, null, 0, null, false, null, null, null, null,
                false, false, null, 0, 0.0, 0.0, null, null);
        assertEquals("", defaults.id());
        assertEquals("", defaults.name());
        assertEquals("", defaults.host());
        assertEquals(0, defaults.port());
        assertEquals(NodeStatus.OFFLINE, defaults.status());
        assertFalse(defaults.isExternal());
        assertEquals(PingProtocol.HTTP, defaults.pingProtocol());
        assertEquals("/", defaults.pingPath());
        assertNull(defaults.pingHeaderName());
        assertNull(defaults.pingHeaderValue());
        assertFalse(defaults.isDynamic());
        assertFalse(defaults.telemetryOnly());
        assertEquals(RoutingProtocol.HTTP, defaults.routingProtocol());
        assertEquals(0, defaults.latencyMs());
        assertEquals(0.0, defaults.cpuUsage(), 0.0001);
        assertEquals(0.0, defaults.ramUsage(), 0.0001);
        assertEquals("", defaults.runtime());
        assertEquals("GATEWAY", defaults.role());
        assertEquals(defaults, defaults);

        NodeView base = new NodeView("id", "name", "http://host", 80, NodeStatus.ONLINE, false,
                PingProtocol.HTTP, "/", "H", "V", false, false, RoutingProtocol.HTTP, 1, 2.0, 3.0,
                "rt", "GATEWAY");
        NodeView same = new NodeView("id", "name", "http://host", 80, NodeStatus.ONLINE, false,
                PingProtocol.HTTP, "/", "H", "V", false, false, RoutingProtocol.HTTP, 1, 2.0, 3.0,
                "rt", "GATEWAY");
        assertEquals(base, same);
        assertEquals(base.hashCode(), same.hashCode());

        assertNotEquals(base, new NodeView("id", "name", "http://host", 81, NodeStatus.ONLINE, false,
                PingProtocol.HTTP, "/", "H", "V", false, false, RoutingProtocol.HTTP, 1, 2.0, 3.0,
                "rt", "GATEWAY"));
        assertNotEquals(base, new NodeView("id", "name", "http://host", 80, NodeStatus.ONLINE, false,
                PingProtocol.HTTP, "/", "H", "V", false, false, RoutingProtocol.HTTP, 1, 2.0, 3.0,
                "other", "GATEWAY"));
        assertNotEquals(base, new NodeView("id", "name", "http://host", 80, NodeStatus.ONLINE, false,
                PingProtocol.HTTP, "/", "H", "V", false, false, RoutingProtocol.HTTP, 1, 2.0, 3.0,
                "rt", "TELEMETRY"));
    }
}
