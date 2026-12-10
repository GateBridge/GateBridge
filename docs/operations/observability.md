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

`ReverseProxyService` (`java/src/hexacloud/infra/network/ReverseProxyService.java`) auto-injects traceability headers on every proxied request:

| Header | Meaning |
|--------|---------|
| `X-Forwarded-For` | Client IP, appended to any existing list |
| `X-Forwarded-Proto` | Scheme of the client connection (`http`) |
| `X-Forwarded-Host` | Original target Host header |

Header normalization is centralized in `HttpHeaderUtils` (`java/src/hexacloud/core/utils/network/HttpHeaderUtils.java`), which reads existing values and rebuilds them on the outgoing request.

Passive telemetry headers returned by backend nodes are also harvested to update node state:

| Header | Meaning |
|--------|---------|
| `X-Telemetry-CPU` | Node CPU usage |
| `X-Telemetry-RAM` | Node RAM usage |

### Correlation recipe
1. Ingest access logs from the gateway (`base_port + 1`) and backend nodes.
2. Join on `X-Forwarded-For` (client IP) + `X-Forwarded-Host` + timestamp.
3. Extend the trace ID into the OpenTelemetry span context so a single client request can be followed from gateway ingress through L7/L4 proxy to the backend node and back.
4. Filter on `502 Bad Gateway` + `cap503Requests` spikes to isolate failing upstream hops.

**Reference:** `docs/gateway.md` (Traceability Headers), `java/src/hexacloud/infra/server/ReverseProxyService.java`, `java/src/hexacloud/core/utils/network/HttpHeaderUtils.java`.

---

## 3. Thread metrics (9 fixed threads)

GateBridge runs on a fixed OS-thread footprint — spawning virtual workers via `ThreadManager.startVirtual()` does **not** increase the OS thread count.

| Count | Component |
|-------|-----------|
| 6 | Base JVM threads |
| 3 | Virtual-thread carrier threads managed by the ForkJoinPool |

The 3 carrier threads:

| Thread | Role |
|--------|------|
| `ForkJoinPool-1-worker-X` | Physical carrier running virtual thread code |
| `ForkJoinPool-1-delayScheduler` | Delayed tasks (`Thread.sleep()`) without locking platform threads |
| `VirtualThread-unblocker` | Wakes virtual threads parked on blocking socket E/S |

### Ping scheduler threads
`ThreadPingScheduler` uses `ThreadManager.newScheduledThreadPool(ClusterConfig.SCHEDULER_THREAD_POOL_SIZE, "ping-scheduler-")` where `SCHEDULER_THREAD_POOL_SIZE = 1`. The single scheduler thread runs all node health checks at the configured interval (`DEFAULT_PING_INTERVAL_SECONDS = 5s`).

### Monitoring thread count
- Check OS thread count via the DevOps TUI panel or standard OS monitor tools — expect exactly **9 threads**.
- A deviation (e.g. scheduler thread missing, new platform threads pinned) signals a thread leak or that `stopPingScheduler()` was called without restart.
- TUI rendering is single-threaded through `TuiEventLoop`; background threads (ping scheduler, network listeners) write to immutable `NodeView` snapshots to avoid race conditions during draws.

### Alerts
- `OSThreadCount != 9` — critical: thread pool or carrier pool degraded.
- No ping events for `2 × interval` — scheduler thread stuck or stopped.

**Reference:** `docs/thread-manager.md`, `java/src/hexacloud/core/utils/ThreadManager.java`, `java/src/hexacloud/infra/network/ThreadPingScheduler.java`, `java/src/hexacloud/core/config/ClusterConfig.java`, `java/src/hexacloud/core/tui/TuiEventLoop.java`.

---

## 4. Quick reference table

| Concern | Where to look | Key file |
|---------|---------------|----------|
| Exported metrics | `/v1/*`, enterprise exporters | `java/src/hexacloud/infra/benchmark/MetricsCollector.java` |
| Request correlation | `X-Forwarded-For/Host/Proto`, `X-Telemetry-CPU/RAM` | `ReverseProxyService.java`, `HttpHeaderUtils.java` |
| Traces | `ClusterEventBusManager` events → OTel exporter | `ClusterEventBusManager.java` |
| Thread count | TUI / OS monitor (expect 9) | `ThreadManager.java`, `ThreadPingScheduler.java` |
| Alert thresholds | `failureThreshold=3`, `recoveryThreshold=2`, interval `5s` | `ClusterConfig.java`, `ThreadPingScheduler.java` |
