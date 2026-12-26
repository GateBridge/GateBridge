package hexacloud.core.server;

/**
 * Technical Performance and Resource Optimization Profiles for GateBridge Gateway & Reverse Proxy.
 * Encapsulates HTTP connection pool limits, active request backpressure concurrency caps,
 * bounded byte buffer pool capacity and transport limits.
 */
public enum PerformanceProfile {

    /**
     * Standard Baseline Profile (Default).
     *
     * <p>Technical parameters:</p>
     * <ul>
     *   <li>Upstream TCP connection pool: 50 sockets</li>
     *   <li>Active request concurrency cap: disabled (0 = unlimited)</li>
     *   <li>Max bounded byte buffer cache: 16 buffers</li>
     *   <li>Max connections per non-HTTP transport: 1,024</li>
     * </ul>
     *
     * Target environment: local development, debugging, lightweight services.
     */
    STANDARD(50, 0, 16, 1024, 5000, 32 * 1024, 60000, 60000),

    /**
     * Balanced Profile for gateway-only 1 GiB containers (512 MiB heap).
     *
     * <p>Technical parameters:</p>
     * <ul>
     *   <li>Upstream TCP connection pool: 500 persistent HTTP/1.1 keep-alive sockets</li>
     *   <li>Active request concurrency cap: 2,500 in-flight requests (HTTP 503 shed)</li>
     *   <li>Max bounded byte buffer cache: 64 buffers</li>
     *   <li>Max connections per non-HTTP transport: 2,500</li>
     * </ul>
     *
     * <p>Measured (2026-12-24 same-host comparisons and saturation sweep, 3 P-cores,
     * 256 B payload, 256 connections, {@code -Xms256m -Xmx512m}): 29,527 RPS at
     * 30,000 offered with p50 1.06 ms and p99 2.14 ms (2.12 ms in the optimized-proxy
     * run); 98,405 RPS at 100,000 offered with p50 1.42 ms and p99 3.40 ms; 117,060 RPS
     * at 120,000 offered with p99 13.36 ms. In the same harness, p99 is within
     * 0.7 ms of nginx through 100,000 offered (lower at 5k, 30k-60k and 100k) and
     * well below Spring Cloud Gateway at every rate.
     * Peak RSS is 374-381 MiB (cgroup peak ~359 MiB), down from 647-667 MiB before the
     * 2026-12-24 proxy optimizations, with 0 Full GCs. The saturation sweep sustained
     * ~116k RPS at 120,000 offered and ~145k RPS at 150,000 offered (p99 33.95 ms), then
     * degraded at 180,000 (168k RPS, p99 75.39 ms) and collapsed at 200,000 (p50
     * 349.70 ms). About 600 MiB of a 1 GiB container remains for the OS and other
     * processes; deploy this profile as a gateway-only workload for latency-sensitive
     * traffic. See {@code docs/benchmarks/2026-12-24-competitive-comparison.md}.</p>
     */
    BALANCED_1GB(500, 2500, 64, 2500, 5000, 64 * 1024, 60000, 60000),

    /**
     * Resilient high-concurrency profile with aggressive load-shedding protection.
     *
     * <p>Technical parameters:</p>
     * <ul>
     *   <li>Upstream TCP connection pool: 500 persistent HTTP/1.1 keep-alive sockets</li>
     *   <li>Active request concurrency cap: 1,500 in-flight requests (HTTP 503 shed)</li>
     *   <li>Max bounded byte buffer cache: 32 buffers</li>
     *   <li>Max connections per non-HTTP transport: 1,500</li>
     * </ul>
     *
     * Target environment: public APIs exposed to unexpected load surges.
     */
    RESILIENT(500, 1500, 32, 1500, 5000, 32 * 1024, 60000, 60000),

    /**
     * Unthrottled maximum performance profile for high-memory dedicated servers.
     *
     * <p>Technical parameters:</p>
     * <ul>
     *   <li>Upstream TCP connection pool: 1,000 persistent HTTP/1.1 keep-alive sockets</li>
     *   <li>Active request concurrency cap: disabled (0 = unlimited)</li>
     *   <li>Max bounded byte buffer cache: 256 buffers</li>
     *   <li>Max connections per non-HTTP transport: 10,000</li>
     * </ul>
     *
     * Target environment: dedicated hosts with at least 2 GiB available to the gateway.
     */
    MAX_PERFORMANCE(1000, 0, 256, 10000, 5000, 128 * 1024, 60000, 60000);

    private final int connectionPoolSize;
    private final int activeRequestsCap;
    private final int maxBufferPoolSize;
    private final int maxConnections;
    private final int requestParseTimeoutMs;
    private final int maxHeaderSize;
    private final int noRequestTimeoutMs;
    private final int idleTimeoutMs;

    PerformanceProfile(int connectionPoolSize, int activeRequestsCap, int maxBufferPoolSize,
                       int maxConnections, int requestParseTimeoutMs, int maxHeaderSize,
                       int noRequestTimeoutMs, int idleTimeoutMs) {
        this.connectionPoolSize = connectionPoolSize;
        this.activeRequestsCap = activeRequestsCap;
        this.maxBufferPoolSize = maxBufferPoolSize;
        this.maxConnections = maxConnections;
        this.requestParseTimeoutMs = requestParseTimeoutMs;
        this.maxHeaderSize = maxHeaderSize;
        this.noRequestTimeoutMs = noRequestTimeoutMs;
        this.idleTimeoutMs = idleTimeoutMs;
    }

    public int getConnectionPoolSize() {
        return connectionPoolSize;
    }

    public int getActiveRequestsCap() {
        return activeRequestsCap;
    }

    public int getMaxBufferPoolSize() {
        return maxBufferPoolSize;
    }

    /**
     * Maximum concurrent client connections accepted per non-HTTP transport
     * (TCP proxy, Telnet, WebSocket). {@code 0} means unlimited. Individual
     * transports can override this with their {@code gatebridge.*.max.connections}
     * property.
     */
    public int getMaxConnections() {
        return maxConnections;
    }

    /**
     * Undertow HTTP request-parse timeout in milliseconds.
     */
    public int getRequestParseTimeoutMs() {
        return requestParseTimeoutMs;
    }

    /**
     * Undertow maximum HTTP request header block size in bytes.
     */
    public int getMaxHeaderSize() {
        return maxHeaderSize;
    }

    /**
     * Undertow idle keep-alive timeout (no request in progress) in milliseconds.
     */
    public int getNoRequestTimeoutMs() {
        return noRequestTimeoutMs;
    }

    /**
     * Undertow socket idle timeout in milliseconds. Zero disables the timeout.
     */
    public int getIdleTimeoutMs() {
        return idleTimeoutMs;
    }
}
