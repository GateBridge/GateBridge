# Gateway & Node Configuration

GateBridge gateways are created through `GatewayFactory` and exposed as `GatewayBuilderPort` during configuration and `RunningGatewayPort` at runtime.

## Create a Gateway

The main entry point is:

```java
GatewayBuilderPort builder = GatewayFactory.createGateway("gateway-1", "my-cluster")
    .port(3000)
    .pingInterval(5)
    .enableTelnet(true)
    .enableHttp(true)
    .enableWs(true)
    .enableTcpProxy(true); // Enables Layer 4 TCP proxy load balancing
```

This creates a local gateway adapter with a specific gateway name and cluster name, sets the base transport port, and selects transport protocol listeners (including L4 TCP proxy).

### Registering Nodes with NodeBuilder

To support advanced telemetry, authorization, and custom health check paths, GateBridge provides a fluent `NodeBuilder` API:

```java
builder.registerNode("node-1", "http://localhost", 3005)
    .pingProtocol(PingProtocol.HTTP)
    .routingProtocol(RoutingProtocol.HTTP)
    .telemetryOnly(false)
    .pingPath("/healthz")
    .pingHeader("Authorization", "Bearer token123")
    .register();
```

*   **`registerNode(name, host, port)`** — Specifies the node name, host target, and socket port.
*   **`pingProtocol(PingProtocol)`** — Toggles and configures the active health check protocol (`HTTP`, `WEBSOCKET`, `TCP`, `UDP`, `GRPC`, or `NONE` for Push-only).
*   **`routingProtocol(RoutingProtocol)`** — Selects the routing engine protocol for this node (`HTTP`, `TCP`, `GRPC`).
*   **`telemetryOnly(boolean)`** — Flags the node as a passive telemetry-only node. If `true`, the node is ignored during reverse proxy load-balancing routing, but telemetry collection remains active.
*   **`pingPath(path)`** — Changes the URI path for active health check requests.
*   **`pingHeader(name, value)`** — Appends custom authentication headers to ping checks.

For simpler registrations, you can still register a node quickly:

```java
builder.registerServer(3001, NodeStatus.OFFLINE);
```

## Ingress Route Rules

GateBridge supports Nginx-style virtual host and path-pattern Ingress routing rules to map incoming domain requests to target backend clusters:

```java
// Map requests with Host "app.local" and paths starting with "/api/" to "api-cluster"
RouteRule apiRule = new RouteRule("app.local", "/api/*", "api-cluster");
builder.addRouteRule(apiRule);
```

On incoming requests, GateBridge matches the `Host` header and the request URI path against registered `RouteRule` models. Precedence is given to local server API paths to prevent wildcard rules from shadowing core endpoints.

## State Persistence Layer

The gateway features automatic state persistence:
- Whenever a cluster is modified, nodes are registered/deregistered, or configurations change (IP lists, rate limits, timeouts), GateBridge serializes the current cluster state to `.state/<clusterName>-state.properties`.
- When `GatewayFactory.createGateway()` is called, it automatically loads any existing configuration. If a state file is loaded, hardcoded developer bootstrap configurations are skipped so user edits are not overwritten.
- Sensitive values are excluded from state files. Cluster secrets and ping header token values are runtime-only and should be supplied through code, environment configuration, or a secret manager.

## Lifecycle Management (`stop()`)

Both `RunningGatewayPort` and `ServerManager` support dynamic lifecycle shutdown:

```java
runningGateway.stop();
```

This immediately releases all active network listeners (HTTP, Telnet, WebSockets) and cleanly terminates the background health-check scheduler without interrupting the JVM.

## Push-Based Passive Telemetry

Nodes can push their telemetry metrics actively:
- **HTTP Path:** `GET/POST /v1/telemetry?host=<host>&port=<port>&cpu=<cpu>&ram=<ram>&language=<language>&status=<status>&event=<eventName>&protocol=<protocol>&format=<format>` on the token-protected management listener (`GB_ADMIN_PORT`, default `127.0.0.1:9090`; send `Authorization: Bearer <token>` or `X-Admin-Token: <token>`).
- **Telnet Command:** `TELEMETRY <host> <port> cpu=<cpu> ram=<ram> language=<language> status=<status> event=<eventName> protocol=<protocol> format=<format>` (prefix with the cluster token when `requireToken` is enabled).

The optional `event` parameter dispatches a `ClusterEvent.NodeEventSubmitted` event. `protocol` and `format` describe how the source service produced the event, for example `protocol=grpc format=json` or `protocol=ws format=cloudevent`. Any extra key/value parameters are forwarded as event attributes, except reserved fields and authentication tokens.

Refer to [Ping Health-Check Contracts](ping-api-contract.md) for full details.

## API Versioning & Auth Bypass

