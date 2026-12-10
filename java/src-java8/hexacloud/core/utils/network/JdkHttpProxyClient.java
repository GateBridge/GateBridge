package hexacloud.core.utils.network;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;

/**
 * Java 8-compatible implementation of {@link HttpProxyClient}.
 * <p>Uses {@link HttpURLConnection} instead of {@code java.net.http.HttpClient}
 * (available only since JDK 11). Preserves the functional behavior of the
 * JDK 11+ implementation: headers, timeouts, response status, body stream
 * and error handling.</p>
 */
public class JdkHttpProxyClient implements HttpProxyClient {

    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;

    @Override
    public ProxyResponse execute(String targetUrl, String method, Map<String, List<String>> headers, InputStream body, int timeoutMs) throws Exception {
        boolean hasBody = false;
        if (headers != null) {
            List<String> contentLengths = headers.get("Content-Length");
            if (contentLengths == null || contentLengths.isEmpty()) {
                for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                    if ("Content-Length".equalsIgnoreCase(entry.getKey())) {
                        contentLengths = entry.getValue();
                        break;
                    }
                }
            }
            if (contentLengths != null && !contentLengths.isEmpty()) {
                try {
                    long len = Long.parseLong(contentLengths.get(0).trim());
                    hasBody = len > 0;
                } catch (Exception ignored) {}
            } else {
                List<String> transferEncodings = headers.get("Transfer-Encoding");
                if (transferEncodings == null || transferEncodings.isEmpty()) {
                    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                        if ("Transfer-Encoding".equalsIgnoreCase(entry.getKey())) {
                            transferEncodings = entry.getValue();
                            break;
                        }
                    }
                }
                if (transferEncodings != null && !transferEncodings.isEmpty()) {
                    hasBody = true;
                }
            }
        }
        if (!hasBody) {
            hasBody = "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method);
        }

        URL url = new URL(targetUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            int effectiveTimeout = timeoutMs > 0 ? timeoutMs : 10000;
            conn.setConnectTimeout(effectiveTimeout);
            conn.setReadTimeout(effectiveTimeout);
            conn.setRequestMethod(method);
            conn.setDoInput(true);
            conn.setDoOutput(hasBody && body != null);
            conn.setInstanceFollowRedirects(false);

            // Restricted headers are managed by the underlying connection; skip them.
            if (headers != null) {
                for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                    String key = entry.getKey();
                    if (key == null || key.equalsIgnoreCase("Host") || key.equalsIgnoreCase("Content-Length")
                            || key.equalsIgnoreCase("Connection") || key.equalsIgnoreCase("Upgrade")
                            || key.equalsIgnoreCase("Transfer-Encoding") || key.equalsIgnoreCase("Keep-Alive")
                            || key.equalsIgnoreCase("Proxy-Connection")) {
                        continue;
                    }
                    String normalizedKey = normalizeHeaderKey(key);
                    if (!entry.getValue().isEmpty()) {
                        conn.addRequestProperty(normalizedKey, String.join(", ", entry.getValue()));
                    }
                }
            }

            if (hasBody && body != null) {
                conn.setRequestProperty("Content-Type", "application/octet-stream");
                try (OutputStream out = conn.getOutputStream()) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = body.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                    out.flush();
                }
            }

            int statusCode;
            InputStream responseBody;
            try {
                statusCode = conn.getResponseCode();
                responseBody = conn.getInputStream();
            } catch (java.io.IOException e) {
                statusCode = -1;
                responseBody = conn.getErrorStream();
            }

            Map<String, List<String>> headerFields = conn.getHeaderFields();

            return new ProxyResponse(statusCode, headerFields, responseBody);
        } finally {
            if (body != null) {
                try {
                    body.close();
                } catch (Exception ignored) {}
            }
        }
    }

    private String normalizeHeaderKey(String key) {
        if ("X-Forwarded-For".equalsIgnoreCase(key)) return "X-Forwarded-For";
        if ("X-Forwarded-Host".equalsIgnoreCase(key)) return "X-Forwarded-Host";
        if ("X-Forwarded-Proto".equalsIgnoreCase(key)) return "X-Forwarded-Proto";
        if ("Content-Type".equalsIgnoreCase(key)) return "Content-Type";
        return key;
    }
}
