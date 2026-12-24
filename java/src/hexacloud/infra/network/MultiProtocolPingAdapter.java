package hexacloud.infra.network;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;

import hexacloud.core.model.NodeStatus;
import hexacloud.core.model.ServerNode;
import hexacloud.core.model.PingResult;
import hexacloud.core.ports.PingClientPort;
import hexacloud.core.utils.common.DebugUtils;
import hexacloud.core.utils.concurrent.ThreadManager;
import hexacloud.core.config.ClusterConfig;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;

/**
 * Infrastructure adapter implementing PingClientPort to execute health-check pings
 * over multiple protocols (HTTP, WebSocket, TCP, UDP, gRPC).
 */
public class MultiProtocolPingAdapter implements PingClientPort {

    private volatile HttpClient client;

    private volatile ExecutorService executor;

    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.regex.Pattern> PATTERN_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public void close() {
        HttpClient currentClient;
        ExecutorService currentExecutor;
        synchronized (this) {
            currentClient = this.client;
            currentExecutor = this.executor;
            this.client = null;
            this.executor = null;
        }
        if (currentClient != null) {
            try {
                java.lang.reflect.Method closeMethod = currentClient.getClass().getMethod("close");
                closeMethod.invoke(currentClient);
            } catch (Throwable ignored) {
                // HttpClient.close() is only available on newer JDKs; shutdownNow below stops our executor.
            }
        }
        if (currentExecutor != null) {
            currentExecutor.shutdownNow();
        }
    }

    private ExecutorService executor() {
        ExecutorService current = executor;
        if (current == null) {
            synchronized (this) {
                current = executor;
                if (current == null) {
                    current = ThreadManager.newVirtualThreadPool();
                    executor = current;
                }
            }
        }
        return current;
    }

    private HttpClient client() {
        HttpClient current = client;
        if (current == null) {
            synchronized (this) {
                current = client;
                if (current == null) {
                    hexacloud.core.utils.network.HttpClientPoolConfig.prepareClient();
                    current = HttpClient.newBuilder()
                        .connectTimeout(ClusterConfig.HTTP_CONNECT_TIMEOUT)
                        .version(ClusterConfig.HTTP_VERSION.resolveHttpVersion(ClusterConfig.HTTP_VERSION))
                        .executor(executor())
                        .build();
                    client = current;
                }
            }
        }
        return current;
    }