Internal management and telemetry endpoints are exposed under the `/v1/` prefix on the management listener (default `127.0.0.1:9090`, token required: `GB_ADMIN_TOKEN`). Routes include `/v1/list_clusters`, `/v1/get_nodes`, `/v1/get_nodes_json`, `/v1/telemetry`, `/v1/register`, `/v1/deregister`, `/v1/set_timeout`, `/v1/set_rate_limit`, `/v1/set_allowed_ips`, and `/v1/create_cluster` (see `ClusterController`).

- **Path Normalization**: `UndertowManagementTransport` resolves `/v1/...` paths against the registry and requires a valid admin token on every request (including `/metrics`).
- **Authentication**: `/v1/*` routes are not protected by `TokenAuthFilter` alone; the management listener enforces `Authorization: Bearer <token>` or `X-Admin-Token: <token>` before dispatch, and returns `401` when the token is missing or wrong.
- **Data listener**: `/health` and `/ready` are built into the HTTP data listener (`base_port + 1`), along with the L7 proxy routes.

## Cluster Routing Modes

Clusters can be configured in one of three routing modes to explicitly define behavior:

*   **`TELEMETRY_ONLY`** — Performs active/passive health and resource telemetry collecting without enabling request proxying. Load balancer routing is blocked with `403 Forbidden`.
*   **`LOAD_BALANCER_ONLY`** — Performs dynamic request routing (L4 TCP proxying and L7 HTTP proxying) without starting any background ping health checks.
*   **`HYBRID`** — Combines active health monitoring pings with dynamic request routing and passive telemetry collection.

To configure a routing mode:

```java
Cluster cluster = builder.getCluster();
cluster.setRoutingMode(Cluster.RoutingMode.HYBRID);
```

## Layer 7 HTTP Reverse Proxy Load-Balancer

When a cluster is in `LOAD_BALANCER_ONLY` or `HYBRID` mode, any incoming HTTP request targeting the REST server on path `/clusters/{clusterName}/{path}` (or matched via `RouteRule`) will be proxied:
1.  GateBridge filters out `telemetryOnly` nodes and inactive offline nodes, then selects an active node using thread-safe, overflow-safe Round-Robin.
2.  The request method, headers, and body are forwarded to the selected node's backend address.
3.  **Traceability Headers**: Auto-injects `X-Forwarded-For` (appending client IP to any existing list), `X-Forwarded-Proto` (the scheme of the client connection), and `X-Forwarded-Host` (original target Host) headers.
4.  The response body is streamed back using chunked transfer encoding (`Transfer-Encoding: chunked`) to prevent JVM heap OOMs.
5.  Connection latency is measured passively, and CPU/RAM parameters are extracted from response headers (`X-Telemetry-CPU`, `X-Telemetry-RAM`) to update node state.
6.  If target node connection fails, the client receives a `502 Bad Gateway` response.

## Layer 4 TCP Proxy Tunneling Load-Balancer

When enabled via `.enableTcpProxy(true)`, GateBridge starts a raw Layer 4 TCP proxy on `basePort + 3`:
*   Spawns virtual threads (`ThreadManager.startVirtual`) to tunnel data bidirectionally between client and backend node.
*   Uses Round-Robin node selection, ignoring `telemetryOnly` nodes, to distribute raw TCP streams.
*   **Socket Configurations**: Exposes `tcpSoTimeout(int)` and `tcpKeepAlive(boolean)` configurations on `GatewayBuilderPort` to govern proxy sockets.
*   **Dual-Socket Teardown**: Ensures that a close or timeout on either side of the bidirectional tunnel immediately shuts down both sockets, releasing socket file descriptors instantly.
*   **Bounded Buffer Pool**: Limits buffer allocation memory footprint using a bounded `BUFFER_POOL` capped at `MAX_POOL_SIZE = 512` cached `8KB` byte arrays, managed via thread-safe atomic size tracking.
*   Connection latency is passively tracked and updated in the telemetry dashboard.

## Complete Bootstrap Example

```java
// Create gateway with explicit gateway name and cluster name
GatewayBuilderPort builder = GatewayFactory.createGateway("gateway-1", "production-cluster")
    .port(3000)
    .pingInterval(5)
    .enableTelnet(true)
    .enableHttp(true)
    .enableWs(true)
    .enableTcpProxy(true) // Enables L4 TCP Proxy load-balancing
    .tcpSoTimeout(30000)   // Sets socket timeout to 30s
    .tcpKeepAlive(true);  // Enables TCP keep-alive pings

// Configure routing mode
builder.getCluster().setRoutingMode(Cluster.RoutingMode.HYBRID);

// Define Ingress mapping rule
builder.addRouteRule(new RouteRule("service.company.internal", "/users/*", "production-cluster"));

// Register node with name, host, and port
builder.registerNode("node-a", "http://localhost", 3001)
    .pingProtocol(PingProtocol.HTTP)
    .routingProtocol(RoutingProtocol.HTTP)
    .telemetryOnly(false)
    .pingPath("/health")
    .pingHeader("X-Token", "secret")
    .register();

// Launch listeners and health pings explicitly
RunningGatewayPort runningGateway = builder.listen()
       .startPingScheduler();

// Close down resources when done
// runningGateway.stop();
```
