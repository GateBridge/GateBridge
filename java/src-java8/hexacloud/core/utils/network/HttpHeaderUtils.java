package hexacloud.core.utils.network;

import hexacloud.core.server.filter.HttpRequest;

/**
 * Java 8-compatible stub for {@link hexacloud.core.utils.network.HttpHeaderUtils}.
 * <p>{@code java.net.http.HttpRequest.Builder} is only available since JDK 11.
 * This stub keeps the public API but performs no header injection on Java 8.</p>
 */
public class HttpHeaderUtils {

    /**
     * No-op on Java 8 (traceability headers require {@code java.net.http} which is
     * unavailable before JDK 11).
     */
    public static void injectTraceabilityHeaders(Object reqBuilder, HttpRequest r, boolean isSsl) {
        // Intentionally no-op on Java 8.
    }
}
