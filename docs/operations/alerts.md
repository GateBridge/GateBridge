# Operations — Alerts

This runbook defines GateBridge alerting rules, thresholds, and notification paths. Alerting is built on the ping scheduler health-check cycle plus the process counters exposed by `GatewayMetrics` on the token-protected management listener (`GET /metrics`).

> **Enterprise note:** Alert delivery (PagerDuty, Slack, email, Datadog monitors, Prometheus Alertmanager rules) is implemented in the `gatebridge-enterprise` extensions. The core repository defines the thresholds and events to alert on; wire them to your notification channel via the exporters.

---

## 1. Ping scheduler thresholds (`ThreadPingScheduler`)

The health-check scheduler (`java/src/hexacloud/infra/network/ThreadPingScheduler.java`) pings every registered node at a fixed interval and counts consecutive failures/successes per node.

| Threshold | Default | Meaning | Alert when |
|-----------|---------|---------|------------|
| `failureThreshold` | `3` (`ClusterConfig.DEFAULT_FAILURE_THRESHOLD`) | Consecutive failed pings before marking a node `OFFLINE` | `failures >= failureThreshold` → dispatch `NodeStatusChanged(OFFLINE)` |
| `recoveryThreshold` | `2` (`ClusterConfig.DEFAULT_RECOVERY_THRESHOLD`) | Consecutive successful pings before marking a node `ONLINE` | `successes >= recoveryThreshold` → dispatch `NodeStatusChanged(ONLINE)` |
| `interval` | `5s` (`ClusterConfig.DEFAULT_PING_INTERVAL_SECONDS`) | Time between ping cycles | Scheduler not running / no ping events emitted |

Both thresholds are `volatile` and mutable at runtime via `setFailureThreshold(int)` / `setRecoveryThreshold(int)` (minimum enforced value is `1`).

**Reference:** `java/src/hexacloud/infra/network/ThreadPingScheduler.java`, `java/src/hexacloud/core/config/ClusterConfig.java`.

### Suggested alert rules

| Alert | Condition | Severity |
|-------|-----------|----------|
| `NodeOffline` | `NodeStatusChanged` with `OFFLINE` status, or `failures >= failureThreshold` | critical |
| `NodeDegraded` | `failures` approaching `failureThreshold` (e.g. `failureThreshold - 1`) | warning |
| `NodeRecovered` | `NodeStatusChanged` with `ONLINE` after an outage | info |
| `PingSchedulerDown` | No `NodeTelemetryUpdated` / status change events for `2 × interval` | critical |
| `HighErrorRate` | `errorPercentage > 5%` over a scrape window | warning |
| `Upstream502` | Increase in `gatebridge_http_errors_total` or 502/503 responses in access logs | warning |

---

## 2. Metric-based alerts

Runtime metrics are exported by `GatewayMetrics`:
`gatebridge_ready`, `gatebridge_http_requests_total`, `gatebridge_http_requests_active` and
`gatebridge_http_errors_total` (`GET /metrics`, management token required).

| Alert | Condition | Source |
|-------|-----------|--------|
| `ProxyErrorRate` | `rate(gatebridge_http_errors_total[5m]) / rate(gatebridge_http_requests_total[5m]) > 5%` | `GatewayMetrics` (`GET /metrics`) |
| `UpstreamFailures` | `gatebridge_http_errors_total` increasing or 502/503 responses in access logs | `GatewayMetrics` + access logs |
| `HighP99Latency` | p99 latency above SLA | Access logs / proxy metrics; the runtime `/metrics` endpoint does not expose a latency histogram. In load tests the benchmark-only `MetricsCollector` (`java/src/hexacloud/infra/benchmark/`) records latency percentiles. |

---

## 3. Events to subscribe to

Consume `ClusterEvent` records from `ClusterEventBusManager` (`hexacloud.core.cluster.event.ClusterEventBusManager`):

- `ClusterEvent.NodeStatusChanged` — node moved ONLINE/OFFLINE (fire alert on OFFLINE)
- `ClusterEvent.NodeTelemetryUpdated` — node CPU/RAM/latency refreshed (use for degradation alerts)
- `ClusterEvent.NodeDeregistered` — node removed (clears failure/recovery counters)
- `ClusterEvent.NodeEventSubmitted` — push telemetry received

**Reference:** `docs/architecture.md` (Cloud Telemetry Exporters subscribe to the event bus).

---

## 4. Notification

1. Detect: ping scheduler threshold breach OR metric anomaly OR event bus signal.
2. Emit: structured log via `DebugUtils.warn(...)` / `DebugUtils.error(...)` (SLF4J → Log4j2/Logback → Kibana/Datadog).
3. Route: enterprise exporter or external alertmanager sends notification (PagerDuty/Slack/email).
4. Acknowledge: open an incident and follow the applicable procedure in `runbooks.md`.
5. Resolve: confirm `NodeStatusChanged(ONLINE)` or metrics back under threshold; close incident with post-mortem notes.

**Reference:** `docs/logging.md` (SLF4J → Log4j2 → Kibana / Datadog).
