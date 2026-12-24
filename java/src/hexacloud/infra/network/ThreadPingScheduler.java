package hexacloud.infra.network;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import hexacloud.core.cluster.event.ClusterEvent;
import hexacloud.core.cluster.event.ClusterEventBusManager;
import hexacloud.core.cluster.event.ClusterListener;
import hexacloud.core.cluster.event.ClusterEvent.NodeStatusChanged;
import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.PingResult;
import hexacloud.core.model.ServerNode;
import hexacloud.core.ports.PingClientPort;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.concurrent.ThreadManager;
import hexacloud.core.config.ClusterConfig;

/**
 * Thread ping scheduler that schedules health check tasks at fixed rates 
 * using decoupled PingClientPort adapters.
 */
public class ThreadPingScheduler {

    private volatile ScheduledExecutorService scheduler;

    private int interval = ClusterConfig.DEFAULT_PING_INTERVAL_SECONDS;

    private volatile int failureThreshold = ClusterConfig.DEFAULT_FAILURE_THRESHOLD;

    private volatile int recoveryThreshold = ClusterConfig.DEFAULT_RECOVERY_THRESHOLD;

    private final ConcurrentHashMap<String, AtomicInteger> failureCounters = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, AtomicInteger> recoveryCounters = new ConcurrentHashMap<>();

    private final String clusterName;

    private final PingClientPort pingClient;

    private final ClusterEventBusManager eventManager;

    private boolean pingClientAcquired;

    public ThreadPingScheduler(String clusterName, ClusterEventBusManager eventManager) {
        this(clusterName, eventManager, null);
    }

    /**
     * Creates a scheduler using the supplied ping client (for shared/custom
     * adapters). The client is closed when the scheduler is stopped.
     * Passing {@code null} creates a dedicated {@link MultiProtocolPingAdapter}.
     */
    public ThreadPingScheduler(String clusterName, ClusterEventBusManager eventManager, PingClientPort pingClient) {
        this.clusterName = clusterName;
        this.eventManager = eventManager;
        this.pingClient = pingClient != null ? pingClient : new MultiProtocolPingAdapter();
        this.pingClientAcquired = true;
        if (eventManager != null) {
            eventManager.sub(ClusterEvent.NodeDeregistered.class, (ClusterListener) event -> {
                if (event instanceof ClusterEvent.NodeDeregistered) {
                    ClusterEvent.NodeDeregistered dereg = (ClusterEvent.NodeDeregistered) event;
                    if (dereg.host() != null) {
                        failureCounters.remove(dereg.host());
                        recoveryCounters.remove(dereg.host());
                    }
                }
            });
        }
    }
    
    private void acquirePingClientIfNeeded() {
        if (!pingClientAcquired) {
            pingClientAcquired = true;
        }
    }

    private void releasePingClient() {
        boolean closeClient = false;
        synchronized (this) {
            if (pingClientAcquired) {
                pingClientAcquired = false;
                closeClient = true;
            }
        }
        if (closeClient) {
            try {
                pingClient.close();
            } catch (Exception e) {
                DebugUtils.error(clusterName, null, "Error closing ping client", e);
            }
        }
    }

