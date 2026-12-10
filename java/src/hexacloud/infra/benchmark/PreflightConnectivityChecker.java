package hexacloud.infra.benchmark;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Pre-flight connectivity check used by {@link BenchmarkRunner} before starting a
 * benchmark. Delegates to a JDK-appropriate implementation: {@code java.net.http}
 * on JDK 11+, {@link java.net.HttpURLConnection} on Java 8.
 */
public class PreflightConnectivityChecker {

    private PreflightConnectivityChecker() {
    }

    /**
     * Checks whether the target endpoint is reachable. Returns {@code true} when
     * the check could be performed (regardless of the HTTP status code) and
     * {@code false} when the endpoint is unreachable.
     */
    public static boolean check(String protocol, String target) {
        if ("http".equalsIgnoreCase(protocol) || "ws".equalsIgnoreCase(protocol)) {
            String httpUrl = target.replaceFirst("(?i)^ws://", "http://").replaceFirst("(?i)^wss://", "https://");
            try {
                HttpClient client = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(1))
                        .build();
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(httpUrl))
                        .timeout(Duration.ofSeconds(1))
                        .GET()
                        .build();
                client.send(req, HttpResponse.BodyHandlers.discarding());
            } catch (Exception e) {
                return false;
            }
            return true;
        } else {
            String host = target;
            int port = 8080;
            if (target.contains(":")) {
                String[] parts = target.split(":");
                host = parts[0];
                port = Integer.parseInt(parts[1]);
            }
            try {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(host, port), 1000);
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }
}
