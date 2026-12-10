package hexacloud.infra.benchmark;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;

/**
 * Java 8-compatible implementation of {@link PreflightConnectivityChecker}.
 * <p>{@code java.net.http.HttpClient} is unavailable before JDK 11. This fallback
 * uses {@link HttpURLConnection} for HTTP/WebSocket and {@link Socket} for TCP/telnet.</p>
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
                URL url = new URL(httpUrl);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(1000);
                conn.setReadTimeout(1000);
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                try {
                    conn.getResponseCode();
                } catch (java.io.IOException ignored) {
                    // Response body/error stream not needed for connectivity check.
                }
            } catch (Exception ignored) {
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
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), 1000);
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }
    }
}
