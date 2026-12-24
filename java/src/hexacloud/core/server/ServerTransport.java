package hexacloud.core.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.server.connection.ConnectionRegistry;
import hexacloud.core.server.filter.HttpFilter;
import hexacloud.core.server.route.RouteRegistry;
import java.util.List;

public interface ServerTransport {
    void listen(int port, RouteRegistry registry, List<Cluster> clusters, List<HttpFilter> customFilters);

    void stop();

    boolean isRunning();

    default void setPerformanceProfile(PerformanceProfile profile) {}

    default void setConnectionRegistry(ConnectionRegistry registry) {}

    default void setIdleTimeout(int timeoutMs) {}
}
