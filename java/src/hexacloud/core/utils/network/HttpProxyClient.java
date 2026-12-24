package hexacloud.core.utils.network;

import java.io.InputStream;
import java.util.Map;
import java.util.List;

public interface HttpProxyClient {
    ProxyResponse execute(String targetUrl, String method, Map<String, List<String>> headers, InputStream body, int timeoutMs) throws Exception;

    /**
     * Releases any resources held by this client (executors, pooled connections).
     */
    default void close() {
    }

    /**
     * Adjusts the maximum number of idle upstream connections kept by the client.
     * Implementations without an internal pool may ignore this call.
     */
    default void setMaxConnections(int maxConnections) {
    }
}
