package hexacloud.core.model;

/**
 * Represents a registered service node inside a cluster.
 * Contains connection coordinates, status metadata, health-check configurations,
 * and routing protocol declaration.
 */
public class ServerNode {
    private final String id;

    private final String name;

    private final String host;

    private final String hostWithoutProtocol;

    private final int port;

    private final NodeStatus status;

    private final boolean isExternal;

    private final PingProtocol pingProtocol;

    private final String pingPath;

    private final String pingHeaderName;

    private final String pingHeaderValue;

    private final boolean isDynamic;

    private final boolean telemetryOnly;

    private final RoutingProtocol routingProtocol;

    private final int consecutiveFailures;

    private final int consecutiveSuccesses;

    private volatile int latencyMs = 0;

    private volatile double cpuUsage = 0.0;

    private volatile double ramUsage = 0.0;

    private volatile String runtime = "";

    /**
     * Primary constructor including consecutive failure/success tracking counters.
     */
    public ServerNode(String name, String host, int port, NodeStatus status, boolean isExternal,
                      PingProtocol pingProtocol, String pingPath, String pingHeaderName, String pingHeaderValue,
                      boolean isDynamic, boolean telemetryOnly, RoutingProtocol routingProtocol,
                      int consecutiveFailures, int consecutiveSuccesses) {
        this.name = name != null && !name.isEmpty() ? name : (host + ":" + port);
        this.host = host;
        this.hostWithoutProtocol = normalizeHost(host);
        this.port = port;
        this.status = status;
        this.isExternal = isExternal;
        this.pingProtocol = pingProtocol != null ? pingProtocol : PingProtocol.HTTP;
        this.pingPath = pingPath != null ? pingPath : "/";
        this.pingHeaderName = pingHeaderName;
        this.pingHeaderValue = pingHeaderValue;
        this.isDynamic = isDynamic;
        this.telemetryOnly = telemetryOnly;
        this.routingProtocol = routingProtocol != null ? routingProtocol : RoutingProtocol.HTTP;
        this.consecutiveFailures = consecutiveFailures;
        this.consecutiveSuccesses = consecutiveSuccesses;
        this.id = name != null && !name.isEmpty() ? name : (host + ":" + port);
    }

    /**
     * Constructor including node name, isDynamic, telemetryOnly flags, and routingProtocol.
     */
    public ServerNode(String name, String host, int port, NodeStatus status, boolean isExternal,
                      PingProtocol pingProtocol, String pingPath, String pingHeaderName, String pingHeaderValue,
                      boolean isDynamic, boolean telemetryOnly, RoutingProtocol routingProtocol) {
        this(name, host, port, status, isExternal, pingProtocol, pingPath, pingHeaderName, pingHeaderValue, isDynamic, telemetryOnly, routingProtocol, 0, 0);
    }

    /**
     * Constructor including node name, isDynamic and telemetryOnly flags.
     */
    public ServerNode(String name, String host, int port, NodeStatus status, boolean isExternal,
                      PingProtocol pingProtocol, String pingPath, String pingHeaderName, String pingHeaderValue, boolean isDynamic, boolean telemetryOnly) {
        this(name, host, port, status, isExternal, pingProtocol, pingPath, pingHeaderName, pingHeaderValue, isDynamic, telemetryOnly, RoutingProtocol.HTTP);
    }

    /**
     * Constructor including node name and isDynamic flag.
     */
    public ServerNode(String name, String host, int port, NodeStatus status, boolean isExternal,
                      PingProtocol pingProtocol, String pingPath, String pingHeaderName, String pingHeaderValue, boolean isDynamic) {
        this(name, host, port, status, isExternal, pingProtocol, pingPath, pingHeaderName, pingHeaderValue, isDynamic, false, RoutingProtocol.HTTP);
    }

