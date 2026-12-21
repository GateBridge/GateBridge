package hexacloud.core.utils.network;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Java 8-compatible implementation of {@link HttpProxyClient}.
 * <p>Uses {@link HttpURLConnection} instead of {@code java.net.http.HttpClient}
 * (available only since JDK 11). Preserves the functional behavior of the
 * JDK 11+ implementation: headers, timeouts, response status, body stream
 * and error handling.</p>
 */
public class JdkHttpProxyClient implements HttpProxyClient {

    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
    private static final Set<String> HOP_BY_HOP_HEADERS = new HashSet<>(Arrays.asList(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "proxy-connection"));

    @Override
    public ProxyResponse execute(String targetUrl, String method, Map<String, List<String>> headers, InputStream body, int timeoutMs) throws Exception {
        long contentLength = -1;
        boolean hasTransferEncoding = false;
        String contentType = null;
        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                String key = entry.getKey();
                if (key == null || entry.getValue() == null || entry.getValue().isEmpty()) {
                    continue;
                }
                if ("Content-Length".equalsIgnoreCase(key)) {
                    try {
                        long parsed = Long.parseLong(entry.getValue().get(0).trim());
                        if (parsed >= 0) {
                            contentLength = parsed;
                        }
                    } catch (Exception ignored) {
                    }
                } else if ("Transfer-Encoding".equalsIgnoreCase(key)) {
                    hasTransferEncoding = true;
                } else if ("Content-Type".equalsIgnoreCase(key)) {
                    contentType = entry.getValue().get(0);
                }
            }
        }
        boolean hasBody = contentLength > 0 || hasTransferEncoding;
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

            if (hasBody && body != null) {
                if (contentLength > 0) {
                    conn.setFixedLengthStreamingMode(contentLength);
                } else if (contentLength < 0) {
                    conn.setChunkedStreamingMode(0);
                }
            }

            Set<String> connectionTokens = connectionHeaderTokens(headers);
            // Restricted headers are managed by the underlying connection; skip them.
            if (headers != null) {
                for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                    String key = entry.getKey();
                    if (key == null || entry.getValue() == null || entry.getValue().isEmpty()) {
                        continue;
                    }
                    String lower = key.toLowerCase(Locale.ROOT);
                    if ("host".equals(lower) || "content-length".equals(lower) || "expect".equals(lower)
                            || HOP_BY_HOP_HEADERS.contains(lower) || connectionTokens.contains(lower)) {
                        continue;
                    }
                    String normalizedKey = normalizeHeaderKey(key);
                    conn.addRequestProperty(normalizedKey, String.join(", ", entry.getValue()));
                }
            }

            if (hasBody && body != null) {
                if (contentType == null || contentType.trim().isEmpty()) {
                    contentType = "application/octet-stream";
                }
                conn.setRequestProperty("Content-Type", contentType);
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

    private Set<String> connectionHeaderTokens(Map<String, List<String>> headers) {
        Set<String> tokens = new HashSet<>();
        if (headers == null) {
            return tokens;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && "Connection".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                for (String value : entry.getValue()) {
                    if (value == null) continue;
                    for (String token : value.split(",")) {
                        String trimmed = token.trim().toLowerCase(Locale.ROOT);
                        if (!trimmed.isEmpty()) {
                            tokens.add(trimmed);
                        }
                    }
                }
            }
        }
        return tokens;
    }

    private String normalizeHeaderKey(String key) {
        if ("X-Forwarded-For".equalsIgnoreCase(key)) return "X-Forwarded-For";
        if ("X-Forwarded-Host".equalsIgnoreCase(key)) return "X-Forwarded-Host";
        if ("X-Forwarded-Proto".equalsIgnoreCase(key)) return "X-Forwarded-Proto";
        if ("Content-Type".equalsIgnoreCase(key)) return "Content-Type";
        return key;
    }
}
