# Operations — Observability

Distributed tracing, request correlation, and thread visibility for GateBridge.

---

## 1. Distributed traces

GateBridge produces traceable events through the core event bus; trace export is implemented by **enterprise extensions** (`gatebridge-enterprise`), which subscribe to `ClusterEventBusManager` to stream distributed traces via OpenTelemetry.

### Trace sources in core
- `ClusterEventBusManager` (`hexacloud.core.cluster.event.ClusterEventBusManager`) dispatches typed events:
  - `NodeStatusChanged` — node moved ONLINE/OFFLINE
  - `NodeTelemetryUpdated` — node CPU/RAM/latency refreshed
  - `NodeEventSubmitted` — push telemetry received
  - `NodeDeregistered` — node removed
- `ReverseProxyService` measures connection latency per proxied request and updates node telemetry.
- `DebugUtils` emits structured lifecycle logs (`DEBUG`/`INFO`/`WARN`/`ERROR`) via SLF4J.

### Enterprise trace export (gatebridge-enterprise)
- **OpenTelemetry** exporter: spans for node health checks, proxy hops, and telemetry pushes; exported to your OTel collector/backend.
- Correlate spans across gateway, proxy, and backend node using the request ID carried in `X-Forwarded-*` headers.

> The open-source core defines the events and headers; it does not ship an OTel SDK or exporter.

**Reference:** `docs/architecture.md` (Cloud Telemetry Exporters), `docs/operations/monitoring.md`.

---

## 2. Request correlation via X-Forwarded-*

`ReverseProxyService` (`java/src/hexacloud/infra/server/ReverseProxyService.java`) auto-injects traceability headers on every proxied request:

| Header | Meaning |
|--------|---------|
| `X-Forwarded-For` | Client IP, appended to any existing list |
| `X-Forwarded-Proto` | Scheme of the client connection (`http`) |
| `X-Forwarded-Host` | Original target Host header |

Header normalization is handled inside `ReverseProxyService` (`appendHeader`) and `PooledHttpProxyClient`, which filters hop-by-hop headers and rebuilds `Connection`/`Content-Length` framing for the upstream request.

Passive telemetry headers returned by backend nodes are also harvested to update node state:

| Header | Meaning |
|--------|---------|
| `X-Telemetry-CPU` | Node CPU usage |
| `X-Telemetry-RAM` | Node RAM usage |

### Correlation recipe
1. Ingest access logs from the gateway (`base_port + 1`) and backend nodes.
2. Join on `X-Forwarded-For` (client IP) + `X-Forwarded-Host` + timestamp.
3. Extend the trace ID into the OpenTelemetry span context so a single client request can be followed from gateway ingress through L7/L4 proxy to the backend node and back.
4. Filter on `502 Bad Gateway` responses and `gatebridge_http_errors_total` spikes to isolate failing upstream hops.

**Reference:** `docs/gateway.md` (Traceability Headers), `java/src/hexacloud/infra/server/ReverseProxyService.java`, `java/src/hexacloud/core/utils/network/PooledHttpProxyClient.java`.

---

## 3. Threads

GateBridge has **no fixed OS-thread count**. The thread footprint depends on the JVM,
GC, Undertow IO/worker threads (derived from available processors and cpuset), enabled
transports, the ping scheduler and the virtual-thread carrier pool on Java 21. On the
Java 17 overlay, `newVirtualThreadPool()` is a bounded platform-thread pool (see
`docs/thread-manager.md`).

### Ping scheduler threads
`ThreadPingScheduler` uses
`ThreadManager.newScheduledThreadPool(ClusterConfig.SCHEDULER_THREAD_POOL_SIZE, "ping-scheduler-")`
where `SCHEDULER_THREAD_POOL_SIZE = 1`. The single scheduler task runs all node health
checks at the configured interval (`DEFAULT_PING_INTERVAL_SECONDS = 5s`).

### Monitoring thread count
- Check OS thread count with `jcmd <pid> Thread.print`, `ps -L` or
  `/proc/<pid>/status`; compare against the expected Undertow/executor configuration.
- A growing count over time with flat load signals a thread leak; a missing
  `ping-scheduler-` thread means `stopPingScheduler()` was called or the scheduler
  failed.
- TUI rendering is single-threaded through tui4j; background threads (ping scheduler,
  network listeners) publish immutable `NodeView` snapshots so draws do not race.

### Alerts
- Thread count grows monotonically with flat traffic — investigate leaks.
- No ping events for `2 × interval` — scheduler stopped or stuck.
- `/ready` returns 503 or `gatebridge_ready 0` — data listener not ready.

**Reference:** `docs/thread-manager.md`, `java/src/hexacloud/core/utils/concurrent/ThreadManager.java`, `java/src/hexacloud/infra/network/ThreadPingScheduler.java`, `java/src/hexacloud/core/config/ClusterConfig.java`, `java/src-tui/hexacloud/core/tui/TerminalUI.java`.

---

## 4. Quick reference table

| Concern | Where to look | Key file |
|---------|---------------|----------|
| Exported metrics | `/metrics` (admin token), `/v1/*`, enterprise exporters | `GatewayMetrics.java`, `UndertowManagementTransport.java` |
| Request correlation | `X-Forwarded-For/Host/Proto`, `X-Telemetry-CPU/RAM` | `ReverseProxyService.java`, `PooledHttpProxyClient.java` |
| Traces | `ClusterEventBusManager` events → OTel exporter | `ClusterEventBusManager.java` |
| Thread count | JVM/OS monitor (no fixed number) | `ThreadManager.java`, `ThreadPingScheduler.java` |
| Alert thresholds | `failureThreshold=3`, `recoveryThreshold=2`, interval `5s` | `ClusterConfig.java`, `ThreadPingScheduler.java` |
