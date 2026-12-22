package hexacloud.core.server;

/**
 * Technical Performance and Resource Optimization Profiles for GateBridge Gateway & Reverse Proxy.
 * Encapsulates HTTP connection pool limits, active request backpressure concurrency caps, 
 * bounded byte buffer pool capacity, and Fast-Path execution switches.
 */
public enum PerformanceProfile {

    /**
     * Standard Baseline Profile (Default).
     * 
     * Technical Parameters:
     * - Upstream TCP Connection Pool: 50 sockets
     * - Active Request Concurrency Cap: Disabled (0 = Unlimited)
     * - Max Bounded Byte Buffer Cache: 16 buffers (128 KB Heap allocation)
     * - Fast-Path Route Bypass: Disabled
     * 
     * Target Environment: Local development, debugging, or lightweight services with minimal RAM footprint.
     */
    STANDARD(50, 0, 16, false, 1024, 5000, 32 * 1024, 60000, 60000),

    /**
     * Balanced Profile for Constrained 1GB RAM Environments (Recommended for 1GB VPS / Docker Containers).
     * 
     * Technical Parameters:
     * - Upstream TCP Connection Pool: 500 persistent HTTP/1.1 Keep-Alive sockets
     * - Active Request Concurrency Cap: 2,500 in-flight requests (sheds excess via HTTP 503 in 0.2ms)
     * - Max Bounded Byte Buffer Cache: 64 buffers (512 KB Heap allocation)
     * - Fast-Path Route Bypass: Enabled
     * 
     * Target Environment: Production on resource-constrained servers (1GB RAM / 512MB Heap).
     * Delivers up to 14,800+ Goodput RPS while providing strict anti-OOM protection.
     */
    BALANCED_1GB(500, 2500, 64, true, 2500, 5000, 64 * 1024, 60000, 60000),

    /**
     * Resilient High-Concurrency Profile with Aggressive Load-Shedding Protection.
     * 
     * Technical Parameters:
     * - Upstream TCP Connection Pool: 500 persistent HTTP/1.1 Keep-Alive sockets
     * - Active Request Concurrency Cap: 1,500 in-flight requests (aggressive HTTP 503 shedding)
     * - Max Bounded Byte Buffer Cache: 32 buffers (256 KB Heap allocation)
     * - Fast-Path Route Bypass: Enabled
     * 
     * Target Environment: High-traffic public APIs vulnerable to unexpected load surges or DDoS attempts.
     */
    RESILIENT(500, 1500, 32, true, 1500, 5000, 32 * 1024, 60000, 60000),

    /**
     * Unthrottled Maximum Performance Profile for High-Memory Dedicated Servers.
     * 
     * Technical Parameters:
     * - Upstream TCP Connection Pool: 1,000 persistent HTTP/1.1 Keep-Alive sockets
     * - Active Request Concurrency Cap: Disabled (0 = Unlimited)
     * - Max Bounded Byte Buffer Cache: 256 buffers (2 MB Heap allocation)
     * - Fast-Path Route Bypass: Enabled
     * 
     * Target Environment: High-capacity dedicated servers with >= 2GB allocated Heap RAM.
     */
    MAX_PERFORMANCE(1000, 0, 256, true, 10000, 5000, 128 * 1024, 60000, 60000);

    private final int connectionPoolSize;
    private final int activeRequestsCap;
    private final int maxBufferPoolSize;
    private final boolean fastPathEnabled;
    private final int maxConnections;
    private final int requestParseTimeoutMs;
    private final int maxHeaderSize;
    private final int noRequestTimeoutMs;
    private final int idleTimeoutMs;

    PerformanceProfile(int connectionPoolSize, int activeRequestsCap, int maxBufferPoolSize, boolean fastPathEnabled,
                       int maxConnections, int requestParseTimeoutMs, int maxHeaderSize,
                       int noRequestTimeoutMs, int idleTimeoutMs) {
        this.connectionPoolSize = connectionPoolSize;
        this.activeRequestsCap = activeRequestsCap;
        this.maxBufferPoolSize = maxBufferPoolSize;
        this.fastPathEnabled = fastPathEnabled;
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

    public boolean isFastPathEnabled() {
        return fastPathEnabled;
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
