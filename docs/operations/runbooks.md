# Operations — Runbooks

Incident response procedures for GateBridge. Each procedure lists symptoms, diagnosis steps, recovery actions, and the relevant source files.

---

## 1. Nó offline (Node offline)

### Symptoms
- TUI dashboard shows a node as `OFFLINE` (red status).
- `NodeStatusChanged(OFFLINE)` event dispatched.
- Ping scheduler logs repeated failures for the node.

### Diagnosis
1. Confirm the ping scheduler is running:
   - Confirm the `ping-scheduler-` thread is present (Java 21 virtual thread or Java 17 platform thread) and that the scheduler has not been stopped (`stopPingScheduler()`).
   - Look for `DebugUtils` errors containing `Unexpected error in ping scheduler execution`.
2. Verify thresholds in `ThreadPingScheduler`:
   - `failureThreshold` (default `3`) — node goes OFFLINE after this many consecutive failures.
   - `recoveryThreshold` (default `2`) — needed consecutive successes to return ONLINE.
3. Test connectivity to the node directly:
   - HTTP: `curl -v <host>:<port><pingPath>` (default path from `NodeBuilder.pingPath()`, e.g. `/health`).
   - TCP/Telnet: `telnet <host> <port>` or `nc -vz <host> <port>`.
4. Check node configuration: `pingEnabled()`, `PingProtocol` (`HTTP`/`WEBSOCKET`/`TCP`/`UDP`/`GRPC`/`NONE`), custom `pingHeader` auth values (not persisted in state files).
5. Inspect recent TUI logs panel for connection refused / timeout stacktraces.

### Recovery
- Fix upstream network/node issue, then wait for the scheduler to observe `recoveryThreshold` consecutive successes.
- Or force recovery via TUI: open Cluster Detail → Node Config → `[P]` toggle ping, or re-register the node.
- Confirm `NodeStatusChanged(ONLINE)` event is dispatched.

### Files
- `java/src/hexacloud/infra/network/ThreadPingScheduler.java`
- `java/src/hexacloud/core/config/ClusterConfig.java` (`DEFAULT_PING_INTERVAL_SECONDS = 5`, `DEFAULT_FAILURE_THRESHOLD = 3`, `DEFAULT_RECOVERY_THRESHOLD = 2`)
- `java/src-tui/hexacloud/core/tui/` (dashboard)
- `docs/terminal-ui.md`, `docs/thread-manager.md`

---

## 2. Degradação do proxy L7/L4 (L7/L4 proxy degradation)

### Symptoms
- Elevated latency or timeouts on proxied requests.
- `502 Bad Gateway` responses from the HTTP REST server (`base_port + 1`).
- L4 TCP tunnel drops or stalls (`base_port + 3`).
- `gatebridge_http_errors_total` increasing or 502/503 responses in access logs.

### Investigation — latency
1. Identify the affected cluster and node from the TUI dashboard or the token-protected `/v1/get_nodes_json` / `/v1/list_clusters` endpoints.
2. Check node telemetry: latency, `X-Telemetry-CPU`, `X-Telemetry-RAM` headers extracted passively by `ReverseProxyService`.
3. Correlate with `GatewayMetrics` on `GET /metrics` (management token required):
   - `gatebridge_http_requests_total`, `gatebridge_http_requests_active`, `gatebridge_http_errors_total`, `gatebridge_ready`
   - For load tests only, the benchmark module's `MetricsCollector` also records latency percentiles/error ratios and is not part of the runtime `/metrics` endpoint.
4. Trace the request using `X-Forwarded-For` / `X-Forwarded-Proto` / `X-Forwarded-Host` headers injected by the proxy (append client IP, scheme, original Host).
5. Verify Round-Robin selection isn't stuck on a single slow node (overflow-safe round-robin skips offline/telemetryOnly nodes).
6. Use `curl /v1/get_nodes_json` with the admin token (`Authorization: Bearer <token>`) and `GET /metrics` on the management listener for request/error/active counters.

### Investigation — timeouts / 502
- L7: if target node connection fails, client receives `502 Bad Gateway`. Check node reachability (see Node offline runbook).
- L4: check `tcpSoTimeout` / `tcpKeepAlive` socket settings on `GatewayBuilderPort`; the bounded buffer pool (`BUFFER_POOL`, `MAX_POOL_SIZE = 512` × `8KB`) may be exhausted under heavy tunnel load.
- Confirm responses stream chunked (`Transfer-Encoding: chunked`) to avoid heap OOM buffering.

### Recovery
- Remove/drain the failing node (`[D]` in TUI or `NodeBuilder` deregister) until healthy.
- Adjust timeouts (`[T]` in Node Config) or socket keep-alive.
- Scale backend capacity or add healthy nodes to the cluster.

### Files
- `java/src/hexacloud/infra/server/ReverseProxyService.java`
- `java/src/hexacloud/infra/benchmark/MetricsCollector.java` (benchmark module only)
- `java/src/hexacloud/infra/benchmark/protocol/*.java` (benchmark clients)
- `docs/gateway.md` (Layer 7/4 proxy), `docs/operations/monitoring.md`

---

## 3. Esgotamento de buffers TUI (TUI buffer exhaustion)

### Symptoms
- TUI rendering flickers, freezes, or stops updating.
- Alternate screen buffer not restored after detach (garbled main terminal).
- Log panel lags behind `System.out`/`System.err` output.
- `resize` events not processed (`SIGWINCH` self-pipe missing).