    @Override
    public CompletableFuture<PingResult> fetchPingAsync(String clusterName, ServerNode node) {
        String uriStr = node.getFullHost();

        switch (node.pingProtocol()) {
            case NONE: {
                synchronized (node) {
                    setNode(node);
                }
                return CompletableFuture.completedFuture(new PingResult(node.status(), false));
            }
            case WEBSOCKET: {return fetchWsPingAsync(clusterName, node, uriStr);}
            case TCP: {return fetchTcpPingAsync(clusterName, node, uriStr);}
            case UDP: {return fetchUdpPingAsync(clusterName, node, uriStr);}
            case GRPC: {return fetchGrpcPingAsync(clusterName, node, uriStr);}
            default: {}
        };

        // Standard HTTP fallback
        String path = node.pingPath();
        if (path != null && !path.isEmpty()) {
            try {
                java.net.URI baseUri = java.net.URI.create(uriStr);
                if (!path.startsWith("/")) {
                    path = "/" + path;
                }
                String basePath = baseUri.getPath();
                if (basePath == null) basePath = "";
                if (basePath.endsWith("/")) {
                    basePath = basePath.substring(0, basePath.length() - 1);
                }
                String finalPath = basePath + path;
                java.net.URI finalUri = new java.net.URI(
                    baseUri.getScheme(),
                    baseUri.getUserInfo(),
                    baseUri.getHost(),
                    baseUri.getPort(),
                    finalPath,
                    baseUri.getQuery(),
                    baseUri.getFragment()
                );
                uriStr = finalUri.toString();
            } catch (java.net.URISyntaxException | IllegalArgumentException e) {
                if (!uriStr.endsWith("/") && !path.startsWith("/")) {
                    uriStr = uriStr + "/" + path;
                } else if (uriStr.endsWith("/") && path.startsWith("/")) {
                    uriStr = uriStr + path.substring(1);
                } else {
                    uriStr = uriStr + path;
                }
            }
        }

        final URI requestUri;
        try {
            requestUri = URI.create(uriStr);
        } catch (IllegalArgumentException e) {
            DebugUtils.error(clusterName, node.getFullHost(), "Invalid ping URI: " + uriStr, e);
            return CompletableFuture.completedFuture(new PingResult(NodeStatus.OFFLINE, false));
        }
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
            .uri(requestUri)
            .timeout(ClusterConfig.HTTP_REQUEST_TIMEOUT)
            .GET();

        if (node.pingHeaderName() != null && !node.pingHeaderName().trim().isEmpty() 
            && node.pingHeaderValue() != null) {
            reqBuilder.header(node.pingHeaderName().trim(), node.pingHeaderValue());
        }

        long startTime = System.nanoTime();
        return client().sendAsync(reqBuilder.build(), HttpResponse.BodyHandlers.ofString())
            .thenApply(res -> {
                synchronized (node) {
                    long latency = (System.nanoTime() - startTime) / 1_000_000L;
                    node.setLatencyMs((int) latency);
                    
                    if (res.statusCode() >= 200 && res.statusCode() < 300) {
                        String body = res.body();
                        String runtime = extractJsonField(body, "language");
                        boolean hasTelemetry = false;
                        if (runtime != null) {
                            node.setRuntime(runtime);
                            hasTelemetry = true;
                        }
                        
                        String cpuStr = extractJsonField(body, "cpu");
                        if (cpuStr != null) {
                            try {
                                node.setCpuUsage(Double.parseDouble(cpuStr));
                                hasTelemetry = true;
                            } catch (Exception e) {
                                DebugUtils.error(clusterName, node.getFullHost(), "Failed to parse CPU usage value from HTTP ping: " + cpuStr, e);
                            }
                        }
                        
                        String ramStr = extractJsonField(body, "ram");
                        if (ramStr != null) {
                            try {
                                node.setRamUsage(Double.parseDouble(ramStr));
                                hasTelemetry = true;
                            } catch (Exception e) {
                                DebugUtils.error(clusterName, node.getFullHost(), "Failed to parse RAM usage value from HTTP ping: " + ramStr, e);
                            }
                        }
                        return new PingResult(NodeStatus.ONLINE, hasTelemetry);
                    } else {
                        setNode(node);
                        return new PingResult(NodeStatus.UNSTABLE, false);
                    }
                }
            })
            .exceptionally(ex -> {
                synchronized (node) {
                    setNode(node);
                }
                DebugUtils.error(clusterName, node.getFullHost(), "Ping connection failed for host: " + node.getFullHost(), ex);
                return new PingResult(NodeStatus.OFFLINE, false);
            });
    }

