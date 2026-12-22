package hexacloud.core.cluster;

import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.RoutingProtocol;
import hexacloud.core.model.ServerNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #39: snapshot reads, O(1) telemetry updates by host:port and safe
 * concurrent registration/deregistration on the hot path.
 */
public class ClusterHotPathTest {

    private ServerNode httpNode(String id, int port) {
        return new ServerNode(id, "http://127.0.0.1", port, NodeStatus.ONLINE, false)
                .withRoutingProtocol(RoutingProtocol.HTTP);
    }

    @Test
    public void testSnapshotAndDirectTelemetryWritesAreVisible() {
        Cluster cluster = new Cluster("hotpath-snapshot");
        cluster.registerServer(httpNode("n1", 18081));

        List<ServerNode> snapshot = cluster.getClusterSnapshot();
        assertEquals(1, snapshot.size());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.add(httpNode("n2", 18082)));

        ServerNode node = snapshot.get(0);
        assertEquals("127.0.0.1", node.getHostWithoutProtocol());
        node.setCpuUsage(42.5);
        node.setRamUsage(71.25);
        node.setLatencyMs(7);

        ServerNode current = cluster.getCluster().get(0);
        assertEquals(42.5, current.cpuUsage());
        assertEquals(71.25, current.ramUsage());
        assertEquals(7, current.latencyMs());
        assertSame(current, cluster.selectNode());
    }

    @Test
    public void testHostNormalizationWithoutRegex() {
        assertEquals("127.0.0.1", ServerNode.normalizeHost("http://127.0.0.1"));
        assertEquals("127.0.0.1", ServerNode.normalizeHost("https://127.0.0.1"));
        assertEquals("127.0.0.1", ServerNode.normalizeHost("127.0.0.1"));
        assertEquals("", ServerNode.normalizeHost(null));
        assertEquals("1http://host", ServerNode.normalizeHost("1http://host"));
    }

    @Test
    public void testReportNodeFailureMarksNodeOfflineAtThreshold() {
        String previous = System.getProperty("gatebridge.node.failureThreshold");
        System.setProperty("gatebridge.node.failureThreshold", "1");
        try {
            Cluster cluster = new Cluster("hotpath-failure");
            cluster.registerServer(httpNode("n1", 18083));
            String id = cluster.getCluster().get(0).getId();

            cluster.reportNodeFailure(id, new IOException("connection refused"));
            assertEquals(NodeStatus.OFFLINE, cluster.getCluster().get(0).status());

            cluster.reportNodeSuccess(id);
            assertNull(cluster.selectNode());
        } finally {
            if (previous == null) {
                System.clearProperty("gatebridge.node.failureThreshold");
            } else {
                System.setProperty("gatebridge.node.failureThreshold", previous);
            }
        }
    }

    @Test
    public void testConcurrentTelemetryStatusAndRegistration() throws Exception {
        final Cluster cluster = new Cluster("hotpath-concurrent");
        cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);

        final List<ServerNode> nodes = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            ServerNode node = httpNode("concurrent-" + i, 18100 + i);
            cluster.registerServer(node);
            nodes.add(node);
        }

        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        final CountDownLatch started = new CountDownLatch(4);

        Runnable telemetry = () -> {
            started.countDown();
            try {
                int i = 0;
                while (running.get()) {
                    ServerNode n = nodes.get(i++ & 3);
                    cluster.updateTelemetryServer(n.host(), n.port(), (double) (i % 100),
                            (double) (i % 80), "Java", i % 50, null);
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        };

        Runnable status = () -> {
            started.countDown();
            try {
                int i = 0;
                while (running.get()) {
                    ServerNode n = nodes.get(i++ & 3);
                    cluster.updateStatusServer(n.getId(), (i & 1) == 0 ? NodeStatus.ONLINE : NodeStatus.OFFLINE);
                    cluster.selectNode();
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        };

        Runnable registration = () -> {
            started.countDown();
            try {
                int i = 0;
                while (running.get()) {
                    ServerNode n = nodes.get(i++ & 3);
                    cluster.deregisterServer(n.getId());
                    cluster.registerServer(n);
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        };

        Runnable reader = () -> {
            started.countDown();
            try {
                while (running.get()) {
                    List<ServerNode> snapshot = cluster.getClusterSnapshot();
                    assertNotNull(snapshot);
                    for (ServerNode n : snapshot) {
                        assertNotNull(n);
                        assertNotNull(n.getHostWithoutProtocol());
                        assertTrue(n.cpuUsage() >= 0.0);
                    }
                    ServerNode selected = cluster.selectNode();
                    if (selected != null) {
                        assertEquals(NodeStatus.ONLINE, selected.status());
                    }
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        };

        List<Future<?>> futures = new ArrayList<>();
        futures.add(pool.submit(telemetry));
        futures.add(pool.submit(status));
        futures.add(pool.submit(registration));
        futures.add(pool.submit(reader));

        assertTrue(started.await(2, TimeUnit.SECONDS));
        Thread.sleep(300);
        running.set(false);
        for (Future<?> future : futures) {
            future.get(5, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        if (failure.get() != null) {
            fail("Concurrent cluster operation failed", failure.get());
        }
        assertNotNull(cluster.getClusterSnapshot());
        assertTrue(cluster.getCluster().size() <= 4);
    }
}