    /**
     * Legacy constructor including node name.
     */
    public ServerNode(String name, String host, int port, NodeStatus status, boolean isExternal,
                      PingProtocol pingProtocol, String pingPath, String pingHeaderName, String pingHeaderValue) {
        this(name, host, port, status, isExternal, pingProtocol, pingPath, pingHeaderName, pingHeaderValue, false, false, RoutingProtocol.HTTP);
    }

    /**
     * Legacy constructor without node name parameter.
     */
    public ServerNode(String host, int port, NodeStatus status, boolean isExternal,
                      PingProtocol pingProtocol, String pingPath, String pingHeaderName, String pingHeaderValue) {
        this(host + ":" + port, host, port, status, isExternal, pingProtocol, pingPath, pingHeaderName, pingHeaderValue, false, false, RoutingProtocol.HTTP);
    }

    public ServerNode(String name, String host, int port, NodeStatus status, boolean isExternal,
                      boolean pingEnabled, String pingPath, String pingHeaderName, String pingHeaderValue) {
        this(name, host, port, status, isExternal, pingEnabled ? PingProtocol.HTTP : PingProtocol.NONE, pingPath, pingHeaderName, pingHeaderValue, false, false, RoutingProtocol.HTTP);
    }

    /**
     * Compatibility constructor using boolean pingEnabled.
     */
    public ServerNode(String host, int port, NodeStatus status, boolean isExternal,
                      boolean pingEnabled, String pingPath, String pingHeaderName, String pingHeaderValue) {
        this(host + ":" + port, host, port, status, isExternal, pingEnabled ? PingProtocol.HTTP : PingProtocol.NONE, pingPath, pingHeaderName, pingHeaderValue, false, false, RoutingProtocol.HTTP);
    }

    public ServerNode(String name, String host, int port, NodeStatus status, boolean isExternal) {
        this(name, host, port, status, isExternal, PingProtocol.HTTP, "/", null, null, false, false, RoutingProtocol.HTTP);
    }

    /**
     * Constructor for default health-check settings.
     */
    public ServerNode(String host, int port, NodeStatus status, boolean isExternal) {
        this(host + ":" + port, host, port, status, isExternal, PingProtocol.HTTP, "/", null, null, false, false, RoutingProtocol.HTTP);
    }

    /**
     * Get the node name identifier.
     */
    public String name() {
        return name;
    }

    /**
     * Get the protocol and host (e.g. "http://localhost").
     */
    public String host() {
        return host;
    }

    /**
     * Get the service node port number.
     */
    public int port() {
        return port;
    }

    /**
     * Get the current status of the service node.
     */
    public NodeStatus status() {
        return status;
    }

    /**
     * Returns true if the node is located outside the local intranet/gateway.
     */
    public boolean isExternal() {
        return isExternal;
    }

    /**
     * Returns the selected health-check ping protocol.
     */
    public PingProtocol pingProtocol() {
        return pingProtocol != null ? pingProtocol : PingProtocol.HTTP;
    }

    /**
     * Returns true if health-check ping requests are enabled for this node.
     */
    public boolean pingEnabled() {
        return pingProtocol != PingProtocol.NONE;
    }

    /**
     * Get the health-check path endpoint (e.g. "/healthz").
     */
    public String pingPath() {
        return pingPath;
    }

    /**
     * Get the custom health-check API token header key.
     */
    public String pingHeaderName() {
        return pingHeaderName;
    }

    /**
     * Get the custom health-check API token header value.
     */
    public String pingHeaderValue() {
        return pingHeaderValue;
    }

    public int latencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(int latencyMs) {
        this.latencyMs = latencyMs;
    }

    public double cpuUsage() {
        return cpuUsage;
    }

    public void setCpuUsage(double cpuUsage) {
        this.cpuUsage = cpuUsage;
    }

    public double ramUsage() {
        return ramUsage;
    }

    public void setRamUsage(double ramUsage) {
        this.ramUsage = ramUsage;
    }

    public String runtime() {
        return runtime != null ? runtime : "";
    }

    public void setRuntime(String runtime) {
        this.runtime = runtime;
    }

