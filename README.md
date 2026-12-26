# GateBridge

[![Java 17](https://img.shields.io/badge/Java-17-orange.svg)](https://openjdk.org/projects/jdk/17/)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![Build Status](https://img.shields.io/badge/Build-Maven-blue.svg)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

**A Java gateway for routing traffic to cluster servers and monitoring their health.**

GateBridge sits between clients and the servers running your application. It forwards HTTP requests and TCP connections to available servers, checks whether those servers are healthy, and can show their status and telemetry in a terminal dashboard. You can embed it in a Java application or run it as a standalone service (`gatebridge-core-<version>-edge.jar`). Java 17 and Java 21 are supported; the default build targets Java 21 (virtual threads) and the Java 21/17 profiles are built through a source overlay.

Use GateBridge when you want one place to direct traffic across several Java-compatible backend services and see which servers are available. The sections below explain its transports, routing, monitoring, and extension points.

---

## 🚀 Key Framework Services & Capabilities

GateBridge offers a complete suite of modular internal services designed to run on resource-constrained environments:

### 1. Multi-Protocol Gateway Transports (`ServerManager`)
The framework can run four independent network services concurrently on a single base port:
*   **Telnet Server:** High-speed line-based command execution port using raw sockets.
*   **HTTP REST Server:** Exposes JSON APIs for metrics, cluster node lists, and control loops (runs on `base_port + 1`).
*   **WebSocket Stream Server:** Pushes real-time JSON event streams (telemetry updates, node status changes) to clients (runs on `base_port + 2`).
*   **TCP Proxy Load-Balancer:** Raw Layer 4 network load-balancer tunneling bytes bidirectionally to active cluster nodes using virtual threads (runs on `base_port + 3`).

**Multi-Protocol Gateway Flow:**
This diagram illustrates how the `ServerManager` listens on the base physical port and dispatches connections concurrently and independently.

```mermaid
graph TD
    %% Nodes and Connections
    Client([Clients / Administrators]) -->|Connect| SM[ServerManager]
    
    subgraph GB [GateBridge Engine]
        SM -->|Base Port| Telnet[Telnet Server]
        SM -->|Base Port + 1| HTTP[HTTP Server & L7 Proxy]
        SM -->|Base Port + 2| WS[WebSocket Stream Server]
        SM -->|Base Port + 3| TCP[TCP Proxy L4 Load Balancer]
        
        Telnet -->|Execute Commands| TUI[DevOps TUI / CLI]
        
        HTTP -->|1. Thread-Safe Round Robin| RR{Active Node?}
        
        WS -->|Real-Time JSON Push| ClientWS([WebSocket Clients])
    end
    
    subgraph Cluster [Cluster Nodes]
        RR -->|2. Proxy HTTP Request| ActiveNode[Target HTTP Node]
        ActiveNode -->|3. Chunked Response + Telemetry Headers| HTTP
        
        TCP <-->|Bidirectional Byte Tunnel| ActiveTCPNode[Target TCP Node]
    end

    HTTP -->|4. Chunked Response| Client
    TCP <-->|Stable L4 Stream| Client

    %% Styles
    classDef cluster fill:#1e1e2e,stroke:#cdd6f4,stroke-width:2px,color:#cdd6f4;
    classDef service fill:#313244,stroke:#f5c2e7,stroke-width:2px,color:#cdd6f4;
    classDef client fill:#45475a,stroke:#89b4fa,stroke-width:1px,color:#cdd6f4;
    classDef target fill:#313244,stroke:#a6e3a1,stroke-width:2px,color:#cdd6f4;

    %% Apply Styles
    class Client,ClientWS client;
    class SM,Telnet,HTTP,WS,TCP,TUI,RR service;
    class ActiveNode,ActiveTCPNode target;
    class GB,Cluster cluster;

```

### 2. Layer 7 HTTP Reverse Proxy Load-Balancer

The HTTP REST Server (on `base_port + 1`) acts as a Layer 7 reverse proxy. When a client requests `/clusters/{clusterName}/{path}`, GateBridge automatically:

* Resolves the target cluster and selects an online node using thread-safe, overflow-safe Round-Robin index selection.
* Proxies the HTTP method, headers, and body, streaming the response back using chunked transfer encoding (`Transfer-Encoding: chunked`) to avoid memory-buffering OOM vulnerabilities.
* Passively measures connection latency and extracts CPU/RAM telemetry from response headers (`X-Telemetry-CPU`, `X-Telemetry-RAM`) to update node metrics dynamically.

**L7 Reverse Proxy & Passive Telemetry Extraction Flow:**

```mermaid
graph TD
    %% Nodes and Connections
    Client([Client Request]) -->|HTTP request to L7 endpoint| UT[Undertow Server]
    
    subgraph Engine [Gateway Request Processor]
        UT --> Worker[Dispatch to Worker / Virtual Thread]
        
        Worker -->|Apply Filter Chain| FC[Chain: IP -> Rate-Limit -> Token Auth]
        FC -->|Resolve Cluster| RR{Round Robin Active Node Selection}
        
        RR -->|L7 Stream Proxying| Fwd[Forward via Pooled Upstream Socket]
    end

    subgraph NodeGroup [Target Node]
        Fwd -->|Execute Route| Node[Cluster Active Node]
        Node -->|Return Response + Telemetry Headers| Fwd
    end

    Fwd -->|Extract X-Telemetry-CPU & RAM| Telemetry[Update Cluster Node Telemetry Map]
    Fwd -->|Stream Chunked Response| Client

    %% Styles
    classDef cluster fill:#1e1e2e,stroke:#cdd6f4,stroke-width:2px,color:#cdd6f4;
    classDef step fill:#313244,stroke:#f5c2e7,stroke-width:2px,color:#cdd6f4;
    classDef client fill:#45475a,stroke:#89b4fa,stroke-width:1px,color:#cdd6f4;
    classDef node fill:#313244,stroke:#a6e3a1,stroke-width:2px,color:#cdd6f4;

    %% Apply Styles
    class Client client;
    class UT,Worker,FC,RR,Fwd,Telemetry step;
    class Node node;
    class Engine cluster;
    class NodeGroup cluster;

```

### 3. Layer 4 TCP Tunneling Load-Balancer

The TCP Proxy (on `base_port + 3`) performs raw layer 4 connection load-balancing, forwarding TCP streams bidirectionally using virtual threads. It supports robust TCP half-close sequences via output shutdown, preserving active connections while recovering immediately on EOF or socket errors.

### 4. Concurrency (`ThreadManager`)

On the default Java 21 build, GateBridge uses **Virtual Threads (Loom)** for blocking
I/O and scheduled tasks (`ThreadManager`). The Java 17 overlay substitutes bounded
platform-thread pools. There is **no fixed OS thread count**: the JVM, GC, Undertow
IO/worker threads, enabled transports, ping scheduler and carrier pool all contribute.
See [Concurrency & ThreadManager](docs/thread-manager.md) and
[Monitoring](docs/operations/monitoring.md).

### 5. Customizable Route Controllers & Routing Resolution Flow

Expose new cluster commands and REST/Telnet APIs dynamically. Developers create classes implementing `RouteController` and annotate target handler methods with `@RouteMapping`:

```java
public class MyCustomController implements RouteController {
    @RouteMapping("HELLO")
    public void sayHello(String args, PrintWriter out) {
        out.println("Hello, " + (args.isEmpty() ? "World" : args));
    }
}

```

At startup, GateBridge scans the classpath and registers these mapped commands automatically.

**Routing & Ingress Route Rules Resolution Flow:**
This diagram shows how incoming HTTP requests are normalized and resolved with local route precedence to prevent shadowing by Ingress wildcard rules:

```mermaid
graph TD
    %% Nodes and Connections
    Req([HTTP Request]) --> Peel{Starts with /v1/ or /v1?}
    Peel -->|Yes| Normal[Normalize: Strip Prefix]
    Peel -->|No| Normal
    
    Normal --> LocalCheck{Is Local Route?<br/>registry.getRoutes.containsKey}
    LocalCheck -->|Yes| ExecLocal[Execute Local Handler]
    
    LocalCheck -->|No| LegacyCheck{Starts with /clusters/?}
    LegacyCheck -->|Yes| LegacyRoute[Extract Target Cluster & Subpath]
    LegacyCheck -->|No| IngressRules{Match Ingress RouteRules?}
    
    IngressRules -->|Yes| IngressRoute[Route to matched Rule Cluster]
    IngressRules -->|No| Return404[Return 404 Not Found]
    
    LegacyRoute --> LB[Round-Robin Balancer]
    IngressRoute --> LB
    
    LB --> Filter{Exclude telemetryOnly<br/>and status != ONLINE?}
    Filter -->|Yes| Forward[Forward Request to Active ServerNode]
    Filter -->|No Active Nodes| Return503[Return 503 Service Unavailable]

    %% Styles
    classDef step fill:#1e1e2e,stroke:#cdd6f4,stroke-width:1px,color:#cdd6f4;
    classDef decision fill:#313244,stroke:#f5c2e7,stroke-width:2px,color:#cdd6f4;
    classDef action fill:#313244,stroke:#a6e3a1,stroke-width:2px,color:#cdd6f4;
    classDef error fill:#313244,stroke:#f38ba8,stroke-width:2px,color:#cdd6f4;

    class Req step;
    class Peel,LocalCheck,LegacyCheck,IngressRules,Filter decision;
    class Normal,LegacyRoute,IngressRoute,LB action;
    class ExecLocal,Forward action;
    class Return404,Return503 error;
```

### 6. Custom Events Subsystem & Telemetry Event Dispatch Flow

GateBridge supports typed custom events using simple Java `record` declarations:

```java
// Define a custom event payload
public record OrderProcessedEvent(String orderId, double amount) implements Event {}

// Create a listener controller
public class OrderListener implements EventController {
    @Subscribe
    public void onOrderProcessed(OrderProcessedEvent event) {
        System.out.println("Processing order: " + event.orderId());
    }
}

```

Listeners are autodiscovered on startup and bound to the global Event Bus.

**Custom Events Subsystem Flow:**
This diagram shows how custom events are published, intercepted for auditing, and dispatched concurrently to autodiscovered listeners using Loom's lightweight virtual threads:

```mermaid
graph TD
    %% Nodes and Connections
    Producer([Event Producer]) -->|Publish Event| EB[ClusterEventBusManager]
    
    subgraph PubSub [Asynchronous Event Dispatcher]
        EB -->|1. Intercept Event| Interceptors[Global Event Interceptors]
        EB -->|2. Concurrent Dispatch| VT[Loom Virtual Thread Executor]
        
        VT -->|Invoke @Subscribe| HandlerA[EventController A Handler]
        VT -->|Invoke @Subscribe| HandlerB[EventController B Handler]
    end

    Interceptors -->|Audit Log / Metrics| Audit[(Audit Log / Console)]

    %% Styles
    classDef step fill:#1e1e2e,stroke:#cdd6f4,stroke-width:1px,color:#cdd6f4;
    classDef processor fill:#313244,stroke:#f5c2e7,stroke-width:2px,color:#cdd6f4;
    classDef action fill:#313244,stroke:#a6e3a1,stroke-width:2px,color:#cdd6f4;

    class Producer step;
    class EB,VT processor;
    class Interceptors,HandlerA,HandlerB,Audit action;
```

**Showcase Application Custom Routes and Listeners Flow:**
This diagram illustrates the custom event listeners and custom routes defined in the reference [Main.java](java/src/hexacloud/application/Main.java) showcase:

```mermaid
graph TD
    %% Nodes and Connections
    subgraph CustomApp [Main Application Demo Showcase]
        subgraph Routes [DemoRouteController - Custom Routes]
            HELLO[Route: HELLO] -->|Returns| HelloResp["HELLO FROM MINIMAL APPLICATION ROUTE!"]
            SYSINFO[Route: SYSTEM_INFO] -->|Returns| SysInfoResp["GateBridge Status: ACTIVE + CPU Info"]
        end
        
        subgraph Events [DemoEventController - Custom Listeners]
            DevEvent[DeveloperCustomEvent] -->|Subscribe| H1[onDeveloperEvent]
            StatusEvent[NodeStatusChanged] -->|Subscribe| H2[onNodeStatusChanged]
            TelemEvent[NodeTelemetryUpdated] -->|Subscribe| H3[onNodeTelemetryUpdated]
            SubEvent[NodeEventSubmitted] -->|Subscribe| H4[onNodeEventSubmitted]
            
            H1 -->|stdout| Log1["[EVENT] Developer Custom Event Received: ..."]
            H2 -->|stdout| Log2["[EVENT] Node Status Changed -> Host: ..."]
            H3 -->|stdout| Log3["[EVENT] Telemetry Updated for Node: ..."]
            H4 -->|stdout| Log4["[EVENT] Custom Node Event -> Host: ..."]
        end
    end

    %% Styles
    classDef step fill:#1e1e2e,stroke:#cdd6f4,stroke-width:1px,color:#cdd6f4;
    classDef custom fill:#313244,stroke:#f5c2e7,stroke-width:2px,color:#cdd6f4;
    classDef output fill:#313244,stroke:#a6e3a1,stroke-width:2px,color:#cdd6f4;

    class HELLO,SYSINFO,DevEvent,StatusEvent,TelemEvent,SubEvent custom;
    class H1,H2,H3,H4 custom;
    class HelloResp,SysInfoResp,Log1,Log2,Log3,Log4 output;
    class CustomApp,Routes,Events step;
```


### 7. Dynamic Autodiscovery Engine (Zero Configuration)

Eliminates manual bootstrapping:

* **Route Auto-Discovery:** Automatically scans the classpath for classes implementing `RouteController` and registers their mappings.
* **Event Auto-Discovery:** Automatically scans the classpath for classes implementing `EventController` and binds `@Subscribe` handlers.
* **Package-Scoped Scanning:** Restricts classpath scanning to the main application package to maintain sub-millisecond startup times.

### 8. Hierarchical Configuration Resolution & Lazy Caching (`EnvLoader`)

`EnvLoader` implements the **12-Factor App** guidelines for externalized configuration. It searches variables in a strict order of precedence (System/Env Overrides > Classpath > CWD) and caches the resolved values in a thread-safe `ConcurrentHashMap` to achieve sub-microsecond lookups without CPU waste.

```mermaid
graph TD
    %% Nodes and Connections
    App[Gateway / Node Request] -->|EnvLoader.get key| CacheCheck{Key in configCache?}
    
    subgraph Resolution [Lazy Resolution Engine]
        CacheCheck -->|No - Cache Miss| EnvVar{1. System.getenv / System.getProperty?}
        EnvVar -->|Found| SaveCache[Save to configCache]
        EnvVar -->|Not Found| PropFile{2. Classpath / CWD .properties File?}
        PropFile -->|Found| SaveCache
        PropFile -->|Not Found| DefaultVal[3. Apply defaultVal parameter]
        DefaultVal --> SaveCache
    end
    
    CacheCheck -->|Yes - Cache Hit| ReturnCached[Return String Value]
    SaveCache --> ReturnCached
    ReturnCached --> End([Execution Flow])

    %% Styles
    classDef cluster fill:#1e1e2e,stroke:#cdd6f4,stroke-width:2px,color:#cdd6f4;
    classDef process fill:#313244,stroke:#f5c2e7,stroke-width:2px,color:#cdd6f4;
    classDef io fill:#45475a,stroke:#89b4fa,stroke-width:1px,color:#cdd6f4;
    classDef cache fill:#313244,stroke:#a6e3a1,stroke-width:2px,color:#cdd6f4;

    %% Apply Styles
    class App,End io;
    class CacheCheck,ReturnCached cache;
    class EnvVar,SaveCache,PropFile,DefaultVal process;
    class Resolution cluster;

```

### 9. Programmatic Fluent API & Nested Node Builders

Configure gateways and nodes programmatically without properties files:

```java
// Create a named Gateway for a named Cluster
GatewayBuilderPort builder = GatewayFactory.createGateway("gateway-1", "my-cluster")
    .port(3000)
    .requireToken(true, "secret-token")
    .rateLimit(100, 60)
    .allowedIps("127.0.0.1")
    .enableTcpProxy(true); // Enable L4 TCP proxy load-balancing

// Configure Cluster Routing Mode
builder.getCluster().setRoutingMode(Cluster.RoutingMode.HYBRID);

// Register a named node using the fluent builder
builder.registerNode("node-a", "http://node-a", 8080)
    .pingEnabled(true)
    .pingPath("/healthz")
    .pingHeader("Authorization", "Bearer token-abc")
    .register();

// Start listeners and explicitly launch health check pings
RunningGatewayPort gateway = builder.listen().startPingScheduler();

```

### 10. Thread-Safe Batch-Mode State Persistence (`Cluster` & `ClusterStatePersistence`)

GateBridge prevents concurrent data corruption (*Race Conditions*) and high disk I/O latency bottlenecks during batch node operations (e.g., toggling 100 servers). By acquiring a `ReentrantLock` and setting `batchMode = true`, it updates memory structures instantly and commits to the local properties file only once at the end.

```mermaid
sequenceDiagram
    autonumber
    actor Admin as Devops Administrator
    participant C as Cluster (ReentrantLock)
    participant CSP as ClusterStatePersistence
    participant Disk as Disk Storage (*-state.properties)

    Admin->>C: toggleAllServers(start = true/false)
    Note over C: Acquire Lock to prevent Race Conditions
    C->>C: set batchMode = true
    
    loop For Each Node in Cluster
        C->>C: updateNodeStatusInMemory()
        Note over C, CSP: saveState() is bypassed during batchMode
    end
    
    C->>C: set batchMode = false
    C->>CSP: saveState() (Explicit Call)
    CSP->>Disk: Write Single Batch Update (O(1) I/O Write)
    Note over C: Release Lock
    C-->>Admin: Success Response

```

### 11. Asynchronous Health Ping Scheduler

* Decoupled node monitoring via real health checks for HTTP, TCP, WebSocket (handshake), UDP (request/response) and gRPC (`grpc.health.v1.Health/Check`).
* Supports custom ping paths, custom headers, and external/internal node flags.
* Dispatches lifecycle event bus triggers immediately on node status transitions.

### 12. Global Event Bus & Interceptor Subsystem

* Lightweight, high-performance publish-subscribe event system.
* Exposes **Global Event Interceptors** to capture, audit, or log all dispatched events globally, providing real-time hooks for logging and metrics.

**Event Bus & Telemetry Dispatch Flow:**
Demonstrates how the asynchronous ping scheduler (`ThreadPingScheduler`) triggers the multi-protocol adapter and distributes data through the event bus without blocking execution or generating unnecessary event flooding.

```mermaid
sequenceDiagram
    autonumber
    participant TPS as ThreadPingScheduler
    participant MPA as MultiProtocolPingAdapter
    participant Node as Cluster Node
    participant EB as ClusterEventBusManager
    participant TUI as DevOps TUI Dashboard
    participant WS as WebSocket Server
    participant Interceptors as Global Event Interceptors

    rect rgb(30, 30, 46)
        Note over TPS, Node: Asynchronous Health Check Cycle (Project Loom)
        loop Ping Interval (Seconds)
            TPS->>MPA: fetchPingAsync(clusterName, node)
            MPA->>Node: Physical Ping (HTTP / TCP / WebSocket / UDP / gRPC)
            Node-->>MPA: Return Telemetry / Status Payload
            MPA-->>TPS: Deliver PingResult (Status, Telemetry)
        end
    end

    rect rgb(49, 50, 68)
        Note over TPS, Interceptors: Event Processing & Distribution (Pub/Sub)
        
        alt Status Transition (e.g. ONLINE <-> OFFLINE)
            TPS->>EB: dispatch(NodeStatusChanged)
        end

        alt New Telemetry Available (hasTelemetry)
            TPS->>EB: dispatch(NodeTelemetryUpdated)
        end

        par Concurrent Dispatch
            EB->>TUI: Update Metrics Dashboard & Event Feed
        and
            EB->>WS: Broadcast JSON Payload to Connected Clients
        and
            EB->>Interceptors: Capture Event for Global Auditing / Logging
        end
    end

```

### 13. Source Overlay Build (Java 17 / Java 21)

The `source-overlay-plugin` merges the Java 21 base sources with the Java 17
compatibility overlay during `generate-sources` for the `-Pjava17` profile. The default
`-Pjava21` profile compiles `java/src` directly. Java 8 support was removed; the minimum
runtime is Java 17. See [Build Workflow](docs/build-workflow.md).

### 14. DevOps Terminal UI Dashboard (TUI)

Optional operator dashboard built on `tui4j` (`java/src-tui`; excluded from the
headless `-edge.jar`):

* **Live Metrics:** system resources monitor (RAM, CPU, and observed thread counts).
* **Thread Classification:** shows application vs daemon OS threads at a point in time;
  the thread count is not fixed and grows with Undertow/executor configuration.
* **Recent Events Feed:** dispatched system and custom events with relative timestamps.
* **Log Redirection:** optionally redirects `System.out`/`System.err` into the TUI log panel.
* **Toggle Mode:** detach/reattach the dashboard while the gateway keeps running.

See [Terminal UI Guide](docs/terminal-ui.md) and [Event-Driven TUI](docs/event-driven-tui.md).

---

## 📦 Project Structure

* `java/src/hexacloud/cli/EdgeMain.java` — Headless production entrypoint (env `GB_*` config, `--health`/`--ready`/`--help`) packed into `gatebridge-core-<version>-edge.jar`.
* `java/src/hexacloud/application/Main.java` — Showcase application with the optional TUI (token from `GATEBRIDGE_TUI_TOKEN`).
* `java/src/hexacloud/application/BenchMain.java` — Benchmark-only gateway/upstream role for the container harness; excluded from runtime JARs.
* `java/src/hexacloud/core/ports/` — Ports/adapters boundaries (`GatewayBuilderPort`, `RunningGatewayPort`, ...).
* `java/src-tui/hexacloud/core/tui/` — Optional tui4j dashboard (shared by Java 17/21 builds).
* `java/src/hexacloud/core/utils/concurrent/ThreadManager.java` — Virtual-thread utility (bounded platform-thread fallback in `java/src-java17`).

---

## 🚀 Quickstart

### Standalone edge gateway (recommended for deployment)

```bash
mvn -DskipTests package
GB_BASE_PORT=4000 \
GB_UPSTREAMS=127.0.0.1:3001 \
GB_PROFILE=BALANCED_1GB \
java -Xms256m -Xmx512m -jar target/gatebridge-core-1.4.9-release-edge.jar
```

Start an upstream on port `3001` (for example `python3 -m http.server 3001` or your
service), then probe and proxy:

```bash
curl -fsS http://127.0.0.1:4001/health
curl -fsS http://127.0.0.1:4001/ready
curl -fsS http://127.0.0.1:4001/proxy/hello
```

Configuration is through `GB_*` environment variables (see
[docs/deployment.md](docs/deployment.md)). To enable the token-protected management
listener (`/v1/*`, `/metrics`), set `GB_ADMIN_TOKEN` (and optionally
`GB_ADMIN_HOST`/`GB_ADMIN_PORT`).

### DevOps TUI showcase

Compile and start the interactive terminal console (development showcase):

```bash
./show_case/run.sh
```

### Benchmarks

Published open-loop container measurements and methodology:
[Benchmarks](docs/benchmarks/README.md). The canonical harness is
`scripts/bench_docker.sh` (`wrk2`, isolated containers, explicit `GB_PROFILE`);
`scripts/bench_compare.sh` runs the same-host side-by-side comparison against
Spring Cloud Gateway and nginx (`docker-compose.compare.yml`).

---

## 📖 Documentation

Review the detailed module guides:

*   [Overview](docs/index.md#overview)
*   [Deployment Guide](docs/deployment.md)
*   [Gateway & Node Configurations](docs/gateway.md)
*   [Terminal UI Dashboard Guides](docs/terminal-ui.md)
*   [Concurrency & ThreadManager API](docs/thread-manager.md)
*   [Custom Events API](docs/events.md)
*   [Framework Extensibility Guide](docs/framework-extensibility.md)
*   [Examples & Client Showcase](docs/examples.md)
*   [Operations: Monitoring](docs/operations/monitoring.md) and [Observability](docs/operations/observability.md)
*   [Build, CI & Release](docs/build-workflow.md)
*   [Benchmarks & Reference Run](docs/benchmarks/README.md)

---

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE).

---

Created and maintained by the GateBridge Open Source Team (watashi00 | Rodrigo).
