package hexacloud.infra.server;

import hexacloud.core.cluster.Cluster;
import hexacloud.core.model.ServerNode;
import hexacloud.core.server.PerformanceProfile;
import hexacloud.core.server.filter.HttpRequest;
import hexacloud.core.server.filter.HttpResponse;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.network.HttpClientPoolConfig;
import hexacloud.core.utils.network.HttpHeaderNames;
import hexacloud.core.utils.network.HttpProxyClient;
import hexacloud.core.utils.network.PooledHttpProxyClient;
import hexacloud.core.utils.network.ProxyResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ReverseProxyService {
    private static final int HTTP_LOCALHOST_PREFIX_LEN = "http://localhost:".length();

    private static final int HTTPS_LOCALHOST_PREFIX_LEN = "https://localhost:".length();

    private static final int STREAM_BUFFER_SIZE = 8192;

    private final HttpProxyClient proxyClient;

    private final HttpErrorHandler errorHandler;

    private volatile PerformanceProfile performanceProfile = PerformanceProfile.STANDARD;

    public ReverseProxyService(HttpProxyClient proxyClient, HttpErrorHandler errorHandler) {
        this.proxyClient = proxyClient != null ? proxyClient : new PooledHttpProxyClient();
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
            proxyClient.setMaxConnections(profile.getConnectionPoolSize());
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

        Map<String, List<String>> requestHeaders = req.getHeaders();
        Map<String, List<String>> headers = new LinkedHashMap<>(
                requestHeaders != null ? Math.max(16, requestHeaders.size() + 4) : 16);
        if (requestHeaders != null) {
            headers.putAll(requestHeaders);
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
        if (scheme == null || scheme.isBlank()) {
            scheme = "http";
        }
        appendHeader(headers, "X-Forwarded-Proto", scheme);

        try (InputStream bodyIn = req.getBody()) {
            ProxyResponse response = proxyClient.execute(targetUrl, req.getMethod(), headers, bodyIn, timeoutMs);

            long latencyMs = (System.nanoTime() - startNanos) / 1_000_000L;

            // Passive Telemetry extraction: write directly to the selected node
            // (fields are volatile and copied on status replacement) instead of
            // taking the cluster lock and allocating a NodeUpdateResult per request.
            Map<String, List<String>> upstreamHeaders = response.headers();
            ResponseHeaderScan scan = scanResponseHeaders(upstreamHeaders);
            Double cpuVal = firstParsed(scan.cpuPrimary, scan.cpuFallback);
            Double ramVal = firstParsed(scan.ramPrimary, scan.ramFallback);

            if (cpuVal != null) targetNode.setCpuUsage(cpuVal);
            if (ramVal != null) targetNode.setRamUsage(ramVal);
            targetNode.setLatencyMs((int) latencyMs);

            int statusCode = response.statusCode();
            boolean noBodyStatus = statusCode < 200 || statusCode == 204 || statusCode == 304;
            if (upstreamHeaders != null) {
                List<String> connectionValues = scan.connectionValues;
                for (Map.Entry<String, List<String>> entry : upstreamHeaders.entrySet()) {
                    String key = entry.getKey();
                    if (key == null || entry.getValue() == null) {
                        continue;
                    }
                    if (HttpHeaderNames.isHopByHop(key)
                            || HttpHeaderNames.isConnectionHeaderToken(key, connectionValues)) {
                        continue;
                    }
                    if ("content-length".equalsIgnoreCase(key) && (statusCode < 200 || statusCode == 204)) {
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
            try (InputStream bodyStream = in; OutputStream out = res.getOutputStream()) {
                if (out == null) {
                    return;
                }
                if (bodyStream instanceof PooledHttpProxyClient.PooledBodyStream) {
                    ((PooledHttpProxyClient.PooledBodyStream) bodyStream).transferTo(out, true);
                    out.flush();
                } else {
                    byte[] buffer = new byte[STREAM_BUFFER_SIZE];
                    int bytesRead;
                    while ((bytesRead = bodyStream.read(buffer)) != -1) {
                        if (bytesRead > 0) {
                            out.write(buffer, 0, bytesRead);
                            out.flush();
                        }
                    }
                    out.flush();
                }
            }
        } catch (Exception e) {
            DebugUtils.error("ReverseProxyService: Proxy request failed to " + targetUrl, e);
            errorHandler.handleException(res, e);
        }
    }

    private static final class ResponseHeaderScan {
        private String cpuPrimary;

        private String cpuFallback;

        private String ramPrimary;

        private String ramFallback;

        private List<String> connectionValues;
    }

    private ResponseHeaderScan scanResponseHeaders(Map<String, List<String>> headers) {
        ResponseHeaderScan scan = new ResponseHeaderScan();
        if (headers == null || headers.isEmpty()) {
            return scan;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values == null || values.isEmpty()) {
                continue;
            }
            String first = values.get(0);
            if ("X-Telemetry-CPU".equalsIgnoreCase(key)) {
                scan.cpuPrimary = first;
            } else if ("X-Node-CPU".equalsIgnoreCase(key)) {
                scan.cpuFallback = first;
            } else if ("X-Telemetry-RAM".equalsIgnoreCase(key)) {
                scan.ramPrimary = first;
            } else if ("X-Node-RAM".equalsIgnoreCase(key)) {
                scan.ramFallback = first;
            } else if ("Connection".equalsIgnoreCase(key)) {
                scan.connectionValues = values;
            }
        }
        return scan;
    }

    private static Double firstParsed(String primary, String fallback) {
        Double parsed = parsePercentDouble(primary);
        if (parsed != null) {
            return parsed;
        }
        return parsePercentDouble(fallback);
    }

    private void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Exception ignored) {}
        }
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