### Diagnosis
1. Confirm TUI is using double-buffering: `TuiFrameBuffer` builds ANSI frames and flushes atomically to minimize flicker.
2. Check alternate screen state:
   - The TUI is built on the external `tui4j` library (alternate screen/cursor handling is managed there).
   - Detach cleanly with the app's quit key; if the terminal is left in raw/alternate mode, run `reset` or `tput rmcup`.
3. Verify render uses `NodeView` immutable snapshots (`NodeView.from(serverNode)`) to avoid partial reads during draw cycles.
4. Check `redirectSystemOut`: if `true`, stdout/stderr are hijacked to the TUI log pane; high log volume can saturate the in-memory buffer.
5. There is no JNI terminal library or native `.so` in the repository; the TUI relies on `tui4j` terminal handling.

### Recovery
- Detach cleanly (`Q`/`ESC`) to restore the alternate screen buffer.
- Reduce log volume or set `redirectSystemOut(false)` for embedded usage.
- Resize terminal to trigger `ResizeEvent`; if stuck, restart the TUI (`TerminalUiFactory.createTui(...).start()`).

### Files
- `java/src-tui/hexacloud/core/tui/TerminalUI.java`
- `java/src-tui/hexacloud/core/tui/GateBridgeTuiApp.java`
- `java/src-tui/hexacloud/core/tui/TuiState.java`
- `docs/terminal-ui.md`, `docs/event-driven-tui.md`

---

## 4. Falha de persistência de estado (*-state.properties)

### Symptoms
- Cluster/node configuration lost after restart.
- TUI changes (node registration, timeouts, rate limits) not persisted.
- Errors reading/writing `.state/<clusterName>-state.properties` or `java/resources/hexacloud-state.properties`.
- Sensitive values (tokens, ping headers) missing after reload (expected — they are runtime-only).

### Diagnosis
1. Locate state files:
   - Runtime: `.state/<clusterName>-state.properties`
   - Bundled default: `java/resources/hexacloud-state.properties`
2. Confirm write permissions on `.state/` directory.
3. Check `.gitignore` (`**/*-state.properties`) and `pom.xml` (excludes `*-state.properties` from packaging) — state files are not shipped in the artifact.
4. Verify `GatewayFactory.createGateway()` loaded an existing state file; if present, hardcoded bootstrap configs are skipped so user edits are not overwritten.
5. Confirm the mutation that should persist went through the TUI or `registerNode`/`deregister` APIs (writes happen in the background).

### Recovery
- Restore a known-good `.state/<clusterName>-state.properties` from backup.
- Re-register clusters/nodes via TUI or code; changes are serialized automatically on cluster modification.
- Re-supply secrets (API tokens, ping headers) at runtime — they are never persisted.
- If the file is corrupt, delete it and bootstrap from code; the gateway regenerates state on next modification.

### Files
- `java/resources/hexacloud-state.properties`
- `.state/<clusterName>-state.properties`
- `.gitignore`, `pom.xml` (state-file exclusions)
- `docs/gateway.md` (State Persistence Layer), `docs/terminal-ui.md` (Automatic Persistence)

---

## 5. Thread visibility no scheduler (nodes don't change status)

### Symptoms
- Nodes remain stuck on one status (never transition ONLINE ↔ OFFLINE).
- Ping scheduler appears idle; no `NodeStatusChanged` events.
- TUI status panel stops refreshing for specific nodes.

### Diagnosis
1. Confirm scheduler liveness:
   - `ThreadPingScheduler.startPingScheduler(...)` creates `ThreadManager.newScheduledThreadPool(SCHEDULER_THREAD_POOL_SIZE = 1, "ping-scheduler-")`.
   - `stopPingScheduler()` shuts it down; check it was not called unintentionally.
2. Verify the node list supplier (`clusterSupplier`) returns the expected nodes — empty list means nothing to ping.
3. Check per-node counters:
   - `failureCounters` / `recoveryCounters` (`ConcurrentHashMap<String, AtomicInteger>`) in `ThreadPingScheduler`.
   - Transition requires `node.status() != NodeStatus.OFFLINE && f >= failureThreshold` (or `s >= recoveryThreshold` for ONLINE); status equality guards prevent redundant events.
4. Confirm thresholds are not set to an unreachable value (setters enforce `Math.max(1, value)`).
5. Verify `pingEnabled()` is `true` and `PingProtocol != NONE` (NONE is push-only; no active health checks).
6. Check for the `ping-scheduler-` thread and JVM thread health (`jcmd Thread.print`); the thread count is not fixed.
7. Look for swallowed exceptions: `DebugUtils.error(clusterName, null, "Unexpected error in ping scheduler execution", e)`.

### Recovery
- Restart the scheduler: `stopPingScheduler()` then `startPingScheduler(supplier)`.
- Reset counters by deregistering and re-registering the node (counters are keyed by host and removed on `NodeDeregistered`).
- Adjust `failureThreshold`/`recoveryThreshold` if too aggressive/lax.
- Restore `pingEnabled()` and a valid `pingPath`/`pingHeader`.

### Files
- `java/src/hexacloud/infra/network/ThreadPingScheduler.java`
- `java/src/hexacloud/core/utils/concurrent/ThreadManager.java`
- `java/src/hexacloud/core/config/ClusterConfig.java` (`SCHEDULER_THREAD_POOL_SIZE = 1`)
- `docs/thread-manager.md`, `docs/operations/alerts.md`
