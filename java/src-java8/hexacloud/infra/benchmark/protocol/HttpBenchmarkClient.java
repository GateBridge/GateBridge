package hexacloud.infra.benchmark.protocol;

import hexacloud.infra.benchmark.MetricsCollector;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Java 8-compatible stub for {@link hexacloud.infra.benchmark.protocol.HttpBenchmarkClient}.
 * <p>Uses {@link java.net.HttpURLConnection} instead of {@code java.net.http.HttpClient}
 * (which is only available since JDK 11).</p>
 */
public class HttpBenchmarkClient {

    private final MetricsCollector metricsCollector;
    private final int timeoutMs;
    private final String authToken;

    public HttpBenchmarkClient(MetricsCollector metricsCollector) {
        this(metricsCollector, Duration.ofSeconds(5));
    }

    public HttpBenchmarkClient(MetricsCollector metricsCollector, Duration timeout) {
        this(metricsCollector, (int) timeout.toMillis(), null);
    }

    public HttpBenchmarkClient(MetricsCollector metricsCollector, String authToken) {
        this(metricsCollector, Duration.ofSeconds(5), authToken);
    }

    public HttpBenchmarkClient(MetricsCollector metricsCollector, int timeoutMs, String authToken) {
        this.metricsCollector = metricsCollector;
        this.timeoutMs = timeoutMs;
        this.authToken = authToken;
    }

    public void executeRequest(String targetUrl) {
        sendRequest(targetUrl);
    }

    public void sendRequest(String targetUrl) {
        sendRequest(targetUrl, null);
    }

    public void sendRequest(String targetUrl, AtomicBoolean running) {
        long startTime = System.currentTimeMillis();
        int statusCode = -1;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(targetUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestMethod("GET");
            conn.setDoInput(true);

            // Extract token if present in target URL query string
            if (targetUrl.contains("token=")) {
                String token = targetUrl.substring(targetUrl.indexOf("token=") + 6);
                if (token.contains("&")) {
                    token = token.substring(0, token.indexOf("&"));
                }
                conn.setRequestProperty("X-Cluster-Token", token);
            }

            // Apply configured auth token (e.g. watashi_secretKey for requireToken)
            if (authToken != null && !authToken.isEmpty()) {
                conn.setRequestProperty("X-Cluster-Token", authToken);
            }

            statusCode = conn.getResponseCode();
        } catch (Exception e) {
            statusCode = -1;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {}
            }
            long latencyMs = System.currentTimeMillis() - startTime;
            if (statusCode > 0 || ((running == null || running.get()) && !Thread.currentThread().isInterrupted())) {
                if (statusCode > 0) {
                    metricsCollector.recordRequest(latencyMs, statusCode);
                } else {
                    metricsCollector.recordRequest(latencyMs, false);
                }
            }
        }
    }

    public void runClientLoop(String targetUrl, AtomicBoolean running) {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            sendRequest(targetUrl, running);
        }
    }
}