    public void startPingScheduler(Supplier<List<ServerNode>> clusterSupplier) {

        synchronized (this) {
            acquirePingClientIfNeeded();
            if(scheduler == null || scheduler.isShutdown()) {
                scheduler = ThreadManager.newScheduledThreadPool(ClusterConfig.SCHEDULER_THREAD_POOL_SIZE, "ping-scheduler-");
                scheduler.scheduleAtFixedRate(() -> {
                    try {
                        List<ServerNode> nodes = clusterSupplier != null ? clusterSupplier.get() : null;
                        if (nodes == null) {
                            return;
                        }
                        for (ServerNode node : nodes) {
                            if (node == null) {
                                continue;
                            }
                            try {
                                pingClusterNode(node);
                            } catch (Exception nodeError) {
                                DebugUtils.error(clusterName, node.getFullHost(),
                                        "Ping failed for node " + node.getId() + "; continuing with remaining nodes",
                                        nodeError);
                                try {
                                    evaluatePingOutcome(node, NodeStatus.OFFLINE);
                                } catch (Exception evalError) {
                                    DebugUtils.error(clusterName, node.getFullHost(),
                                            "Failed to record OFFLINE outcome for node " + node.getId(), evalError);
                                }
                            }
                        }
                    } catch (Exception e) {
                        DebugUtils.error(clusterName, null, "Unexpected error in ping scheduler execution", e);
                    }
                }, 0, this.interval, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }

    public void stopPingScheduler() {
        ScheduledExecutorService current = this.scheduler;
        if (current != null && !current.isShutdown()) {
            current.shutdown();
            try {
                if (!current.awaitTermination(ClusterConfig.AWAIT_TERMINATION_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    current.shutdownNow();
                }
            } catch (InterruptedException e) {
                current.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        releasePingClient();
    }

    public void setInterval(int intervalInSeconds) {
        this.interval = intervalInSeconds;
    }

    public int getFailureThreshold() {
        return failureThreshold;
    }

    public void setFailureThreshold(int failureThreshold) {
        this.failureThreshold = Math.max(1, failureThreshold);
    }

    public int getRecoveryThreshold() {
        return recoveryThreshold;
    }

    public void setRecoveryThreshold(int recoveryThreshold) {
        this.recoveryThreshold = Math.max(1, recoveryThreshold);
    }

    public void evaluatePingOutcome(ServerNode node, NodeStatus resultStatus) {
        String nodeId = node.getId();
        if (resultStatus == NodeStatus.ONLINE) {
            failureCounters.compute(nodeId, (k, v) -> v == null ? new AtomicInteger(0) : v).set(0);
            AtomicInteger successes = recoveryCounters.computeIfAbsent(nodeId, k -> new AtomicInteger());
            int s = successes.incrementAndGet();
            if (node.status() != NodeStatus.ONLINE && s >= recoveryThreshold && successes.compareAndSet(s, 0)) {
                if (eventManager != null) {
                    eventManager.dispatch(new NodeStatusChanged(node.getFullHost(), NodeStatus.ONLINE, nodeId));
                }
                DebugUtils.info("Dispatching NodeStatusChanged ONLINE event for node " + node.getFullHost() + " (" + nodeId + ")");
            }
        } else {
            recoveryCounters.compute(nodeId, (k, v) -> v == null ? new AtomicInteger(0) : v).set(0);
            AtomicInteger failures = failureCounters.computeIfAbsent(nodeId, k -> new AtomicInteger());
            int f = failures.incrementAndGet();
            if (node.status() != NodeStatus.OFFLINE && f >= failureThreshold && failures.compareAndSet(f, 0)) {
                if (eventManager != null) {
                    eventManager.dispatch(new NodeStatusChanged(node.getFullHost(), NodeStatus.OFFLINE, nodeId));
                }
                DebugUtils.info("Dispatching NodeStatusChanged OFFLINE event for node " + node.getFullHost() + " (" + nodeId + ")");
            }
        }
    }

    private void pingClusterNode(ServerNode node) {
        if (!node.pingEnabled()) {
            return;
        }
        CompletableFuture<PingResult> response;
        try {
            response = pingClient.fetchPingAsync(clusterName, node);
        } catch (Exception e) {
            DebugUtils.error(clusterName, node.getFullHost(),
                    "Ping dispatch failed for node " + node.getId(), e);
            evaluatePingOutcome(node, NodeStatus.OFFLINE);
            return;
        }
        if (response == null) {
            DebugUtils.error(clusterName, node.getFullHost(),
                    "Ping client returned null future for node " + node.getId());
            evaluatePingOutcome(node, NodeStatus.OFFLINE);
            return;
        }

        response.thenAccept(result -> {
            if (result == null) {
                evaluatePingOutcome(node, NodeStatus.OFFLINE);
                return;
            }
            evaluatePingOutcome(node, result.status());

            if (result.hasTelemetry() && eventManager != null) {
                eventManager.dispatch(new hexacloud.core.cluster.event.ClusterEvent.NodeTelemetryUpdated(node.getFullHost(), node.getId()));
            }
        }).exceptionally(ex -> {
            DebugUtils.error(clusterName, node.getFullHost(),
                    "Error handling ping result for node " + node.getId(), ex);
            try {
                evaluatePingOutcome(node, NodeStatus.OFFLINE);
            } catch (Exception evalError) {
                DebugUtils.error(clusterName, node.getFullHost(),
                        "Failed to record OFFLINE outcome for node " + node.getId(), evalError);
            }
            return null;
        });
    }
}
