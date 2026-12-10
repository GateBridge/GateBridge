# Operations — Monitoring

GateBridge exposes runtime telemetry through its built-in HTTP REST server, the push-based telemetry contract, the DevOps Terminal UI (TUI), and optional enterprise cloud telemetry exporters.

> **Enterprise extensions** — The Prometheus, Datadog, and OpenTelemetry exporters live in the private `gatebridge-enterprise` repository. They subscribe to the core `ClusterEventBusManager` to stream metrics and distributed traces. The open-source core does not ship a scraping endpoint out of the box; wire the exporters below to the `/v1/*` system API or to the event bus.

---

## 1. Network ports & scrape targets

GateBridge binds four transports on consecutive ports starting at `base_port` (configured via `GatewayBuilderPort.port()`):

| Transport | Port | Purpose |
|-----------|------|---------|
| Telnet | `base_port` | Line-based commands, telemetry push (`TELEMETRY`) |
| HTTP REST + L7 reverse proxy | `base_port + 1` | JSON system API, cluster metrics, proxy target |
| WebSocket stream | `base_port + 2` | Real-time JSON event push (telemetry, node status) |
| TCP proxy (L4) | `base_port + 3` | Raw TCP load-balanced tunneling |

**Reference:** `README.md` (§Multi-Protocol Gateway Transports), `docs/gateway.md`.

## 2. System API endpoints (`/v1/*`)

Internal management and telemetry endpoints are registered under the `/v1/` prefix:

- `GET /v1/clusters` — registered clusters and node lists
- `GET /v1/ping` — active health-check status
- `GET /v1/telemetry` — real-time node telemetry (CPU/RAM/latency)

Normalization strips the `/v1/` prefix before routing; these paths bypass auth when configured as public in `TokenAuthFilter`.

**Reference:** `docs/architecture.md` (System API Endpoints), `docs/gateway.md` (API Versioning & Auth Bypass).

## 3. Metrics exposed

The core collects operational counters through `MetricsCollector` (`java/src/hexacloud/infra/benchmark/MetricsCollector.java`), used by the benchmark clients (HTTP, WebSocket, Telnet, TCP):

| Metric | Type | Meaning |
|--------|------|---------|
| `totalRequests` | counter | Total proxied/benchmarked requests |
| `goodputRequests` | counter | Successful (2xx–3xx / success) requests |
| `cap503Requests` | counter | 502/503 Bad Gateway responses from failed upstream |
| `otherErrorRequests` | counter | Other failed requests |
| `errorPercentage` | gauge | `errorRequests / totalRequests * 100` |
| `goodputPercentage` | gauge | `goodputRequests / totalRequests * 100` |
| `percentileLatency(p)` | gauge | Latency percentile over latency buckets (ms) |
| `latencyBuckets[10002]` | histogram | Per-millisecond latency distribution |

Node-level telemetry (latency, `X-Telemetry-CPU`, `X-Telemetry-RAM`) is updated passively by `ReverseProxyService` and actively via the push telemetry hook:

- HTTP: `GET /clusters/<clusterName>/telemetry?host=<host>&port=<port>&cpu=<cpu>&ram=<ram>…`
- Telnet: `TELEMETRY <host> <port> cpu=<cpu> ram=<ram> …`

**Reference:** `docs/gateway.md` (Push-Based Passive Telemetry, Layer 7/4 proxy), `java/src/hexacloud/infra/network/ReverseProxyService.java`.

## 4. Collection intervals

| Source | Interval | Config |
|--------|----------|--------|
| Ping scheduler health checks | `DEFAULT_PING_INTERVAL_SECONDS = 5s` | `ClusterConfig` / `ThreadPingScheduler.setInterval()` |
| TUI dashboard refresh | periodic UI redraw | `TerminalUI` / `TuiEventLoop` |
| Benchmark metrics | per-request | `MetricsCollector.recordRequest(...)` |

**Reference:** `java/src/hexacloud/core/config/ClusterConfig.java`, `java/src/hexacloud/infra/network/ThreadPingScheduler.java`.

## 5. Integration with Prometheus / Datadog / OpenTelemetry

These are **enterprise extensions** (`gatebridge-enterprise`, not in this repo):

- **Prometheus** — scrape the metrics endpoint exposed by the exporter; map GateBridge counters (`totalRequests`, `errorPercentage`, `percentileLatency`) to Prometheus gauges/counters.
- **Datadog** — stream metrics and logs through the Datadog exporter/logging integration (SLF4J → Log4j2 → Datadog/Kibana).
- **OpenTelemetry** — distributed traces and request correlation via `X-Forwarded-*` headers; export traces and node telemetry to your OTel collector.

All exporters connect to the core `ClusterEventBusManager` (`hexacloud.core.cluster.event.ClusterEventBusManager`) and consume `ClusterEvent` records (`NodeStatusChanged`, `NodeTelemetryUpdated`, `NodeEventSubmitted`).

**Reference:** `docs/architecture.md` (Cloud Telemetry Exporters), `docs/logging.md` (Log4j2 → Kibana / Datadog).

## 6. Local visibility without enterprise exporters

Use the DevOps TUI (`java/src/hexacloud/core/tui/`) as the on-prem dashboard:

- `TerminalUiFactory.createTui(...).start()` — opens the dashboard showing system load, OS thread breakdown, cluster/node status, and recent logs.
- Exactly **9 OS threads** are shown at runtime (6 base JVM threads + 3 virtual-thread carrier threads: `ForkJoinPool-1-worker-X`, `ForkJoinPool-1-delayScheduler`, `VirtualThread-unblocker`).
- `DebugUtils` emits structured log lines (`DEBUG`/`INFO`/`WARN`/`ERROR`) visible in the TUI log panel and via SLF4J.

**Reference:** `docs/thread-manager.md`, `docs/terminal-ui.md`, `docs/logging.md`.
