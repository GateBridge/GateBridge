package hexacloud.core.server.filter.builtin;

import hexacloud.core.server.filter.*;
import hexacloud.core.utils.common.DebugUtils;

import java.io.InputStream;
import java.io.PrintWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;

/**
 * ExternalAuthFilter — Java 8-compatible implementation.
 * <p>Delegates authentication to an external HTTP auth service, inspired by Nginx's
 * {@code auth_request} directive. Uses {@link HttpURLConnection} instead of
 * {@code java.net.http.HttpClient} (available only since JDK 11).</p>
 *
 * <p>For every incoming request, this filter calls the configured {@code authServiceUrl}
 * forwarding relevant headers (Authorization, X-Cluster-Token, X-Real-IP,
 * X-Forwarded-For, Cookie). The auth service must return:</p>
 * <ul>
 *   <li>2xx — authentication granted, request continues the filter chain.</li>
 *   <li>401/403 — authentication denied, gateway returns 401 to the client.</li>
 *   <li>Any other error / timeout — gateway returns 502 to the client.</li>
 * </ul>
 */
@Order(20)
public class ExternalAuthFilter implements HttpFilter {

    private static final int DEFAULT_TIMEOUT_MS = 3000;

    private final String authServiceUrl;
    private final int timeoutMs;

    /**
     * @param authServiceUrl Full URL of the auth endpoint (e.g., "http://auth:9000/verify").
     * @param timeoutMs      Request timeout in milliseconds.
     */
    public ExternalAuthFilter(String authServiceUrl, int timeoutMs) {
        this.authServiceUrl = authServiceUrl;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
    }

    public ExternalAuthFilter(String authServiceUrl) {
        this(authServiceUrl, DEFAULT_TIMEOUT_MS);
    }

    @Override
    public void doFilter(hexacloud.core.server.filter.HttpRequest request, hexacloud.core.server.filter.HttpResponse response, HttpFilterChain chain) throws Exception {
        URL url = new URL(authServiceUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        int statusCode;
        InputStream errorStream = null;
        try {
            int effectiveTimeout = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
            conn.setConnectTimeout(effectiveTimeout);
            conn.setReadTimeout(effectiveTimeout);
            conn.setRequestMethod("GET");
            conn.setDoInput(true);
            conn.setInstanceFollowRedirects(false);

            // Forward standard auth-related headers to the auth service
            forwardHeader(request, conn, "Authorization");
            forwardHeader(request, conn, "X-Cluster-Token");
            forwardHeader(request, conn, "X-Real-IP");
            forwardHeader(request, conn, "X-Forwarded-For");
            forwardHeader(request, conn, "Cookie");
            // Forward original request path so the auth service can apply path-based rules
            conn.addRequestProperty("X-Original-URI", request.getPath());

            try {
                statusCode = conn.getResponseCode();
            } catch (java.io.IOException e) {
                statusCode = -1;
                errorStream = conn.getErrorStream();
            }

            if (statusCode >= 200 && statusCode < 300) {
                // Auth granted
                chain.doFilter(request, response);
            } else if (statusCode == 401 || statusCode == 403) {
                response.setStatus(401);
                try (PrintWriter writer = response.getWriter()) {
                    writer.print("401 Unauthorized - Auth service denied access");
                }
            } else {
                DebugUtils.error("ExternalAuthFilter: unexpected auth service response: " + statusCode + " from " + authServiceUrl, null);
                response.setStatus(502);
                try (PrintWriter writer = response.getWriter()) {
                    writer.print("502 Bad Gateway - Unexpected auth service response");
                }
            }
        } catch (Exception ex) {
            DebugUtils.error("ExternalAuthFilter: auth service call failed for " + authServiceUrl, ex);
            response.setStatus(502);
            try (PrintWriter writer = response.getWriter()) {
                writer.print("502 Bad Gateway - Auth service unavailable");
            }
            return;
        } finally {
            if (errorStream != null) {
                try {
                    errorStream.close();
                } catch (Exception ignored) {}
            }
        }
    }

    private void forwardHeader(hexacloud.core.server.filter.HttpRequest request, HttpURLConnection conn, String headerName) {
        String value = request.getHeader(headerName);
        if (value != null && !value.isEmpty()) {
            conn.addRequestProperty(headerName, value);
        }
    }

    public String getAuthServiceUrl() {
        return authServiceUrl;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }
}
