package hexacloud.infra.benchmark.protocol;

import hexacloud.infra.benchmark.MetricsCollector;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Java 8-compatible stub for {@link hexacloud.infra.benchmark.protocol.WsBenchmarkClient}.
 * <p>WebSocket support ({@code java.net.http.WebSocket}) is only available since JDK 11.
 * This stub keeps the public API but reports every request as failed.</p>
 */
public class WsBenchmarkClient {

    private final MetricsCollector metricsCollector;
    private final int timeoutMs;

    public WsBenchmarkClient(MetricsCollector metricsCollector) {
        this(metricsCollector, Duration.ofSeconds(5));
    }

    public WsBenchmarkClient(MetricsCollector metricsCollector, Duration timeout) {
        this(metricsCollector, (int) timeout.toMillis());
    }

    public WsBenchmarkClient(MetricsCollector metricsCollector, int timeoutMs) {
        this.metricsCollector = metricsCollector;
        this.timeoutMs = timeoutMs;
    }

    public void executeRequest(String targetUrl) {
        sendRequest(targetUrl);
    }

    public void sendRequest(String targetUrl) {
        sendRequest(targetUrl, null);
    }

    public void sendRequest(String targetUrl, AtomicBoolean running) {
        long startTime = System.currentTimeMillis();
        long latencyMs = System.currentTimeMillis() - startTime;
        metricsCollector.recordRequest(latencyMs, false);
    }

    public void runClientLoop(String targetUrl, AtomicBoolean running) {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            sendRequest(targetUrl, running);
        }
    }

    public static String normalizeWsUrl(String targetUrl) {
        if (targetUrl == null || targetUrl.trim().isEmpty()) return "ws://127.0.0.1:8080";
        if (targetUrl.startsWith("http://")) {
            return "ws://" + targetUrl.substring(7);
        } else if (targetUrl.startsWith("https://")) {
            return "wss://" + targetUrl.substring(8);
        } else if (!targetUrl.startsWith("ws://") && !targetUrl.startsWith("wss://")) {
            return "ws://" + targetUrl;
        }
        return targetUrl;
    }
}