    public boolean isDynamic() {
        return isDynamic;
    }

    public boolean telemetryOnly() {
        return telemetryOnly;
    }

    /**
     * Returns the protocol used to route traffic TO this node.
     * Defaults to HTTP. TCP nodes only receive raw TCP tunnel traffic.
     */
    public RoutingProtocol routingProtocol() {
        return routingProtocol;
    }

    public int consecutiveFailures() {
        return consecutiveFailures;
    }

    public int consecutiveSuccesses() {
        return consecutiveSuccesses;
    }

    public ServerNode withDynamic(boolean isDynamic) {
        ServerNode node = new ServerNode(this.name, this.host, this.port, this.status, this.isExternal,
                this.pingProtocol, this.pingPath, this.pingHeaderName, this.pingHeaderValue, isDynamic, this.telemetryOnly, this.routingProtocol,
                this.consecutiveFailures, this.consecutiveSuccesses);
        node.setLatencyMs(this.latencyMs);
        node.setCpuUsage(this.cpuUsage);
        node.setRamUsage(this.ramUsage);
        node.setRuntime(this.runtime);
        return node;
    }

    /**
     * Create a new immutable ServerNode instance with an updated status.
     */
    public ServerNode withStatus(NodeStatus newStatus) {
        ServerNode node = new ServerNode(this.name, this.host, this.port, newStatus, this.isExternal,
                this.pingProtocol, this.pingPath, this.pingHeaderName, this.pingHeaderValue, this.isDynamic, this.telemetryOnly, this.routingProtocol,
                this.consecutiveFailures, this.consecutiveSuccesses);
        node.setLatencyMs(this.latencyMs);
        node.setCpuUsage(this.cpuUsage);
        node.setRamUsage(this.ramUsage);
        node.setRuntime(this.runtime);
        return node;
    }

    /**
     * Create a new immutable ServerNode instance with an updated ping protocol.
     */
    public ServerNode withPingProtocol(PingProtocol newProtocol) {
        ServerNode node = new ServerNode(this.name, this.host, this.port, this.status, this.isExternal,
                newProtocol, this.pingPath, this.pingHeaderName, this.pingHeaderValue, this.isDynamic, this.telemetryOnly, this.routingProtocol,
                this.consecutiveFailures, this.consecutiveSuccesses);
        node.setLatencyMs(this.latencyMs);
        node.setCpuUsage(this.cpuUsage);
        node.setRamUsage(this.ramUsage);
        node.setRuntime(this.runtime);
        return node;
    }

    /**
     * Create a new immutable ServerNode instance with an updated routing protocol.
     */
    public ServerNode withRoutingProtocol(RoutingProtocol newProtocol) {
        ServerNode node = new ServerNode(this.name, this.host, this.port, this.status, this.isExternal,
                this.pingProtocol, this.pingPath, this.pingHeaderName, this.pingHeaderValue,
                this.isDynamic, this.telemetryOnly, newProtocol != null ? newProtocol : RoutingProtocol.HTTP,
                this.consecutiveFailures, this.consecutiveSuccesses);
        node.setLatencyMs(this.latencyMs);
        node.setCpuUsage(this.cpuUsage);
        node.setRamUsage(this.ramUsage);
        node.setRuntime(this.runtime);
        return node;
    }

    /**
     * Create a new immutable ServerNode instance with updated consecutive failure and success counters.
     */
    public ServerNode withConsecutiveCounters(int consecutiveFailures, int consecutiveSuccesses) {
        ServerNode node = new ServerNode(this.name, this.host, this.port, this.status, this.isExternal,
                this.pingProtocol, this.pingPath, this.pingHeaderName, this.pingHeaderValue,
                this.isDynamic, this.telemetryOnly, this.routingProtocol, consecutiveFailures, consecutiveSuccesses);
        node.setLatencyMs(this.latencyMs);
        node.setCpuUsage(this.cpuUsage);
        node.setRamUsage(this.ramUsage);
        node.setRuntime(this.runtime);
        return node;
    }