    private CompletableFuture<PingResult> fetchWsPingAsync(String clusterName, ServerNode node, String uriStr) {
        // Nodes are commonly registered with an http(s):// host; WebSocket needs ws(s)://.
        if (uriStr != null) {
            if (uriStr.startsWith("http://")) {
                uriStr = "ws://" + uriStr.substring("http://".length());
            } else if (uriStr.startsWith("https://")) {
                uriStr = "wss://" + uriStr.substring("https://".length());
            }
        }
        final URI wsUri;
        try {
            wsUri = URI.create(uriStr);
        } catch (IllegalArgumentException e) {
            DebugUtils.error(clusterName, node.getFullHost(), "Invalid WebSocket ping URI: " + uriStr, e);
            return CompletableFuture.completedFuture(new PingResult(NodeStatus.OFFLINE, false));
        }
        long startTime = System.nanoTime();
        CompletableFuture<PingResult> future = new CompletableFuture<>();

        client().newWebSocketBuilder()
            .connectTimeout(ClusterConfig.HTTP_CONNECT_TIMEOUT)
            .buildAsync(wsUri, new WebSocket.Listener() {
                private final StringBuilder payload = new StringBuilder();

                @Override
                public void onOpen(WebSocket webSocket) {
                    long latency = (System.nanoTime() - startTime) / 1_000_000L;
                    synchronized (node) {
                        node.setLatencyMs((int) latency);
                    }
                    // Health is the successful WebSocket handshake; the text reply is optional telemetry.
                    future.complete(new PingResult(NodeStatus.ONLINE, false));
                    webSocket.sendText("ping", true);
                    webSocket.request(1);
                    // Do not keep the telemetry socket open when the node stays silent.
                    CompletableFuture.delayedExecutor(500, java.util.concurrent.TimeUnit.MILLISECONDS)
                        .execute(() -> webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "Goodbye")
                            .exceptionally(ex -> null));
                }

                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    payload.append(data);
                    if (last) {
                        synchronized (node) {
                            String body = payload.toString();
                            String runtime = extractJsonField(body, "language");
                            if (runtime != null) {
                                node.setRuntime(runtime);
                            }
                            String cpuStr = extractJsonField(body, "cpu");
                            if (cpuStr != null) {
                                try {
                                    node.setCpuUsage(Double.parseDouble(cpuStr));
                                } catch (Exception e) {
                                    DebugUtils.error(clusterName, node.getFullHost(), "Failed to parse CPU usage value from WS ping: " + cpuStr, e);
                                }
                            }
                            String ramStr = extractJsonField(body, "ram");
                            if (ramStr != null) {
                                try {
                                    node.setRamUsage(Double.parseDouble(ramStr));
                                } catch (Exception e) {
                                    DebugUtils.error(clusterName, node.getFullHost(), "Failed to parse RAM usage value from WS ping: " + ramStr, e);
                                }
                            }
                        }
                        webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "Goodbye").exceptionally(ex -> null);
                    } else {
                        webSocket.request(1);
                    }
                    return null;
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    if (future.isDone()) {
                        return;
                    }
                    synchronized (node) {
                        setNode(node);
                    }
                    DebugUtils.error(clusterName, node.getFullHost(), "WS connection failed for host: " + node.getFullHost(), error);
                    future.complete(new PingResult(NodeStatus.OFFLINE, false));
                }
            });

        return future.orTimeout(ClusterConfig.HTTP_REQUEST_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
            .exceptionally(ex -> {
                synchronized (node) {
                    setNode(node);
                }
                return new PingResult(NodeStatus.OFFLINE, false);
            });
    }

    private CompletableFuture<PingResult> fetchTcpPingAsync(String clusterName, ServerNode node, String uriStr) {
        return CompletableFuture.supplyAsync(() -> {
            long startTime = System.nanoTime();
            String hostPart = node.getHostWithoutProtocol();
            if (hostPart.contains("/")) {
                hostPart = hostPart.substring(0, hostPart.indexOf("/"));
            }
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress(hostPart, node.port()), (int) ClusterConfig.HTTP_CONNECT_TIMEOUT.toMillis());
                long latency = (System.nanoTime() - startTime) / 1_000_000L;
                setNode(node, (int) latency, "TCP");
                return new PingResult(NodeStatus.ONLINE, false);
            } catch (Exception e) {
                setNode(node);
                DebugUtils.error(clusterName, node.getFullHost(), "TCP connection failed for host: " + node.getFullHost(), e);
                return new PingResult(NodeStatus.OFFLINE, false);
            }
        }, executor());
    }

    /**
     * Request/response UDP health check: sends a payload (the node's pingPath text, or
     * {@code "ping"} when pingPath is empty or {@code "/"}) and marks the node ONLINE
     * only when a datagram reply arrives before the timeout.
     */
    private CompletableFuture<PingResult> fetchUdpPingAsync(String clusterName, ServerNode node, String uriStr) {
        return CompletableFuture.supplyAsync(() -> {
            long startTime = System.nanoTime();
            String hostPart = node.getHostWithoutProtocol();
            if (hostPart.contains("/")) {
                hostPart = hostPart.substring(0, hostPart.indexOf("/"));
            }
            try (java.net.DatagramSocket socket = new java.net.DatagramSocket()) {
                socket.setSoTimeout((int) ClusterConfig.HTTP_REQUEST_TIMEOUT.toMillis());
                java.net.InetAddress address = java.net.InetAddress.getByName(hostPart);
                String payload = node.pingPath();
                if (payload == null || payload.isEmpty() || "/".equals(payload)) {
                    payload = "ping";
                }
                byte[] requestBytes = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                java.net.DatagramPacket packet = new java.net.DatagramPacket(requestBytes, requestBytes.length, address, node.port());
                socket.send(packet);

                byte[] reply = new byte[512];
                java.net.DatagramPacket replyPacket = new java.net.DatagramPacket(reply, reply.length);
                socket.receive(replyPacket);

                long latency = (System.nanoTime() - startTime) / 1_000_000L;
                setNode(node, (int) latency, "UDP");
                return new PingResult(NodeStatus.ONLINE, false);
            } catch (Exception e) {
                setNode(node);
                DebugUtils.error(clusterName, node.getFullHost(), "UDP health check failed for host: " + node.getFullHost(), e);
                return new PingResult(NodeStatus.OFFLINE, false);
            }
        }, executor());
    }

    /**
     * Real gRPC health check using the standard {@code grpc.health.v1.Health/Check}
     * service. The service name is the node's pingPath without its leading slash
     * (empty or {@code "/"} checks overall server health). Plaintext by default;
     * https:// or grpcs:// nodes use TLS.
     */
    private CompletableFuture<PingResult> fetchGrpcPingAsync(String clusterName, ServerNode node, String uriStr) {
        return CompletableFuture.supplyAsync(() -> {
            long startTime = System.nanoTime();
            String hostPart = node.getHostWithoutProtocol();
            if (hostPart.contains("/")) {
                hostPart = hostPart.substring(0, hostPart.indexOf("/"));
            }
            String service = node.pingPath();
            if (service == null || service.isEmpty() || "/".equals(service)) {
                service = "";
            } else if (service.startsWith("/")) {
                service = service.substring(1);
            }
            long timeoutMs = ClusterConfig.HTTP_REQUEST_TIMEOUT.toMillis();
            ManagedChannel channel = null;
            try {
                ManagedChannelBuilder<?> builder = ManagedChannelBuilder.forAddress(hostPart, node.port());
                if (uriStr != null && (uriStr.startsWith("https://") || uriStr.startsWith("grpcs://"))) {
                    builder.useTransportSecurity();
                } else {
                    builder.usePlaintext();
                }
                channel = builder.build();
                HealthCheckResponse response = HealthGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .check(HealthCheckRequest.newBuilder().setService(service).build());
                long latency = (System.nanoTime() - startTime) / 1_000_000L;
                if (response.getStatus() == HealthCheckResponse.ServingStatus.SERVING) {
                    setNode(node, (int) latency, "gRPC");
                    return new PingResult(NodeStatus.ONLINE, false);
                }
                setNode(node);
                return new PingResult(NodeStatus.UNSTABLE, false);
            } catch (Exception e) {
                setNode(node);
                DebugUtils.error(clusterName, node.getFullHost(), "gRPC health check failed for host: " + node.getFullHost(), e);
                return new PingResult(NodeStatus.OFFLINE, false);
            } finally {
                if (channel != null) {
                    channel.shutdownNow();
                }
            }
        }, executor());
    }

    private String extractJsonField(String json, String field) {
        if (json == null) return null;
        java.util.regex.Pattern pattern = PATTERN_CACHE.computeIfAbsent(field, f -> 
            java.util.regex.Pattern.compile("\"" + f + "\"\\s*:\\s*(?:\"([^\"]*)\"|([\\d.]+)|(true|false|null))", java.util.regex.Pattern.CASE_INSENSITIVE)
        );
        java.util.regex.Matcher matcher = pattern.matcher(json);
        if (matcher.find()) {
            if (matcher.group(1) != null) return matcher.group(1);
            if (matcher.group(2) != null) return matcher.group(2);
            if (matcher.group(3) != null) return matcher.group(3);
        }
        return null;
    }

    private void setNode(ServerNode node) {
        synchronized (node) {
            setNode(node, 0, 0.0, 0.0);
        }
    }

    private void setNode(ServerNode node, int latency, String runtime) {
        synchronized (node) {
            setNode(node, latency, 0.0, 0.0, runtime);
        }
    }

    private void setNode(ServerNode node, int latency, double cpuUsage, double ramUsage) {
        synchronized (node) {
            node.setLatencyMs(latency);
            node.setCpuUsage(cpuUsage);
            node.setRamUsage(ramUsage);
        }
    }

    private void setNode(ServerNode node, int latency, double cpuUsage, double ramUsage, String runtime) {
        synchronized (node) {
            setNode(node, latency, cpuUsage, ramUsage);
            node.setRuntime(runtime);
        }
    }
}
