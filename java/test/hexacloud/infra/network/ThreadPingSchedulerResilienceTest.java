package hexacloud.infra.network;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.cluster.event.ClusterEvent;
import hexacloud.core.cluster.event.ClusterEvent.NodeStatusChanged;
import hexacloud.core.cluster.event.ClusterEventBusManager;
import hexacloud.core.cluster.event.ClusterListener;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.PingResult;
import hexacloud.core.model.ServerNode;
import hexacloud.core.ports.PingClientPort;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #38: invalid hosts must be rejected on registration, one bad node must
 * not abort the scheduler tick, exceptional ping futures must map to OFFLINE,
 * and stopping the scheduler must close the ping client.
 */
public class ThreadPingSchedulerResilienceTest {

    @Test
    public void testInvalidHostsAreRejectedAndValidHostsAccepted() {
        assertFalse(ServerNode.isValidHost(null));
        assertFalse(ServerNode.isValidHost(""));
        assertFalse(ServerNode.isValidHost("   "));
        assertFalse(ServerNode.isValidHost("http://bad host"));
        assertFalse(ServerNode.isValidHost("http://exa mple.com"));
        assertFalse(ServerNode.isValidHost("http://[::1"));
        assertFalse(ServerNode.isValidHost("http://"));
        assertFalse(ServerNode.isValidHost("http://:8080"));
        assertFalse(ServerNode.isValidHost("http://localhost:notaport"));

        assertTrue(ServerNode.isValidHost("localhost"));
        assertTrue(ServerNode.isValidHost("http://localhost"));
        assertTrue(ServerNode.isValidHost("127.0.0.1"));
        assertTrue(ServerNode.isValidHost("http://127.0.0.1:8080"));
        assertTrue(ServerNode.isValidHost("ws://192.168.1.5"));
        assertTrue(ServerNode.isValidHost("grpc://my-service.domain.com"));
        assertTrue(ServerNode.isValidHost("http://[::1]:8080"));
        assertTrue(ServerNode.isValidHost("http://my_service.internal:9000"));

        Cluster cluster = new Cluster("invalid-host-cluster");
        cluster.registerServer(new ServerNode("bad-1", "http://bad host", 7001, NodeStatus.ONLINE, false));
        cluster.registerServer(new ServerNode("bad-2", "http://exa mple.com", 7002, NodeStatus.ONLINE, false));
        cluster.registerServer(new ServerNode("bad-3", "http://[::1", 7003, NodeStatus.ONLINE, false));
        assertTrue(cluster.getCluster().isEmpty(), "malformed hosts must not be registered");

        cluster.registerServer(new ServerNode("good", "http://localhost", 7004, NodeStatus.ONLINE, false));
        assertEquals(1, cluster.getCluster().size());
    }

    @Test
    public void testBadNodeDoesNotBlockFollowingNodesAndSyncFailureMapsOffline() throws Exception {
        ClusterEventBusManager eventManager = new ClusterEventBusManager();
        CountDownLatch offlineLatch = new CountDownLatch(1);
        List<String> offlineNodes = new CopyOnWriteArrayList<>();
        ClusterListener listener = event -> {
            if (event instanceof NodeStatusChanged) {
                NodeStatusChanged changed = (NodeStatusChanged) event;
                if (changed.status() == NodeStatus.OFFLINE) {
                    offlineNodes.add(changed.nodeId());
                    offlineLatch.countDown();
                }
            }
        };
        eventManager.sub(ClusterEvent.NodeStatusChanged.class, listener);

        CountDownLatch goodPingLatch = new CountDownLatch(1);
        AtomicBoolean closed = new AtomicBoolean(false);
        PingClientPort pingClient = new PingClientPort() {
            @Override
            public CompletableFuture<PingResult> fetchPingAsync(String clusterName, ServerNode node) {
                if ("bad-node".equals(node.getId())) {
                    throw new IllegalArgumentException("Illegal character in authority");
                }
                goodPingLatch.countDown();
                return CompletableFuture.completedFuture(new PingResult(NodeStatus.ONLINE, false));
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        ServerNode badNode = new ServerNode("bad-node", "http://bad host", 7001, NodeStatus.ONLINE, false);
        ServerNode goodNode = new ServerNode("good-node", "http://127.0.0.1", 7002, NodeStatus.ONLINE, false);

        ThreadPingScheduler scheduler = new ThreadPingScheduler("resilience-cluster", eventManager, pingClient);
        scheduler.setFailureThreshold(1);
        scheduler.setInterval(1);
        scheduler.startPingScheduler(() -> Arrays.asList(badNode, goodNode));
        try {
            assertTrue(goodPingLatch.await(3, TimeUnit.SECONDS),
                    "node after the invalid node must still be pinged in the same tick");
            assertTrue(offlineLatch.await(3, TimeUnit.SECONDS),
                    "synchronous ping failure must map to an OFFLINE outcome");
            assertTrue(offlineNodes.contains("bad-node"));
        } finally {
            scheduler.stopPingScheduler();
        }
        assertTrue(closed.get(), "stopPingScheduler() must close the ping client");
    }

    @Test
    public void testExceptionalPingFutureMapsToOffline() throws Exception {
        ClusterEventBusManager eventManager = new ClusterEventBusManager();
        CountDownLatch offlineLatch = new CountDownLatch(1);
        AtomicInteger offlineEvents = new AtomicInteger();
        ClusterListener listener = event -> {
            if (event instanceof NodeStatusChanged) {
                NodeStatusChanged changed = (NodeStatusChanged) event;
                if (changed.status() == NodeStatus.OFFLINE && "async-node".equals(changed.nodeId())) {
                    offlineEvents.incrementAndGet();
                    offlineLatch.countDown();
                }
            }
        };
        eventManager.sub(ClusterEvent.NodeStatusChanged.class, listener);

        PingClientPort pingClient = new PingClientPort() {
            @Override
            public CompletableFuture<PingResult> fetchPingAsync(String clusterName, ServerNode node) {
                CompletableFuture<PingResult> failed = new CompletableFuture<>();
                failed.completeExceptionally(new RuntimeException("ping execution failed"));
                return failed;
            }
        };

        ServerNode node = new ServerNode("async-node", "http://127.0.0.1", 7003, NodeStatus.ONLINE, false);
        ThreadPingScheduler scheduler = new ThreadPingScheduler("async-cluster", eventManager, pingClient);
        scheduler.setFailureThreshold(1);
        scheduler.setInterval(1);
        scheduler.startPingScheduler(() -> Arrays.asList(node));
        try {
            assertTrue(offlineLatch.await(3, TimeUnit.SECONDS),
                    "exceptionally() handler must evaluate an OFFLINE outcome for failed futures");
            assertEquals(1, offlineEvents.get());
        } finally {
            scheduler.stopPingScheduler();
        }
    }
}