    /**
     * Validates a node host (raw host, "host:port", IPv6 literal or scheme://host).
     * Rejects hosts containing spaces or malformed URI/IPv6 syntax.
     */
    public static boolean isValidHost(String host) {
        if (host == null) {
            return false;
        }
        String candidate = host.trim();
        if (candidate.isEmpty() || !candidate.equals(host)) {
            return false;
        }
        if (!candidate.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) {
            candidate = "http://" + candidate;
        }
        try {
            java.net.URI uri = new java.net.URI(candidate);
            if (uri.getScheme() == null) {
                return false;
            }
            String authority = uri.getRawAuthority();
            if (authority == null || authority.isEmpty()) {
                return false;
            }
            if (authority.indexOf(' ') >= 0 || authority.indexOf('\t') >= 0
                    || uri.toString().indexOf(' ') >= 0) {
                return false;
            }
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            if (authority.isEmpty()) {
                return false;
            }
            String hostPart;
            String portPart = "";
            if (authority.startsWith("[")) {
                int close = authority.indexOf(']');
                if (close <= 1 || authority.indexOf('[', 1) >= 0) {
                    return false;
                }
                hostPart = authority.substring(1, close);
                String rest = authority.substring(close + 1);
                if (!rest.isEmpty()) {
                    if (!rest.startsWith(":")) {
                        return false;
                    }
                    portPart = rest.substring(1);
                }
                if (!hostPart.matches("[0-9A-Fa-f:.]+")) {
                    return false;
                }
            } else {
                if (authority.indexOf('[') >= 0 || authority.indexOf(']') >= 0) {
                    return false;
                }
                int colon = authority.lastIndexOf(':');
                if (colon >= 0) {
                    if (authority.indexOf(':') != colon) {
                        return false;
                    }
                    hostPart = authority.substring(0, colon);
                    portPart = authority.substring(colon + 1);
                } else {
                    hostPart = authority;
                }
                if (hostPart.isEmpty() || !hostPart.matches("[A-Za-z0-9._~%!$&'()*+,;=-]+")) {
                    return false;
                }
            }
            if (!portPart.isEmpty()) {
                if (!portPart.matches("\\d+")) {
                    return false;
                }
                int port;
                try {
                    port = Integer.parseInt(portPart);
                } catch (NumberFormatException e) {
                    return false;
                }
                if (port < 0 || port > 65535) {
                    return false;
                }
            }
            return true;
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    /**
     * Return host and port formatted together (e.g. "http://localhost:8080").
     */
    public String getFullHost() {
        return this.host + ":" + this.port;
    }

    /**
     * Returns the host string without its protocol/scheme prefix (e.g. "localhost" instead of "http://localhost").
     */
    public String getHostWithoutProtocol() {
        return hostWithoutProtocol;
    }

    /**
     * Normalizes a host by removing an optional alphabetic URI scheme prefix
     * (e.g. {@code "http://localhost"} -> {@code "localhost"}) without using
     * regular expressions. The result is precomputed per {@code ServerNode}.
     */
    public static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        int schemeEnd = host.indexOf("://");
        if (schemeEnd > 0) {
            boolean alphabeticScheme = true;
            for (int i = 0; i < schemeEnd; i++) {
                char c = host.charAt(i);
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
                    alphabeticScheme = false;
                    break;
                }
            }
            if (alphabeticScheme) {
                return host.substring(schemeEnd + 3);
            }
        }
        return host;
    }

    public String getId() {
        return id;
    }

    @Override
    public String toString() {
        return "ServerNode{" +
                "host='" + host + '\'' +
                ", port=" + port +
                ", status=" + status +
                ", isExternal=" + isExternal +
                ", pingProtocol=" + pingProtocol +
                ", routingProtocol=" + routingProtocol +
                ", pingPath='" + pingPath + '\'' +
                '}';
    }
}
