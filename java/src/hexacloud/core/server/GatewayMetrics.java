package hexacloud.core.server;

import java.util.concurrent.atomic.LongAdder;

/**
 * Lightweight process-wide counters exposed on the management listener
 * ({@code GET /metrics}, Prometheus text exposition format).
 */
public final class GatewayMetrics {

    private static final LongAdder REQUESTS = new LongAdder();

    private static final LongAdder ACTIVE = new LongAdder();

    private static final LongAdder ERRORS = new LongAdder();

    private static volatile boolean ready = false;

    private GatewayMetrics() {
    }

    public static void requestStarted() {
        REQUESTS.increment();
        ACTIVE.increment();
    }

    public static void requestFinished() {
        ACTIVE.decrement();
    }

    public static void requestErrored() {
        ERRORS.increment();
    }

    public static void setReady(boolean value) {
        ready = value;
    }

    public static boolean isReady() {
        return ready;
    }

    public static long requestsTotal() {
        return REQUESTS.sum();
    }

    public static long activeRequests() {
        return ACTIVE.sum();
    }

    public static long errorsTotal() {
        return ERRORS.sum();
    }

    public static String renderPrometheus() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("# HELP gatebridge_ready Whether the HTTP data listener is accepting traffic (1 = ready).\n");
        sb.append("# TYPE gatebridge_ready gauge\n");
        sb.append("gatebridge_ready ").append(ready ? 1 : 0).append('\n');
        sb.append("# HELP gatebridge_http_requests_total Total HTTP requests received by the data listener.\n");
        sb.append("# TYPE gatebridge_http_requests_total counter\n");
        sb.append("gatebridge_http_requests_total ").append(requestsTotal()).append('\n');
        sb.append("# HELP gatebridge_http_requests_active In-flight HTTP requests.\n");
        sb.append("# TYPE gatebridge_http_requests_active gauge\n");
        sb.append("gatebridge_http_requests_active ").append(activeRequests()).append('\n');
        sb.append("# HELP gatebridge_http_errors_total HTTP requests that ended in an internal error.\n");
        sb.append("# TYPE gatebridge_http_errors_total counter\n");
        sb.append("gatebridge_http_errors_total ").append(errorsTotal()).append('\n');
        return sb.toString();
    }
}
