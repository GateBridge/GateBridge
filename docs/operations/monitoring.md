# Operations — Monitoring

GateBridge exposes local health, readiness, Prometheus metrics, a token-protected
management API, the DevOps TUI and structured logs. The health/metrics surface is
built into the open-source core; external Prometheus/Datadog/OpenTelemetry exporters
are optional integrations.

## 1. Listeners and ports

For a standalone gateway started with `GB_BASE_PORT` (default `4000`):

| Listener | Port | Purpose |
|---|---|---|
| HTTP data plane | `GB_BASE_PORT + 1` (`4001`) | L7 reverse proxy, `/health`, `/ready` |
| Management listener | `GB_ADMIN_PORT` (`9090`, `127.0.0.1` by default) | `/v1/*` API and `/metrics`; requires `GB_ADMIN_TOKEN` |

The management listener is disabled when no admin token is configured. Setting
`GB_ADMIN_ENABLED=true` without a token fails startup with a configuration error; an
`UndertowManagementTransport` constructed with an empty token rejects every request
with `401`. All management requests must send one of:

```text
Authorization: Bearer <token>
X-Admin-Token: <token>
```

Additional application transports configured through the fluent builder (Telnet,
WebSocket stream, L4 TCP proxy) use the base port offsets: Telnet `base_port`,
WebSocket `base_port + 2`, TCP proxy `base_port + 3`.

## 2. Health, readiness and metrics

### Data listener (no token)

- `GET /health` → `200 application/json {"status":"UP"}` — process is serving requests.
- `GET /ready` → `200 {"status":"READY"}` when the HTTP data listener is bound and
  accepting traffic; `503 {"status":"NOT_READY"}` during startup/shutdown.

The edge JAR probes these with:

```bash
java -jar gatebridge-core-1.4.9-release-edge.jar --health
java -jar gatebridge-core-1.4.9-release-edge.jar --ready
```

### Management listener (token required)

- `GET /metrics` → `200 text/plain; version=0.0.4` in Prometheus exposition format.
- `/v1/*` cluster management API (JSON). Routes registered by `ClusterController`:
  - `GET /v1/list_clusters` — list clusters
  - `GET /v1/get_nodes` — nodes in a cluster (`?cluster=...`)
  - `GET /v1/get_nodes_json` — JSON node list
  - `GET /v1/telemetry` — node telemetry (CPU/RAM/latency)
  - `POST /v1/register`, `POST /v1/deregister` — add/remove nodes
  - `POST /v1/set_timeout`, `POST /v1/set_rate_limit`, `POST /v1/set_allowed_ips`
  - `GET /v1/get_cluster_config`, `GET /v1/get_global_config`, `POST /v1/create_cluster`

The `/v1/` prefix is normalized before route resolution. These routes are not
public; the management transport enforces the admin token regardless of route.

### Prometheus metrics exposed by the core

`GatewayMetrics` renders the following families on `/metrics`:

| Metric | Type | Meaning |
|---|---|---|
| `gatebridge_ready` | gauge | `1` when the HTTP data listener is ready, `0` otherwise |
| `gatebridge_http_requests_total` | counter | Requests received by the HTTP data listener |
| `gatebridge_http_requests_active` | gauge | In-flight HTTP requests on the data listener |
| `gatebridge_http_errors_total` | counter | HTTP requests that ended in an internal error |

## 3. Node telemetry

Passive telemetry is updated by `ReverseProxyService` from upstream response headers
(`X-Telemetry-CPU` / `X-Node-CPU`, `X-Telemetry-RAM` / `X-Node-RAM`) and per-request
latency. Push-based telemetry is accepted by the management/telemetry routes:

- HTTP: `GET /v1/telemetry?host=<host>&port=<port>&cpu=<cpu>&ram=<ram>...`
- Telnet: `TELEMETRY <host> <port> cpu=<cpu> ram=<ram> ...`

Health-check pings support HTTP, TCP, WebSocket, UDP (request/response payload) and
gRPC (`grpc.health.v1.Health/Check`). WS pings mark a node online on a successful
WebSocket handshake; telemetry is collected separately/optionally.

## 4. Collection intervals

| Source | Interval | Config |
|---|---|---|
| Ping scheduler health checks | `DEFAULT_PING_INTERVAL_SECONDS = 5s` | `ClusterConfig` / `ThreadPingScheduler.setInterval()` |
| Metrics sampler (load tests) | per request | `MetricsCollector` (benchmark module only) |
| TUI refresh | periodic UI redraw | `TerminalUI` / `TuiEventLoop` |

The in-JVM `MetricsCollector` lives in `hexacloud/infra/benchmark` and is used by the
benchmark clients; it is not included in the runtime JARs. Production scrapes should
use `/metrics` or subscribe to the event bus.

## 5. Event bus and external exporters

Prometheus, Datadog and OpenTelemetry exporters are **optional integrations** (the
private `gatebridge-enterprise` repository is one example). They subscribe to
`ClusterEventBusManager` and consume `ClusterEvent` records (`NodeStatusChanged`,
`NodeTelemetryUpdated`, `NodeEventSubmitted`). The OSS core already ships a local
Prometheus endpoint on `/metrics`; no external agent is required for basic monitoring.

## 6. Local visibility with the TUI and logs

- The DevOps TUI (`java/src-tui`, optional, not started by `EdgeMain`) shows system
  load, thread breakdown, cluster/node status, and recent events/logs.
- The JVM thread footprint depends on Undertow worker/IO threads, the active
  transports, ping scheduler and virtual-thread carrier pool; do not treat a fixed
  number as a guarantee. Use your OS/JVM tooling (`jcmd Thread.print`, `ps -L`,
  `/proc/<pid>/status`) for actual counts.
- `DebugUtils` emits structured log lines (`DEBUG`/`INFO`/`WARN`/`ERROR`) visible in
  the TUI log panel and on the console/log adapter.

**Reference:** `docs/gateway.md`, `docs/thread-manager.md`, `docs/logging.md`,
`docs/security.md`.
