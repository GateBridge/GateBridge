# GateBridge Core Architecture Guide

Welcome to the comprehensive architecture guide for **GateBridge**. This document provides an in-depth technical breakdown of the GateBridge gateway architecture, system components, threading models, request lifecycles, DevOps Terminal UI, multi-JDK build engine, and contributor engineering standards.

---

## Table of Contents

1. [System Overview & Engineering Philosophy](#1-system-overview--engineering-philosophy)
   - [High-Performance Lightweight Gateway](#high-performance-lightweight-gateway)
   - [Loom Concurrency vs. Legacy Thread Pools](#loom-concurrency-vs-legacy-thread-pools)
   - [Hexagonal Ports-and-Adapters Architecture](#hexagonal-ports-and-adapters-architecture)
2. [Repository & Ecosystem Topology](#2-repository--ecosystem-topology)
   - [Ecosystem Topology Diagram](#ecosystem-topology-diagram)
   - [Core Open Source Framework (`GateBridge/GateBridge`)](#core-open-source-framework-gatebridgegatebridge)
   - [Enterprise Extensions (`GateBridge/gatebridge-enterprise`)](#enterprise-extensions-gatebridgegatebridge-enterprise)
3. [Layered Architecture & Component Breakdown](#3-layered-architecture--component-breakdown)
   - [Layered System Architecture Diagram](#layered-system-architecture-diagram)
   - [Detailed Component Roles](#detailed-component-roles)
4. [Request & Connection Lifecycles](#4-request--connection-lifecycles)
   - [Layer 7 HTTP Reverse Proxy Lifecycle](#layer-7-http-reverse-proxy-lifecycle)
   - [Layer 4 Raw TCP Proxy Tunneling Lifecycle](#layer-4-raw-tcp-proxy-tunneling-lifecycle)
   - [Telnet Command Execution Lifecycle](#telnet-command-execution-lifecycle)
   - [WebSocket Real-Time Telemetry Streaming Lifecycle](#websocket-real-time-telemetry-streaming-lifecycle)
   - [Connection Lifecycle Subsystem (`hexacloud.core.server.connection`)](#connection-lifecycle-subsystem-hexacloudcoreserverconnection)
5. [Loom Virtual Threading Model (`ThreadManager`)](#5-loom-virtual-threading-model-threadmanager)
   - [Virtual Threads vs. Platform Carrier Threads](#virtual-threads-vs-platform-carrier-threads)
   - [Thread Footprint Is Not Fixed](#thread-footprint-is-not-fixed)
   - [`ThreadManager` API Reference](#threadmanager-api-reference)
   - [Loom Execution Best Practices](#loom-execution-best-practices)
6. [DevOps Terminal UI Subsystem (`hexacloud.core.tui`)](#6-devops-terminal-ui-subsystem-hexacloudcoretui)
   - [TUI Subsystem Decomposition](#tui-subsystem-decomposition)
   - [Event-Driven Screen Redraw Model](#event-driven-screen-redraw-model)
   - [Real-Time OS Thread Classification (App vs. Daemon)](#real-time-os-thread-classification-app-vs-daemon)
   - [System.out/System.err Redirection & Toggle Mode](#systemoutsystemerr-redirection--toggle-mode)
7. [Multi-JDK Source Overlay Build System](#7-multi-jdk-source-overlay-build-system)
   - [Overlay Architecture](#overlay-architecture)
   - [Build Pipeline Flow](#build-pipeline-flow)
   - [Java 17 Overlay Build](#java-17-overlay-build)
8. [Contributor Architecture Rules & Standards](#8-contributor-architecture-rules--standards)
   - [Zero Magic Numbers Rule](#zero-magic-numbers-rule)
   - [Non-Blocking Loom Execution Standards](#non-blocking-loom-execution-standards)
   - [Clean Port Interface Decoupling](#clean-port-interface-decoupling)
   - [Thread-Safe State Persistence Standards](#thread-safe-state-persistence-standards)
   - [Multi-Level Benchmark Suite & Performance Tooling](#multi-level-benchmark-suite--performance-tooling)
9. [Related Documentation](#9-related-documentation)

---

## 1. System Overview & Engineering Philosophy

GateBridge is an embeddable, lightweight Java cluster gateway and telemetry control plane designed to execute efficiently inside resource-constrained server instances while scaling to thousands of concurrent client sessions. Java 21 is the default runtime (virtual threads); a Java 17 overlay provides bounded platform-thread fallbacks. The minimum supported runtime is Java 17.

### High-Performance Lightweight Gateway

Traditional enterprise gateways (such as Spring Cloud Gateway, Zuul, or Envoy sidecars) typically incur heavy memory footprints, extensive classloader hierarchies, complex YAML configuration engines, or platform-native C++ runtime dependencies. GateBridge delivers a zero-bloat alternative implemented in modern Java:

- **Zero Mandatory External Run-Time Frameworks**: Built without heavyweight DI containers (no Spring or Guice runtime dependencies).
- **Sub-Millisecond Startup**: Classpath auto-discovery and bootstrap complete in under 50 milliseconds.
- **Embedded & Standalone Dual-Mode**: Operates either as a packaged standalone gateway service or as an embedded dependency directly within existing Java microservices.
- **Microsecond Memory Lookups**: Configuration resolution via `EnvLoader` caches hierarchically resolved system properties, environment variables, and properties files into thread-safe memory tables.

### Loom Concurrency vs. Legacy Thread Pools

On the default Java 21 build, concurrency in GateBridge uses **Project Loom (Virtual Threads)**. The Java 17 overlay substitutes bounded platform-thread pools via `ThreadManager` (see `docs/thread-manager.md`).

| Architecture Pattern | Memory Footprint | Complexity & Stack Traces | Context-Switch Cost |
|---|---|---|---|
| **OS Thread Pools** (Legacy Java) | ~1MB stack per thread; 1,000 threads consume ~1GB RAM | Familiar imperative code, standard stack traces | High OS kernel context-switch overhead |
| **Reactive / Async** (WebFlux, Netty) | Low memory usage; event loops share few threads | Callback hell, fragmented call stacks, difficult debugging | Low OS context-switch overhead |
| **Virtual Threads** (GateBridge Loom) | **~Few Kilobytes per thread; 100k threads consume ~200MB** | **Standard imperative code, full stack traces, zero callback hell** | **Low JVM heap continuation scheduling; 0% CPU idle** |

When a task performs a blocking operation (such as `InputStream.read()`, `Socket.connect()`, or `Thread.sleep()`), the JVM unmounts the virtual thread from its physical OS carrier thread. The carrier thread immediately executes other virtual tasks. Once the I/O event or sleep timer completes, the JVM remounts the virtual thread on an available carrier thread seamlessly.

### Hexagonal Ports-and-Adapters Architecture

GateBridge strictly enforces the **Ports-and-Adapters (Hexagonal) Architectural Pattern**. The core business domain never depends on concrete network runtimes or external third-party libraries.

```text
       +-----------------------------------------------------------+
       |                   Driving / Ingress Ports                 |
       |  GatewayBuilderPort   RunningGatewayPort   TerminalUiPort  |
       +-----------------------------+-----------------------------+
                                     |
                                     v
+------------------------------------+------------------------------------+
|                             Core Domain                                 |
|                                                                         |
|   +-------------------+  +-------------------+  +-------------------+   |
|   |      Cluster      |  |    ServerNode     |  |   RouteRegistry   |   |
|   +-------------------+  +-------------------+  +-------------------+   |
|   +-------------------+  +-------------------+  +-------------------+   |
|   | ClusterEventBus   |  |   ThreadManager   |  |   PathResolver    |   |
|   +-------------------+  +-------------------+  +-------------------+   |
+------------------------------------+------------------------------------+
                                     |
                                     v
       +-----------------------------+-----------------------------+
       |                   Driven / Egress Ports                   |
       | SslContextPort  ClusterPersistencePort  PingClientPort    |
       +-----------------------------------------------------------+
```

1. **Driving Ports (Inbound)**: Interfaces exposing gateway management and execution to applications:
   - `GatewayBuilderPort`: Fluent builder defining gateway parameters, security policies, routes, and transport toggles.
   - `RunningGatewayPort`: Runtime lifecycle management (`stop()`, dynamic node registration, scheduler interval tuning).
   - `TerminalUiPort`: Terminal UI interactive console controller.
2. **Core Domain**: Pure gateway abstractions and business invariants (`Cluster`, `ServerNode`, `RouteRegistry`, `RouteRule`, `EventBusManager`).
3. **Driven Ports (Outbound)**: SPI contracts allowing pluggable network and storage backends:
   - `SslContextPort`: TLS/SSL engine provider supporting dynamic certificate reloading.
   - `ClusterPersistencePort`: State snapshot persistence interface (default: `LocalFilePersistenceAdapter`).
   - `PingClientPort`: Health-check transport client.
   - `LogAdapterPort`: Logging bridge (default: stdout/stderr, pluggable Log4j2/SLF4J).

---

## 2. Repository & Ecosystem Topology

GateBridge is architected as an open-source core framework complemented by enterprise extensions that implement driven ports without core modifications.

### Ecosystem Topology Diagram

```mermaid
graph LR
    subgraph OSS ["Core Open Source Ecosystem (GateBridge/GateBridge)"]
        direction TB
        CorePorts["hexacloud.core.ports - GatewayBuilderPort, SslContextPort, RunningGatewayPort"]
        CoreEngine["hexacloud.core.* - Cluster, RouteRegistry, ThreadManager, EventBus"]
        Transports["hexacloud.infra.server.* - Undertow HTTP, Telnet, WebSockets, TCP Proxy"]
        TUI["java/src-tui - DevOps Terminal Console (tui4j)"]
        SysRoutes["Management /v1/list_clusters, /v1/get_nodes, /v1/telemetry (+ /metrics, token required)"]
        BuildEngine["source-overlay-plugin - JDK 17 / JDK 21 build"]
    end

    subgraph ENT ["Enterprise Extensions (GateBridge/gatebridge-enterprise)"]
        direction TB
        DynSSL["Dynamic SSL Reloading - MutableKeyManager / Zero-Downtime TLS"]
        CloudMetrics["Cloud Telemetry Exporters - Prometheus, Datadog, OpenTelemetry"]
        EntAuth["Enterprise Security Adapters - OAuth2 / OIDC / LDAP / JWT Gatekeepers"]
        ClusterState["Distributed State Store - Redis / etcd / Consul Persistence"]
    end

    DynSSL -.->|Implements SslContextPort| CorePorts
    CloudMetrics -.->|Subscribes to ClusterEventBus| CoreEngine
    EntAuth -.->|Implements HttpFilter| CorePorts
    ClusterState -.->|Implements ClusterPersistencePort| CorePorts

    classDef oss fill:#1e1e2e,stroke:#89b4fa,stroke-width:2px,color:#cdd6f4;
    classDef ent fill:#313244,stroke:#f9e2af,stroke-width:2px,color:#cdd6f4;
    class OSS oss;
    class ENT ent;
```

### Core Open Source Framework (`GateBridge/GateBridge`)

The public open-source repository provides the entire operational engine:
- **Multi-Protocol Transports**: Simultaneous Telnet, Undertow HTTP REST & L7 reverse proxy, WebSocket event streaming, and Layer 4 TCP proxy tunneling.
- **Dynamic Route Autodiscovery**: Automated reflection-based scanner identifying `@RouteMapping` controllers and `@Subscribe` event listeners.
- **System API Endpoints**: Pre-registered `/v1/*` routes providing health status, cluster metrics, and push telemetry interfaces.
- **DevOps Terminal UI**: optional tui4j dashboard (`java/src-tui`) displaying system load, thread breakdowns, and event streams. Not started by `EdgeMain`.
- **Multi-JDK Build Tooling**: Maven source overlay plugin enabling compilation for Java 17 and Java 21 (Java 8 removed); the shaded `-edge.jar` is the runnable artifact.

### Enterprise Extensions (`GateBridge/gatebridge-enterprise`)

The private/enterprise repository provides enterprise-grade infrastructure adapters:
- **Dynamic TLS Hot-Reloading (`MutableKeyManager`)**: Implements `SslContextPort` to hot-swap X.509 certificates and keystores from disk or vault without dropping established client connections.
- **Cloud Telemetry Exporters**: Connects to the core `ClusterEventBusManager` to stream OpenTelemetry, Prometheus metrics, and distributed traces.
- **Distributed State Synchronization**: Implements `ClusterPersistencePort` backed by Redis or Consul for distributed multi-gateway synchronizations.

---

## 3. Layered Architecture & Component Breakdown

### Layered System Architecture Diagram

```mermaid
graph TD
    ClientHttp(["HTTP REST / L7 Clients"]) -->|Port base + 1| UT["UndertowHttpTransport"]
    ClientWs(["WebSocket Clients"]) -->|Port base + 2| WS["WsTransport"]
    ClientTelnet(["Telnet Terminal / Scripts"]) -->|Port base| TEL["TelnetTransport"]
    ClientTcp(["Raw TCP Clients"]) -->|Port base + 3| TCP["TcpProxyTransport"]

    subgraph Layer1 ["1. Ingress & Transports Layer"]
        UT
        WS
        TEL
        TCP
    end

    subgraph Layer2 ["2. HTTP Middleware Filter Pipeline"]
        FC["HttpFilterChainImpl"]
        Cors["CorsFilter - Order 0"]
        IpFilt["IpRestrictionFilter - Order 10"]
        RateFilt["RateLimitFilter - Order 20"]
        AuthFilt["TokenAuthFilter - Order 30"]
        ExtAuth["ExternalAuthFilter - Order 20 (optional)"]
        CustomFilt["User Custom Filters - @Order (default 100)"]

        FC --> Cors --> IpFilt --> RateFilt --> AuthFilt --> ExtAuth --> CustomFilt
    end

    subgraph Layer3 ["3. Routing & Path Resolution Engine"]
        PathRes["PathResolver"]
        Norm["Normalize /v1/ Prefixes"]
        LocalCheck{"Local Route Match?"}
        IngressCheck{"RouteRule Ingress Match?"}
        ClusterCheck{"/clusters/ Name Match?"}
        
        PathRes --> Norm --> LocalCheck
        LocalCheck -->|No| IngressCheck
        IngressCheck -->|No| ClusterCheck
    end

    subgraph Layer4 ["4. Core Cluster & Routing Domain"]
        CRegistry["ClusterRegistry"]
        ClusterMod["Cluster Model"]
        RR["Thread-Safe Round-Robin Selector"]
        CSP["ClusterStatePersistence & ReentrantLock"]

        CRegistry --> ClusterMod
        ClusterMod --> RR
        ClusterMod --> CSP
    end

    subgraph Layer5 ["5. Forwarding & Upstream Adapters"]
        RevProxy["ReverseProxyService"]
        PooledClient["PooledHttpProxyClient"]
        TcpTunnel["Bidirectional Virtual Thread Tunnel"]
        PingSched["ThreadPingScheduler"]
        MultiPing["MultiProtocolPingAdapter"]

        RevProxy --> PooledClient
        TCP --> TcpTunnel
        PingSched --> MultiPing
    end

    subgraph Layer6 ["6. Observability & DevOps Telemetry"]
        Bus["Global Event Bus: EventBusManager"]
        TUIConsole["DevOps Terminal UI Dashboard"]
        WSBroadcast["WebSocket Telemetry Broadcaster"]

        Bus --> TUIConsole
        Bus --> WSBroadcast
    end

    %% Connections across layers
    UT -->|Dispatch Virtual Thread| FC
    FC --> PathRes
    LocalCheck -->|Yes| RouteExec["RouteController Execution"]
    ClusterCheck -->|Match| ClusterMod
    IngressCheck -->|Match| ClusterMod
    RR --> RevProxy
    RR --> TcpTunnel
    RevProxy -->|Extract Telemetry Headers| Bus
    MultiPing -->|Ping Results| Bus
    CSP -->|Disk Snapshot| LocalDisk[("Local State Properties")]

    %% Styling
    classDef transport fill:#313244,stroke:#89b4fa,stroke-width:2px,color:#cdd6f4;
    classDef filter fill:#313244,stroke:#f5c2e7,stroke-width:2px,color:#cdd6f4;
    classDef routing fill:#313244,stroke:#f9e2af,stroke-width:2px,color:#cdd6f4;
    classDef domain fill:#1e1e2e,stroke:#a6e3a1,stroke-width:2px,color:#cdd6f4;
    classDef forward fill:#313244,stroke:#eba0ac,stroke-width:2px,color:#cdd6f4;
    classDef obs fill:#1e1e2e,stroke:#cba6f7,stroke-width:2px,color:#cdd6f4;

    class UT,WS,TEL,TCP transport;
    class FC,Cors,IpFilt,RateFilt,AuthFilt,ExtAuth,CustomFilt filter;
    class PathRes,Norm,LocalCheck,IngressCheck,ClusterCheck,RouteExec routing;
    class CRegistry,ClusterMod,RR,CSP domain;
    class RevProxy,PooledClient,TcpTunnel,PingSched,MultiPing forward;
    class Bus,TUIConsole,WSBroadcast obs;
```

### Detailed Component Roles

| Component | Package | Primary Architectural Responsibility |
|---|---|---|
| `ServerManager` | `hexacloud.core.server` | Coordinates transport listeners, applies performance profiles, binds SSL contexts, and orchestrates lifecycle teardowns. |
| `UndertowHttpTransport` | `hexacloud.infra.server` | Undertow HTTP data listener (`base_port + 1`): `/health`, `/ready`, and L7 reverse proxy forwarding. |
| `UndertowManagementTransport` | `hexacloud.infra.server` | Token-protected management listener (`gatebridge.admin.port` / `GB_ADMIN_PORT`): `/v1/*` cluster API and `/metrics`. |
| `TcpProxyTransport` | `hexacloud.infra.server` | Layer 4 TCP proxy load-balancing raw socket streams across backend nodes with bidirectional virtual thread tunneling. |
| `TelnetTransport` | `hexacloud.infra.server` | Text-based command console for interactive administration and low-latency scripting. |
| `WsTransport` | `hexacloud.infra.server` | Real-time WebSocket push broadcaster streaming cluster status updates and telemetry metrics to clients. |
| `ConnectionRegistry` | `hexacloud.core.server.connection` | Thread-safe registry managing active client network contexts, heartbeats, lifecycle listener callbacks, and idle connection reclamation. |
| `ConnectionContext` | `hexacloud.core.server.connection` | Abstraction representing the state, protocol metadata, remote address, and activity timestamps of active transport connections. |
| `HttpFilterChainImpl` | `hexacloud.core.server.filter` | Ordered interceptor pipeline executing security, rate-limiting, and telemetry filters prior to route execution. |
| `PathResolver` | `hexacloud.core.server.route` | Resolves incoming URIs, normalizes `/v1/` prefixes, enforces local route precedence, and matches Ingress `RouteRule` patterns. |
| `ReverseProxyService` | `hexacloud.infra.server` | Streams HTTP requests and responses through `PooledHttpProxyClient`, injecting `X-Forwarded-*` headers and harvesting passive telemetry. |
| `Cluster` | `hexacloud.core.cluster` | Aggregate root managing cluster topology, routing modes (`TELEMETRY_ONLY`, `LOAD_BALANCER_ONLY`, `HYBRID`), and thread-safe batch state persistence. |
| `ThreadPingScheduler` | `hexacloud.infra.network` | Virtual-thread-backed scheduler executing active multi-protocol health checks (`HTTP`, `WEBSOCKET`, `TCP`, `UDP`, `GRPC`). |
| `TerminalUI` | `hexacloud.core.tui` (`java/src-tui`) | Optional tui4j DevOps console with event-driven rendering and log interception. |

---

## 4. Request & Connection Lifecycles

### Layer 7 HTTP Reverse Proxy Lifecycle

When an external client submits an HTTP request targeting an upstream cluster service:

```mermaid
sequenceDiagram
    autonumber
    actor Client as "HTTP Client"
    participant UT as UndertowHttpTransport
    participant VT as "Virtual Thread Executor"
    participant FC as HttpFilterChain
    participant PR as PathResolver
    participant C as "Cluster (Round-Robin)"
    participant RPS as ReverseProxyService
    participant Node as "Upstream ServerNode"
    participant EB as ClusterEventBusManager

    Client->>UT: HTTP GET /proxy/users?id=42 (route rule)
    Note over UT: Undertow IO Thread accepts connection
    UT->>VT: Dispatch to Virtual Thread (activeRequests <= 1500)
    VT->>FC: Execute Filter Chain (CORS -> IP -> RateLimit -> TokenAuth)
    FC->>PR: PathResolver.resolve(path, Host, RouteRegistry)
    PR-->>FC: RouteResolution (isProxy=true, cluster="api-cluster", subpath="/users")
    FC->>C: selectNode() (Overflow-safe Round-Robin)
    C-->>FC: Selected ServerNode (http://10.0.0.12:8080)
    FC->>RPS: proxyRequest(req, res, targetCluster, subpath)
    
    rect rgb(30, 30, 46)
        Note over RPS, Node: Streaming Upstream Forwarding
        RPS->>RPS: Inject X-Forwarded-For, X-Forwarded-Proto, X-Forwarded-Host
        RPS->>Node: PooledHttpProxyClient.execute(targetUrl, method, headers, bodyStream)
        Node-->>RPS: HTTP 200 OK (Streamed body, X-Telemetry-CPU: 24%)
    end

    RPS->>EB: updateTelemetryServer(cpu=24%, latency=12ms)
    RPS->>Client: Stream Response Body (per-connection reusable buffer)
    Note over RPS, Client: Connection complete - socket returned to endpoint pool
```

#### Step-by-Step Breakdown:
1. **Connection Ingress**: The Undertow I/O thread receives the socket connection and extracts request metadata.
2. **Virtual Thread Handoff**: If the active request count is within the profile's cap (`PerformanceProfile.getActiveRequestsCap()`, for example 2,500 for `BALANCED_1GB`, 1,500 for `RESILIENT`, disabled/0 for `STANDARD` and `MAX_PERFORMANCE`), the request is dispatched to `virtualExecutor = ThreadManager.newVirtualThreadPool()`; otherwise it is shed with 503.
3. **Filter Pipeline Execution**: The ordered filter chain evaluates:
   - `CorsFilter` (Order 0): Adds CORS headers and handles pre-flight `OPTIONS` requests with status 204.
   - `IpRestrictionFilter` (Order 10): Validates client IP against comma-delimited whitelist patterns.
   - `RateLimitFilter` (Order 20): Evaluates client IP against configured request limits.
   - `ExternalAuthFilter` (Order 20, optional): Calls the configured `authService(...)` when enabled.
   - `TokenAuthFilter` (Order 30): Validates cluster secret token (`X-Cluster-Token` or query parameter) unless the target route is public or normalized under `/v1/`.
   - Custom filters: ordered by `@Order` (default 100).
4. **Path Resolution & Routing Precedence**: `PathResolver` evaluates the request path:
   - Strips `/v1/` prefixes.
   - Checks local internal routes registered in `RouteRegistry`. Local routes take precedence to prevent Ingress wildcard shadowing.
   - Evaluates virtual host and path pattern `RouteRule` models.
   - Evaluates legacy `/clusters/{clusterName}/{path}` URIs.
5. **Round-Robin Node Selection**: `Cluster.selectNode()` executes a thread-safe, overflow-safe atomic index increment (`(roundRobinIndex.getAndIncrement() & Integer.MAX_VALUE) % onlineNodes.size()`), ignoring nodes flagged as `telemetryOnly` or `OFFLINE`.
6. **Reverse Proxy Streaming**: `ReverseProxyService` attaches `X-Forwarded-*` headers and streams the request payload upstream.
7. **Passive Telemetry Extraction**: Upstream response headers (`X-Telemetry-CPU`, `X-Telemetry-RAM`, `X-Node-CPU`, `X-Node-RAM`) and measured round-trip latency are parsed and dispatched to `ClusterEventBusManager`.
8. **Streaming Response**: `PooledHttpProxyClient.PooledBodyStream.transferTo(...)` streams the upstream body to the client through the connection's reusable buffer; any other `HttpProxyClient` implementation falls back to an 8 KiB streaming buffer.

### Layer 4 Raw TCP Proxy Tunneling Lifecycle

```mermaid
sequenceDiagram
    autonumber
    actor Client as "Raw TCP Client"
    participant Server as TcpProxyTransport
    participant WorkerVT as "Virtual Thread (Connection Handler)"
    participant Pipe1 as "Virtual Thread (Client -> Node)"
    participant Pipe2 as "Virtual Thread (Node -> Client)"
    participant Node as "Target TCP ServerNode"

    Client->>Server: Connect to TCP Port (basePort + 3)
    Server->>Server: serverSocket.accept() & configureSocket()
    Server->>WorkerVT: ThreadManager.startVirtual("TcpProxy-Handler-...")
    
    WorkerVT->>WorkerVT: Filter ONLINE nodes with RoutingProtocol.TCP
    WorkerVT->>WorkerVT: Round-Robin Node Selection
    WorkerVT->>Node: socket.connect(targetHost, targetPort, timeout)
    WorkerVT->>WorkerVT: Measure latency & update cluster metrics

    par Bidirectional Virtual Thread Tunneling
        WorkerVT->>Pipe1: ThreadManager.startVirtual("TcpProxy-ClientToNode", tunnel())
        WorkerVT->>Pipe2: ThreadManager.startVirtual("TcpProxy-NodeToClient", tunnel())
    end

    Note over Pipe1, Pipe2: Data streams via 8KB cached buffers (BUFFER_POOL)
    
    Client->>Pipe1: EOF / Socket Disconnect
    Pipe1->>Node: Shutdown Output & closeQuietly()
    Pipe2->>Client: Flush remaining & closeQuietly()
    Note over WorkerVT: Dual-socket teardown guarantees instant FD cleanup
```

#### Step-by-Step Breakdown:
1. **Raw Socket Ingress**: `TcpProxyTransport` accepts the client socket on `basePort + 3` and sets TCP socket options (`TCP_NODELAY = true`, `SO_KEEPALIVE = true`, `SO_TIMEOUT`).
2. **Lightweight Virtual Worker**: Spawns an isolated named virtual thread to manage backend connection negotiation without blocking the listener loop.
3. **Backend Node Selection**: Filters all online nodes configured with `RoutingProtocol.TCP` and selects an upstream node via round-robin.
4. **Latency Measurement**: Connects to the backend node and computes socket handshake latency, updating telemetry records.
5. **Bidirectional Tunneling**: Spawns two dedicated virtual threads (`TcpProxy-ClientToNode` and `TcpProxy-NodeToClient`). Each thread streams raw bytes using pooled 8KB byte buffers (`BUFFER_POOL`, capped at `MAX_POOL_SIZE = 512`).
6. **Dual-Socket Teardown**: When either side closes the connection or encounters an I/O timeout, both sockets are closed immediately, preventing leaked file descriptors.

### Telnet Command Execution Lifecycle

1. A client connects to `basePort` via raw TCP socket.
2. `TelnetTransport` spawns a virtual thread reading line-by-line input commands (`CRLF` terminated).
3. The command string is split into route name and arguments.
4. `RouteRegistry` looks up the mapped `RouteController` method and executes it, streaming output back to the client via `PrintWriter`.

### WebSocket Real-Time Telemetry Streaming Lifecycle

1. Clients establish a WebSocket handshake on `basePort + 2`.
2. `WsTransport` registers active WebSocket channels in a thread-safe set.
3. When cluster events (`NodeStatusChanged`, `NodeTelemetryUpdated`, `NodeEventSubmitted`) are published to the global event bus, a background virtual thread serializes the event payload into JSON and broadcasts it concurrently to all active WebSocket sessions.

### Connection Lifecycle Subsystem (`hexacloud.core.server.connection`)

The `hexacloud.core.server.connection` package manages active client network connection state, heartbeat timestamps, lifecycle event notifications, and automated idle connection reclamation across all GateBridge transport protocols (Undertow HTTP, WebSockets, Telnet, and Layer 4 TCP proxy).

#### Core Abstractions

1. **`ConnectionContext`**: Primary abstraction representing the lifecycle state and metadata of an active network connection:
   - `getConnectionId()`: Returns the unique identifier assigned to the client connection.
   - `getProtocol()`: Protocol name string (e.g., `"TCP"`, `"HTTP"`, `"WS"`, `"TELNET"`).
   - `getRemoteAddress()`: Remote peer IP address and port string (e.g., `"127.0.0.1:54321"`).
   - `getConnectedAtMs()`: Millisecond timestamp when connection was established.
   - `getLastActiveMs()`: Millisecond timestamp of last recorded traffic or heartbeat.
   - `isAlive()`: Boolean flag indicating active socket status.
   - `touch()`: Refreshes `lastActiveMs` to current system time.
   - `close()`: Idempotently closes the connection and triggers registered teardown callbacks.

2. **`ConnectionContextImpl`**: Thread-safe default implementation of `ConnectionContext`:
   - Uses `AtomicLong` for lock-free `lastActiveMs` updates and `AtomicBoolean` (`alive`) for safe, single-execution closure guarantees.
   - Accepts an optional `onClose` `Runnable` callback to close underlying sockets, channels, or Virtual Thread streams upon unregistration.

3. **`ConnectionLifecycleListener`**: Event listener interface for monitoring connection events:
   - `onConnect(ConnectionContext context)`: Invoked when a client connection is registered.
   - `onHeartbeat(ConnectionContext context)`: Invoked when traffic activity or explicit heartbeat refreshes a connection.
   - `onDisconnect(ConnectionContext context)`: Invoked when a connection is closed or unregistered.
   - `onError(ConnectionContext context, Throwable cause)`: Invoked when an exception occurs on a connection.

4. **`ConnectionRegistry`**: Thread-safe central registry managing all active connections:
   - Maintains active contexts in a `ConcurrentHashMap<String, ConnectionContext>`.
   - Manages registered listeners using a `CopyOnWriteArrayList<ConnectionLifecycleListener>`.
   - Offers `registerConnection()`, `touchConnection()`, `unregisterConnection()`, `notifyError()`, and `reclaimIdleConnections(timeoutMs)` sweeping functions.

#### Lifecycle Events

- **`onConnect`**: Fired when a transport listener accepts a client socket and registers the created `ConnectionContext`.
- **`onHeartbeat`**: Fired when traffic or an explicit control packet triggers `touchConnection()`, updating `lastActiveMs`.
- **`onDisconnect`**: Fired when a client socket closes (EOF/FIN), when a transport unregisters a connection, or when `reclaimIdleConnections()` purges an idle context.
- **`onError`**: Fired when an I/O error or protocol exception occurs during connection processing.

#### Connection Lifecycle Sequence Diagram

```mermaid
sequenceDiagram
    autonumber
    actor Client as "Client / Remote Peer"
    participant Transport as "Server Transport"
    participant Registry as ConnectionRegistry
    participant Ctx as ConnectionContextImpl
    participant Listener as ConnectionLifecycleListener

    rect rgb(30, 30, 46)
        Note over Client, Listener: 1. Transport Listener Connection Registration
        Client->>Transport: Accept Socket / Handshake
        Transport->>Ctx: new ConnectionContextImpl(id, protocol, remoteAddr, onClose)
        Transport->>Registry: registerConnection(context)
        Registry->>Registry: put(connectionId, context)
        Registry->>Listener: onConnect(context)
    end

    rect rgb(30, 30, 46)
        Note over Client, Listener: 2. Active Connection Touching & Heartbeats
        Client->>Transport: Data Packet / Heartbeat Frame
        Transport->>Registry: touchConnection(connectionId)
        Registry->>Ctx: touch() (atomic update lastActiveMs)
        Registry->>Listener: onHeartbeat(context)
    end

    rect rgb(30, 30, 46)
        Note over Client, Listener: 3. Transport Error Event Dispatch
        Transport->>Registry: notifyError(connectionId, cause)
        Registry->>Listener: onError(context, cause)
    end

    rect rgb(30, 30, 46)
        Note over Client, Listener: 4. Idle Connection Reclamation
        Registry->>Registry: reclaimIdleConnections(timeoutMs)
        Note over Registry: Purge connections where (now - lastActiveMs >= timeoutMs)
        Registry->>Ctx: close() -> atomic CAS alive -> onClose.run()
        Registry->>Listener: onDisconnect(context)
    end

    rect rgb(30, 30, 46)
        Note over Client, Listener: 5. Disconnect Trigger on Socket Closure
        Client->>Transport: Socket Disconnect / EOF
        Transport->>Registry: unregisterConnection(connectionId)
        Registry->>Ctx: close() -> onClose.run()
        Registry->>Listener: onDisconnect(context)
    end
```

---

## 5. Loom Virtual Threading Model (`ThreadManager`)

### Virtual Threads vs. Platform Carrier Threads

Project Loom introduces **Virtual Threads** (managed entirely in heap memory by the Java Virtual Machine) running on top of a small pool of **Platform Carrier Threads** (managed by the operating system kernel).

```text
+-----------------------------------------------------------------------+
|                       JVM Heap Virtual Threads                        |
|  [HTTP Worker 1]   [HTTP Worker 2]   [TCP Tunnel 1]   [Ping Worker]   |
|  [HTTP Worker 3]   [HTTP Worker 4]   [TCP Tunnel 2]   [Event Worker]  |
|         |                 |                 |                 |       |
|         v                 v                 v                 v       |
|   (Unmounts on I/O) (Mounts on Run)  (Unmounts on I/O) (0% CPU Sleep) |
+-----------------------------------------------------------------------+
                                    |
                                    v
+-----------------------------------------------------------------------+
|                     OS Platform Carrier Threads                       |
|           [ForkJoinPool-1-worker-1]    [ForkJoinPool-1-worker-2]      |
|           [ForkJoinPool-1-worker-3]    [ForkJoinPool-1-worker-4]      |
+-----------------------------------------------------------------------+
```

### Thread Footprint Is Not Fixed

GateBridge does **not** guarantee a fixed number of OS threads. The actual count in a
JVM depends on the JVM/GC threads, Undertow IO and worker threads (derived from
`Runtime.availableProcessors()` and the container cpuset), which transports are
enabled, the ping scheduler, and the virtual-thread carrier pool on Java 21. On the
Java 17 overlay, `newVirtualThreadPool()` is a bounded platform-thread pool
(`max(4, min(256, availableProcessors * 2))`), not virtual threads.

Older versions of this document claimed "exactly 9 OS threads"; that was never a
contract and has been removed. Use `jcmd <pid> Thread.print` or the OS thread monitor
to measure the real footprint for a deployment.

### `ThreadManager` API Reference

All concurrency throughout GateBridge is routed through the centralized utility `ThreadManager` (`hexacloud.core.utils.concurrent.ThreadManager`):

```java
package hexacloud.core.utils.concurrent;

public class ThreadManager {

    // Spawns an anonymous virtual thread
    public static Thread startVirtual(Runnable task);

    // Spawns a named virtual thread for observability
    public static Thread startVirtual(String name, Runnable task);

    // Creates an unbounded virtual thread executor (one thread per task)
    public static ExecutorService newVirtualThreadPool();

    // Creates a virtual thread factory with a naming prefix
    public static ThreadFactory virtualThreadFactory(String namePrefix);

    // Creates a virtual-thread-backed scheduled executor
    public static ScheduledExecutorService newScheduledThreadPool(int corePoolSize, String namePrefix);

    // Low-overhead busy-wait hint to the JVM
    public static void spinWait();
}
```

#### Key Implementation Details (Java 21):
- **Scheduled Virtual Executor**: `ThreadManager.newScheduledThreadPool()` uses `Thread.ofVirtual().name(namePrefix, 0).factory()` so scheduled tasks run on virtual threads.
- **Per-Task Virtual Thread Pool**: `ThreadManager.newVirtualThreadPool()` delegates to `Executors.newVirtualThreadPerTaskExecutor()`.
- **Java 17 overlay**: bounded daemon platform-thread pools for both methods; see `docs/thread-manager.md`.

### Loom Execution Best Practices

1. **Avoid Carrier Thread Pinning**:
   - **Never synchronize on long-running I/O**: In Java 21, executing a blocking native call or a blocking operation inside a `synchronized (lock)` block pins the virtual thread to its OS carrier thread.
   - **Use `ReentrantLock`**: Replace `synchronized` blocks with `java.util.concurrent.locks.ReentrantLock` for locks spanning I/O boundaries.
2. **Always Name Virtual Threads**:
   - Always supply descriptive names when calling `ThreadManager.startVirtual("TcpProxy-Worker", runnable)`. Named virtual threads appear clearly in thread dumps and APM profilers.
3. **Do Not Pool Virtual Threads**:
   - Never use bounded thread pool sizes (e.g. `Executors.newFixedThreadPool(50)`) for virtual threads. Virtual threads are designed to be created on demand and discarded after execution.

---

## 6. DevOps Terminal UI Subsystem (`java/src-tui/hexacloud/core/tui`)

The DevOps Terminal UI is an optional interactive dashboard built on the `tui4j` library (`java/src-tui`, shared by the Java 17 and 21 builds). It provides cluster/node views, configuration prompts, a recent-events feed and log inspection. It is not started by `EdgeMain` and `tui4j` is excluded from the shaded `-edge.jar`.

```text
+=============================================================================+
| GateBridge Control Plane [DevOps Console]                Status: ONLINE     |
+=============================================================================+
| Memory: 42MB / 512MB [====------------------------] 8.2%                    |
| OS Threads: 9 (App: 1, Daemon: 8)    Virtual Tasks: Active                  |
| Active Clusters: 2                   Registered Nodes: 6 (Online: 5)        |
+-----------------------------------------------------------------------------+
| CLUSTERS [Tab to focus]               | SERVICES [api-cluster]              |
| > api-cluster (HYBRID) [Port: 3000]   | * node-1 (http://10.0.0.1:8080) OK  |
|   auth-cluster (TELEMETRY) [Port:3010]| * node-2 (http://10.0.0.2:8080) OK  |
|                                       | * node-3 (http://10.0.0.3:8080) OFF |
+-----------------------------------------------------------------------------+
| RECENT EVENTS                                                               |
| [2s ago] NodeTelemetryUpdated: node-1 (CPU: 18%, RAM: 34%, Latency: 4ms)   |
| [14s ago] NodeStatusChanged: node-3 (ONLINE -> OFFLINE)                    |
+-----------------------------------------------------------------------------+
| [TAB] Switch Focus  [ENTER] Inspect  [G] Gateway Setup  [Q] Detach/Exit     |
+=============================================================================+
```

### TUI Subsystem Decomposition

```text
java/src-tui/hexacloud/core/tui
├── TerminalUI.java              -> Coordinator implementing TerminalUiPort (tui4j Program)
├── TerminalUiFactory.java       -> Fluent builder configuring TUI permissions
├── GateBridgeTuiApp.java        -> tui4j application model/update/view wiring
├── TuiState.java                -> View state and dashboard data
├── TuiKeyHandler.java           -> Key dispatcher (arrows, enter, shortcuts)
├── TuiPrompts.java / TuiPrompt  -> Interactive dialog modals
├── TuiConstants.java            -> Labels, panel IDs and refresh constants
├── model/NodeView.java          -> Immutable ServerNode snapshot for renderers
└── view
    ├── DashboardViewRenderer.java     -> Primary cluster/node dashboard
    ├── ClusterDetailViewRenderer.java -> Node inspection and config
    ├── NodeConfigViewRenderer.java    -> Ping path, token headers, protocols
    ├── FullLogsViewRenderer.java      -> Scrollable system logs viewer
    └── TuiPanels.java                 -> tui4j styled panels
```

Input parsing, alternate-screen handling, resize events and rendering are provided by
`tui4j`; GateBridge does not ship a JNI terminal wrapper, native library or custom ANSI
escape parser.

### Event-Driven Screen Redraw Model

The TUI is driven by `tui4j`'s event runtime rather than a fixed polling render loop:

1. **Input/resize**: `tui4j` parses terminal input and resize signals.
2. **External refresh**: `TerminalUI.triggerRedraw()` sends `GateBridgeTuiApp.ExternalRefreshMsg`
   to the running `Program`, so background cluster/ping/telemetry updates refresh the
   view without a busy loop.
3. **Immutable snapshots**: renderers read `NodeView` snapshots instead of live mutable
   `ServerNode` fields, avoiding torn reads while ping/telemetry threads update state.

### System.out/System.err Redirection & Toggle Mode

- **Stream capture (`redirectSystemOut = true`)**: `PrintStreamFactory` wraps
  `System.out` and `System.err` into a thread-safe ring buffer so logs appear in the TUI
  log panel instead of corrupting the dashboard.
- **Detachable toggle mode**: the showcase can bootstrap gateways in the background
  while printing normal logs and attach the full-screen TUI on demand. Terminal raw mode
  and alternate screen handling are owned by `tui4j`.

### Thread display

The dashboard reports thread state from the JVM `ThreadMXBean` (application vs daemon
threads and total OS thread count at a point in time). This is an observation, not a
fixed guarantee; see "Thread Footprint Is Not Fixed" above.

---

## 7. Multi-JDK Source Overlay Build System

GateBridge supports **Java 17** and **Java 21** from a single Git codebase. Java 8
support (the `java/src-java8` overlay, `-Pjava8` profile and Java 8 CI jobs) was
removed because it was untested and carried a divergent proxy path. The minimum
supported runtime is Java 17.

### Overlay Architecture

- **Java 21 base (`java/src`)**: default build (`-Pjava21`, active by default) with
  virtual threads, records, pattern matching and the full feature set.
- **Java 17 overlay (`java/src-java17`)**: targeted replacements for virtual-thread
  concurrency (`ThreadManager`) using bounded platform-thread pools. The
  `source-overlay-plugin` copies the base sources to
  `target/generated-sources/overlay` and applies the Java 17 overlay during
  `generate-sources` for the `java17` profile.
- **TUI sources (`java/src-tui`)**: shared by both profiles; `tui4j` is added as a
  dependency and source root by the `java17`/`java21` profiles.

### Build Pipeline Flow

1. `mvn -B clean verify` (default) compiles Java 21 sources, runs unit tests and ITs,
   and checks coverage/checkstyle.
2. `mvn -B clean verify -Pjava17` applies the Java 17 overlay, sets
   `maven.compiler.release=17`, and runs the test suite on a JDK 17 runtime in CI.
3. `mvn -B package` also builds the shaded executable
   `target/gatebridge-core-1.4.9-release-edge.jar` (`Main-Class:
   hexacloud.cli.EdgeMain`); `BenchMain`/`infra/benchmark` and `tui4j` are excluded from
   the runnable artifact.

### Java 17 Overlay Build

```bash
mvn -B clean package -Pjava17 -DskipTests
javap -v target/classes/hexacloud/core/utils/concurrent/ThreadManager.class | grep "major version"
# major version: 61 (Java 17)
```

The base Java 21 build reports major version 65. See
[Build, CI and Release Workflow](build-workflow.md) for the GitHub Actions jobs
(`ci.yml`, `release.yml`, `bench-image.yml`) and JitPack configuration.

---

## 8. Contributor Architecture Rules & Standards

To maintain framework performance, memory boundaries, and cross-JDK portability, all contributors must adhere to the following core architectural rules:

### Zero Magic Numbers Rule

Hardcoded numeric literals and literal string escape sequences are strictly prohibited in business and transport logic:
1. **Network & System Constants**: All default ports, offsets, timeouts, socket backlog depths, buffer sizes, and memory limits must be defined in `hexacloud.core.config.ClusterConfig`:
   ```java
   // FORBIDDEN:
   serverSocket = new ServerSocket(3000);
   byte[] buffer = new byte[8192];

   // REQUIRED:
   serverSocket = new ServerSocket(ClusterConfig.DEFAULT_SERVER_PORT);
   byte[] buffer = new byte[ClusterConfig.DEFAULT_BUFFER_SIZE];
   ```
2. **UI & ANSI Constants**: All terminal colors, panel focus identifiers, view indexes, and rendering loop delays must be defined in `hexacloud.core.tui.TuiConstants`:
   ```java
   // FORBIDDEN:
   System.out.print("\033[32m");

   // REQUIRED:
   System.out.print(TuiConstants.GREEN);
   ```

### Non-Blocking Loom Execution Standards

1. **Virtual Thread Utility Usage**: Never invoke `new Thread(...)` or manual OS thread factories for background tasks. Always use `ThreadManager.startVirtual("WorkerName", runnable)`.
2. **No Synchronized I/O Locks**: Never use `synchronized` keyword blocks around network I/O, socket reads/writes, or sleep operations to prevent carrier thread pinning. Use `ReentrantLock` or atomic primitives (`AtomicInteger`, `AtomicReference`).
3. **Bounded Memory Allocation**: Long-lived proxy buffers must be bounded (for example the per-connection reusable buffers in `PooledHttpProxyClient` and the bounded `TcpProxyTransport.BUFFER_POOL`) to prevent Out-Of-Memory errors during high-throughput bursts.

### Clean Port Interface Decoupling

1. **Package Dependency Hierarchy**:
   - `hexacloud.core.*` classes MUST NEVER import from `hexacloud.infra.*`.
   - Core domain models must interact with network infrastructure exclusively through interfaces defined in `hexacloud.core.ports.*`.
2. **Interchangeable Adapters**: Transports must be completely decoupled from domain controllers. A `RouteController` must function identically regardless of whether the incoming request arrived via Telnet, Undertow HTTP, or raw TCP.

### Thread-Safe State Persistence Standards

1. **Batch Persistence Mode**: When mutating multiple nodes or clusters in sequence, always acquire the cluster `ReentrantLock` and enable batch mode (`batchMode = true`) to prevent repetitive disk I/O flushes:
   ```java
   cluster.lock();
   try {
       cluster.setBatchMode(true);
       // Mutate multiple nodes in memory
   } finally {
       cluster.setBatchMode(false);
       cluster.saveState(); // Commit single O(1) batch write to disk
       cluster.unlock();
   }
   ```
2. **Secret Exclusion**: Never serialize sensitive credentials, tokens, or private keys to `.state/*.properties` disk files. Secrets are runtime-only and must be supplied via environment variables, code configuration, or external vaults.

### Multi-Level Benchmark Suite & Performance Tooling

GateBridge includes a built-in, Loom-native benchmark engine (`hexacloud.infra.benchmark.BenchmarkRunner`) for load generation and throughput verification across all supported gateway protocols without requiring external benchmarking tools like ApacheBench or wrk.

#### CLI Wrapper Script (`scripts/benchmark.sh`)

Developers and CI automation invoke the benchmark suite via the executable wrapper script:

```bash
./scripts/benchmark.sh [--mode=quick|stress] [--protocol=http|tcp|ws|telnet|all] [--target=URL]
```

#### Execution Modes (`--mode`)
- **`quick`** (Default): High-speed smoke test running 100 concurrent virtual threads for 5 seconds to verify server responsiveness and transport health under load.
- **`stress`**: Step-based capacity profiling that progressively ramps up virtual thread concurrency across 8 steps (`100, 500, 1000, 2500, 5000, 10000, 25000, 50000` clients) for 10 seconds per step to discover maximum stable RPS throughput and bottlenecks.

#### Protocol Support (`--protocol`)
- **`http`**: Evaluates HTTP GET request/response throughput and latency.
- **`tcp`**: Evaluates L4 socket connect, echo payload transmission, and disconnect latency.
- **`ws`**: Evaluates WebSocket handshake and real-time frame transmission.
- **`telnet`**: Evaluates Telnet session creation and command execution loop performance.
- **`all`**: Runs benchmark sweeps across all four protocols sequentially.

#### Automated Stopping Criteria
During stress testing, the benchmark runner monitors runtime SLAs and automatically terminates the ramp-up sweep when either bottleneck condition occurs:
1. **Error Rate Limit**: Error rate exceeds **1.0%** of total requests.
2. **Latency Degradation**: 99th percentile (p99) latency exceeds **2,000 ms**.

Upon reaching a stopping threshold, the test halts immediately, records the last stable step as maximum throughput capacity, and formats a summary report.

#### Benchmark harnesses and packaging

- The **container harness** (`scripts/bench_docker.sh` + `docker-compose.bench.yml` +
  `Dockerfile.bench` + `BenchMain`) is canonical for published performance numbers:
  open-loop `wrk2`, isolated containers/cpusets, explicit profile, per-container CPU/RSS.
- The **in-JVM benchmark runner** (`hexacloud.infra.benchmark`) remains available for
  local/dev protocol checks (`scripts/benchmark.sh`) but is excluded from the library
  and edge JARs. `BenchMain` is also excluded from those JARs.
- The removed `fastPath` branch/flag was not reachable for `routeHost` routes; all
  traffic now flows through the same routing, filter chain and proxy pipeline.

---

## 9. Related Documentation

For specialized configuration guides, contract specifications, and component manuals, refer to the following documents:

- [Gateway Configuration & Usage Guide](gateway.md) — Configuring gateways, Ingress route rules, L7/L4 load balancing, and persistence.
- [Concurrency & ThreadManager API](thread-manager.md) — Comprehensive guide to Loom virtual threading and scheduling.
- [DevOps Terminal UI Guide](terminal-ui.md) — Navigation, shortcuts, tui4j structure, and headless mode.
- [Event-Driven TUI Architecture](event-driven-tui.md) — Deep dive into semaphore-driven rendering and event propagation.
- [Custom Events API](events.md) — Typed event records, `@Subscribe` handlers, and global interceptors.
- [Framework Extensibility & Filters](framework-extensibility.md) — Custom HTTP filter chain, `@Order`, and route controllers.
- [Logging Subsystem & Adapters](logging.md) — Log redirection, TUI logging ring buffers, and custom adapters.
- [Health Check API Contracts](ping-api-contract.md) — Telemetry formats and multi-protocol ping contracts.
- [Build, CI and Release Workflow](build-workflow.md) — Java 17/21 profiles, source overlay, GitHub Actions and JitPack.
- [Showcase Examples](examples.md) — Practical bootstrap patterns and complete application samples.
- [Contribution Guidelines](../CONTRIBUTING.md) — Code style, pull request guidelines, and workflow standards.
- [Branching Strategy](../BRANCHING.md) — Branch naming, commit conventions, and release procedures.
