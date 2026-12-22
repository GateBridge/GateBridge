package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.server.filter.HttpRequest;
import hexacloud.core.server.filter.HttpResponse;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.concurrent.ThreadManager;
import hexacloud.core.utils.network.HttpClientPoolConfig;
import hexacloud.core.utils.network.HttpProxyClient;
import hexacloud.core.utils.network.JdkHttpProxyClient;
import hexacloud.core.utils.network.ProxyResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class ReverseProxyService {
    private static final int HTTP_LOCALHOST_PREFIX_LEN = "http://localhost:".length();
    private static final int HTTPS_LOCALHOST_PREFIX_LEN = "https://localhost:".length();
    private static final int DEFAULT_BODY_TIMEOUT_MS = 10000;
    private static final Set<String> HOP_BY_HOP_HEADERS = new HashSet<>(Arrays.asList(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "proxy-connection"));
    private static final ScheduledExecutorService BODY_WATCHDOG =
            ThreadManager.newScheduledThreadPool(1, "proxy-body-watchdog-");

    private static final int STREAM_BUFFER_SIZE = 8192;

    private final HttpProxyClient proxyClient;
    private final HttpErrorHandler errorHandler;
    private volatile PerformanceProfile performanceProfile = PerformanceProfile.STANDARD;

    public ReverseProxyService(HttpProxyClient proxyClient, HttpErrorHandler errorHandler) {
        this.proxyClient = proxyClient != null ? proxyClient : new JdkHttpProxyClient();
        this.errorHandler = errorHandler != null ? errorHandler : new DefaultHttpErrorHandler();
    }

    public void close() {
        try {
            proxyClient.close();
        } catch (Exception ignored) {
        }
    }

    public void setPerformanceProfile(PerformanceProfile profile) {
        if (profile != null) {
            this.performanceProfile = profile;
            HttpClientPoolConfig.applyProfile(profile);
        }
    }

    public void proxyRequest(HttpRequest req, HttpResponse res, Cluster targetCluster, String subpath, int timeoutMs) {
        proxyRequest(req, res, targetCluster, subpath, timeoutMs, false);
    }

    public void proxyRequest(HttpRequest req, HttpResponse res, Cluster targetCluster, String subpath, int timeoutMs, boolean matchedRouteRule) {
        if (!matchedRouteRule && targetCluster.getRoutingMode() == Cluster.RoutingMode.TELEMETRY_ONLY) {
            errorHandler.handleStatus(res, 403, "Forbidden - Load balancing is disabled for cluster: " + targetCluster.getClusterName());
            return;
        }

        ServerNode targetNode = targetCluster.selectNode();
        if (targetNode == null) {
            errorHandler.handleStatus(res, 503, "No active nodes in cluster: " + targetCluster.getClusterName());
            return;
        }

        long startNanos = System.nanoTime();

        String targetUrl = targetNode.getFullHost() + (subpath.startsWith("/") ? subpath : "/" + subpath);
        if (targetUrl.startsWith("http://localhost:")) {
            targetUrl = "http://127.0.0.1:" + targetUrl.substring(HTTP_LOCALHOST_PREFIX_LEN);
        } else if (targetUrl.startsWith("https://localhost:")) {
            targetUrl = "https://127.0.0.1:" + targetUrl.substring(HTTPS_LOCALHOST_PREFIX_LEN);
        }
        String query = req.getQuery();
        if (query != null && !query.isEmpty()) {
            targetUrl += "?" + query;
        }

        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (req.getHeaders() != null) {
            for (Map.Entry<String, List<String>> entry : req.getHeaders().entrySet()) {
                headers.put(entry.getKey(), entry.getValue());
            }
        }

        // Add traceability headers
        String clientIp = req.getClientIp();
        if (clientIp != null) {
            appendHeader(headers, "X-Forwarded-For", clientIp);
        }
        String host = req.getHeader("Host");
        if (host != null) {
            appendHeader(headers, "X-Forwarded-Host", host);
        }
        String scheme = req.getScheme();
        if (scheme == null || scheme.trim().isEmpty()) {
            scheme = "http";
        }
        appendHeader(headers, "X-Forwarded-Proto", scheme);

        try (InputStream bodyIn = req.getBody()) {
            ProxyResponse response = proxyClient.execute(targetUrl, req.getMethod(), headers, bodyIn, timeoutMs);

            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;

            // Passive Telemetry extraction: write directly to the selected node
            // (fields are volatile and copied on status replacement) instead of
            // taking the cluster lock and allocating a NodeUpdateResult per request.
            Double cpuVal = parseHeaderDouble(response.headers(), "X-Telemetry-CPU", "X-Node-CPU");
            Double ramVal = parseHeaderDouble(response.headers(), "X-Telemetry-RAM", "X-Node-RAM");

            if (cpuVal != null) targetNode.setCpuUsage(cpuVal);
            if (ramVal != null) targetNode.setRamUsage(ramVal);
            targetNode.setLatencyMs((int) latencyMs);

            int statusCode = response.statusCode();
            Map<String, List<String>> upstreamHeaders = response.headers();
            Set<String> connectionTokens = connectionHeaderTokens(upstreamHeaders);
            boolean noBodyStatus = statusCode < 200 || statusCode == 204 || statusCode == 304;
            if (upstreamHeaders != null) {
                for (Map.Entry<String, List<String>> entry : upstreamHeaders.entrySet()) {
                    String key = entry.getKey();
                    if (key == null || entry.getValue() == null) {
                        continue;
                    }
                    String lower = key.toLowerCase(Locale.ROOT);
                    if (HOP_BY_HOP_HEADERS.contains(lower) || connectionTokens.contains(lower)) {
                        continue;
                    }
                    if ("content-length".equals(lower) && (statusCode < 200 || statusCode == 204)) {
                        continue;
                    }
                    for (String val : entry.getValue()) {
                        if (val != null) {
                            res.addHeader(key, val);
                        }
                    }
                }
            }
            res.setStatus(statusCode);

            boolean headRequest = "HEAD".equalsIgnoreCase(req.getMethod());
            if (noBodyStatus || headRequest) {
                closeQuietly(response.bodyStream());
                return;
            }

            InputStream in = response.bodyStream();
            if (in == null) {
                return;
            }
            long bodyTimeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_BODY_TIMEOUT_MS;
            BodyIdleWatchdog watchdog = new BodyIdleWatchdog(in, bodyTimeoutMs);
            try (InputStream bodyStream = in; OutputStream out = res.getOutputStream()) {
                if (out == null) {
                    return;
                }
                byte[] buffer = new byte[STREAM_BUFFER_SIZE];
                try {
                    watchdog.start();
                    int bytesRead;
                    while ((bytesRead = bodyStream.read(buffer)) != -1) {
                        if (bytesRead > 0) {
                            out.write(buffer, 0, bytesRead);
                            out.flush();
                            watchdog.touch();
                        }
                    }
                    out.flush();
                } finally {
                    watchdog.cancel();
                }
            }
        } catch (Exception e) {
            DebugUtils.error("ReverseProxyService: Proxy request failed to " + targetUrl, e);
            errorHandler.handleException(res, e);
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
                    addCommaSeparatedTokens(value, tokens);
                }
            }
        }
        return tokens;
    }

    private static void addCommaSeparatedTokens(String value, Set<String> tokens) {
        if (value == null) {
            return;
        }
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

    private void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Exception ignored) {}
        }
    }

    private static final class BodyIdleWatchdog implements Runnable {
        private final InputStream stream;
        private final long timeoutNanos;
        private long lastActivityNanos;
        private boolean stopped;
        private ScheduledFuture<?> future;

        private BodyIdleWatchdog(InputStream stream, long timeoutMs) {
            this.stream = stream;
            this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeoutMs));
        }

        synchronized void start() {
            if (stopped) return;
            lastActivityNanos = System.nanoTime();
            scheduleLocked(timeoutNanos);
        }

        synchronized void touch() {
            lastActivityNanos = System.nanoTime();
        }

        synchronized void cancel() {
            stopped = true;
            if (future != null) {
                future.cancel(false);
            }
        }

        @Override
        public void run() {
            boolean timedOut = false;
            synchronized (this) {
                if (stopped) return;
                long elapsed = System.nanoTime() - lastActivityNanos;
                if (elapsed >= timeoutNanos) {
                    stopped = true;
                    timedOut = true;
                } else {
                    scheduleLocked(timeoutNanos - elapsed);
                }
            }
            if (timedOut) {
                try {
                    stream.close();
                } catch (IOException ignored) {}
            }
        }

        private void scheduleLocked(long delayNanos) {
            future = BODY_WATCHDOG.schedule(this, Math.max(1L, delayNanos), TimeUnit.NANOSECONDS);
        }
    }

    /**
     * Extracts a telemetry double from response headers. Missing headers are a
     * normal case (backends without telemetry instrumentation) and never log.
     */
    private Double parseHeaderDouble(Map<String, List<String>> headers, String primaryName, String fallbackName) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        String primaryValue = null;
        String fallbackValue = null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            List<String> vals = entry.getValue();
            if (vals == null || vals.isEmpty()) {
                continue;
            }
            if (primaryName.equalsIgnoreCase(key)) {
                primaryValue = vals.get(0);
            } else if (fallbackName.equalsIgnoreCase(key)) {
                fallbackValue = vals.get(0);
            }
        }
        Double parsed = parsePercentDouble(primaryValue);
        if (parsed != null) {
            return parsed;
        }
        return parsePercentDouble(fallbackValue);
    }

    private static Double parsePercentDouble(String raw) {
        if (raw == null) {
            return null;
        }
        int start = 0;
        int end = raw.length();
        while (start < end && raw.charAt(start) <= ' ') start++;
        while (end > start && raw.charAt(end - 1) <= ' ') end--;
        if (start >= end) {
            return null;
        }
        StringBuilder cleaned = null;
        for (int i = start; i < end; i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (cleaned == null) {
                    cleaned = new StringBuilder(end - start);
                    cleaned.append(raw, start, i);
                }
            } else if (cleaned != null) {
                cleaned.append(c);
            }
        }
        String value = cleaned != null ? cleaned.toString() : raw.substring(start, end);
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void appendHeader(Map<String, List<String>> headers, String key, String value) {
        if (value == null) return;
        String matchedKey = null;
        List<String> existingList = null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) {
                matchedKey = entry.getKey();
                existingList = entry.getValue();
                break;
            }
        }
        if (matchedKey != null) {
            List<String> newList = new ArrayList<>(existingList != null ? existingList : Collections.<String>emptyList());
            newList.add(value);
            headers.put(matchedKey, newList);
        } else {
            headers.put(key, new ArrayList<>(Collections.singletonList(value)));
        }
    }
}
