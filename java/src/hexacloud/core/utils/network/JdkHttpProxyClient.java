package hexacloud.core.utils.network;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class JdkHttpProxyClient implements HttpProxyClient {

    private static final Set<String> HOP_BY_HOP_HEADERS = new HashSet<>(Arrays.asList(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "proxy-connection"));

    private final HttpClient client;
    private final java.util.concurrent.ExecutorService executor;

    public JdkHttpProxyClient() {
        HttpClientPoolConfig.prepareClient();
        this.executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(this.executor)
                .build();
    }

    @Override
    public void close() {
        try {
            client.shutdownNow();
        } catch (Exception ignored) {
        }
        executor.shutdownNow();
    }

    @Override
    public ProxyResponse execute(String targetUrl, String method, Map<String, List<String>> headers, InputStream body, int timeoutMs) throws Exception {
        long contentLength = -1;
        boolean hasTransferEncoding = false;
        String contentLengthValue = null;
        if (headers != null) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() == null) continue;
                if ("Content-Length".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    contentLengthValue = entry.getValue().get(0);
                } else if ("Transfer-Encoding".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null && !entry.getValue().isEmpty()) {
                    hasTransferEncoding = true;
                }
            }
        }
        if (contentLengthValue != null) {
            try {
                long parsed = Long.parseLong(contentLengthValue.trim());
                if (parsed >= 0) {
                    contentLength = parsed;
                }
            } catch (NumberFormatException ignored) {}
        }

        boolean hasBody = contentLength > 0 || hasTransferEncoding;
        if (!hasBody) {
            hasBody = "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "PATCH".equalsIgnoreCase(method);
        }

        HttpRequest.BodyPublisher publisher;
        if (hasBody && body != null) {
            if (contentLength == 0) {
                publisher = HttpRequest.BodyPublishers.noBody();
            } else if (contentLength > 0) {
                publisher = HttpRequest.BodyPublishers.fromPublisher(
                        HttpRequest.BodyPublishers.ofInputStream(() -> body), contentLength);
            } else {
                publisher = HttpRequest.BodyPublishers.ofInputStream(() -> body);
            }
        } else {
            publisher = HttpRequest.BodyPublishers.noBody();
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .method(method, publisher)
                .timeout(Duration.ofMillis(timeoutMs > 0 ? timeoutMs : 10000));

        if (headers != null) {
            Set<String> connectionTokens = connectionHeaderTokens(headers);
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
                String headerName = canonicalHeaderName(key);
                List<String> values = entry.getValue();
                StringBuilder joined = new StringBuilder();
                for (String value : values) {
                    if (value == null) continue;
                    if (joined.length() > 0) joined.append(", ");
                    joined.append(value);
                }
                if (joined.length() > 0) {
                    builder.header(headerName, joined.toString());
                }
            }
        }

        HttpResponse<InputStream> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        return new ProxyResponse(response.statusCode(), response.headers().map(), response.body());
    }

    private String canonicalHeaderName(String key) {
        if ("X-Forwarded-For".equalsIgnoreCase(key)) return "X-Forwarded-For";
        if ("X-Forwarded-Host".equalsIgnoreCase(key)) return "X-Forwarded-Host";
        if ("X-Forwarded-Proto".equalsIgnoreCase(key)) return "X-Forwarded-Proto";
        if ("Content-Type".equalsIgnoreCase(key)) return "Content-Type";
        return key;
    }

    private Set<String> connectionHeaderTokens(Map<String, List<String>> headers) {
        Set<String> tokens = new HashSet<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && "Connection".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                for (String value : entry.getValue()) {
                    if (value == null) continue;
                    addCommaSeparatedTokens(value, tokens);
                }
            }
        }
        return tokens;
    }

    private static void addCommaSeparatedTokens(String value, Set<String> tokens) {
        int len = value.length();
        int start = 0;
        for (int i = 0; i <= len; i++) {
            if (i == len || value.charAt(i) == ',') {
                int s = start;
                int e = i;
                while (s < e && value.charAt(s) <= ' ') s++;
                while (e > s && value.charAt(e - 1) <= ' ') e--;
                if (s < e) {
                    tokens.add(value.substring(s, e).toLowerCase(Locale.ROOT));
                }
                start = i + 1;
            }
        }
    }
}
