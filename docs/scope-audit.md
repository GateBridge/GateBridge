# Scope & Technical Debt Audit — 2026-12-22

Follow-up to the [reference benchmark](benchmarks/2026-12-22-1gb-balanced.md) and the
[diagnosis](benchmarks/2026-12-22-diagnosis.md). This audit answers two questions:

1. What in the repository is outside the intended product scope?
2. What is technical debt inside that scope?

The intended scope, as agreed for this audit:

> **GateBridge is a lightweight HTTP gateway / reverse proxy for edge servers.**

Everything below is a proposal for a closed v1 scope, not a decision already made.

---

## 1. Proposed closed scope (v1)

**One sentence:** *a single Java 21 process that terminates HTTP(S) client traffic, routes
it by host/path to a pool of upstream nodes, load-balances and health-checks those nodes,
streams request/response bodies, and exposes liveness/readiness/metrics.*

### In scope

| Area | v1 contract |
|---|---|
| Ingress | HTTP/1.1, one server engine (Undertow), TLS termination via `SslContextPort` |
| Routing | host + path pattern matching, target path rewrite, multiple clusters/upstream pools |
| Upstream | pooled HTTP client (to be rewritten), keep-alive, timeouts, failover/round-robin |
| Health | HTTP and TCP checks, node ONLINE/OFFLINE state, manual override |
| Data plane | streaming request/response bodies, `X-Forwarded-*` headers, hop-by-hop header handling |
| Edge filters | token auth, IP allow/deny, CORS, rate limit, external auth (kept minimal) |
| Operations | `/health`, `/ready`, `/metrics`, structured logs, graceful shutdown |
| Config | environment variables / properties file / programmatic builder |
| Packaging | one executable artifact, Docker image, systemd unit |
| Quality | unit + integration tests for the proxy path, benchmark harness, packaging smoke test |

### Explicitly out of v1 (freeze or remove)

- DevOps TUI and JNI terminal engine
- Telnet command console and WebSocket telemetry push
- Event bus / annotation autodiscovery as a public feature
- L4 TCP proxy (can return later as a separate transport)
- UDP / gRPC / WebSocket health pings
- Cluster state persistence, batch mode, management REST control plane (`/v1/*`)
- Embedded benchmark engine (`infra/benchmark`)
- Java 8 and Java 17 source overlays
- Second ingress engine (`JDK_DEFAULT` / `com.sun.net.httpserver`)
- Showcase apps and tracked native binaries

---

## 2. Inventory at a glance

Source size today (main + overlays + TUI, excluding tests and docs):

| Area | Files | Lines | Verdict |
|---|---:|---:|---|
| HTTP ingress/egress (both engines, proxy service, wrappers, errors) | 10 | 1,901 | **Keep one engine; remove duplicate** |
| HTTP filters (builtin) | 11 | 363 | Keep, audit each |
| Routing / route registry / route controllers | 7 | 664 | Keep routing; split out management controller |
| ServerManager / profiles / connection registry | 10 | 1,223 | Keep core, simplify |
| Upstream client + network utils | 11 | 502 | **Rewrite (P1)** |
| Cluster / model / config / ports / events | 38 | 3,211 | Trim to routing/health/config |
| Gateway builder adapter | 3 | 738 | Keep, align with new scope |
| Health pings (multi-protocol) | 2 | 629 | Keep HTTP/TCP only |
| L4 TCP proxy | 1 | 451 | Out of v1 |
| Telnet control transport | 1 | 415 | Out of v1 |
| WebSocket telemetry transport | 1 | 788 | Out of v1 |
| Management HTTP transport | 1 | 89 | Out of v1 (replace with health/metrics) |
| Application entrypoints (`Main`, `BenchMain`) | 2 | 406 | Replace with a real edge entrypoint |
| Embedded benchmark engine | 9 | 1,890 | Move out of core |
| TUI (`java/src-tui`) | 15 | 2,939 | Out of v1 |
| JNI terminal helper | 3 | 649 | Out of v1 |
| Core utils (debug, JSON, threads, reflection) | 10 | 1,350 | Keep the proxy-relevant parts |
| Java 8 overlay | 22 | 2,887 | **Drop** |
| Java 17 overlay | 2 | 224 | Drop or keep single-JDK |
| Native C source (`c/hexaterminal.c`) | 1 | 398 | Out of v1 |
| Tests (`java/test`) | 67 | 8,627 | Keep proxy/route/health; remove out-of-scope tests |
| Docs (`README` + `docs/`) | — | 3,774 | Prune and correct |

Roughly **half of the non-test code is outside the edge-proxy scope**, and the two
overlays alone add ~3,100 lines of hand-maintained duplicate source.

---

## 3. Out-of-scope findings

### 3.1 TUI + JNI terminal

- `java/src-tui` (15 files, 2,939 lines) and `java/src/hexacloud/core/utils/terminal`
  (`NativeTerminal` 386, `TerminalScanner` 52, `AnsiEscapeParser`) plus `c/hexaterminal.c`
  (398 lines).
- Two copies of a tracked native binary: `java/resources/native/libhexaterminal.so` and
  `src/main/resources/native/linux-x86_64/libhexaterminal.so` (the second path is not even
  a Maven resource root).
- Pulls in `tui4j` from JitPack for the Java 17/21 profiles, adding a third-party
  dependency and JitPack availability risk to the gateway build.
- `Main.java` — the only full application entrypoint — boots straight into the TUI with
  hardcoded demo nodes (`localhost:3006..3010`) and a hardcoded secret
  (`watashi_secretKey`).
- **Recommendation:** move TUI/JNI to a separate repository or branch and delete from
  core; remove `tui4j` and both `.so` files.

### 3.2 Telnet, WebSocket and management control plane

- `TelnetTransport` (415 lines): unencrypted line protocol with commands that mutate the
  cluster (`/v1/register`, `/v1/set_timeout`, …). The project's own
  `docs/security.md` recommends disabling it in production.
- `WsTransport` (788 lines): broadcasts cluster/telemetry events to WebSocket clients.
  The Java 8 overlay carries a second 788-line copy of the same file.
- `UndertowManagementTransport` (89 lines) + `ClusterController` with 12 `/v1/*` management
  routes (plus `/hello` and `/system_info` in the demo `Main`) + `docs/ping-api-contract.md`.
- The management listener is **enabled by default** (`gatebridge.admin.enabled=true`,
  `127.0.0.1:9090`), while k8s probes and the deployment docs expect `/health` and
  `/ready` on port 4001 — those routes do not exist (all management routes are `/v1/*`).
- **Recommendation:** out of v1. Replace with read-only `/health`, `/ready`, `/metrics`
  and file/env configuration. No runtime mutation surface in v1.

### 3.3 Event bus, autodiscovery and telemetry

- `core/event` (7 files), cluster event classes, `@Subscribe`/`@RouteMapping` scanning via
  `ClassScanner` and `LocalGatewayAdapter` (scans packages at startup with reflection).
- These exist to feed TUI/WebSocket telemetry and dynamic controllers, not the proxy data
  path. Keeping them means startup classpath scanning and a public extension API to
  maintain.
- **Recommendation:** freeze in v1. Reintroduce only if a concrete extension use case is
  defined.

### 3.4 L4 TCP proxy

- `TcpProxyTransport` (451 lines) plus lifecycle, half-close and failover integration
  tests (~6 IT classes). It is a separate product surface (raw TCP load balancing) with
  its own socket/timeout/connection-registry complexity.
- **Recommendation:** out of v1 unless "proxy leve" explicitly includes L4. If it does,
  treat it as a second transport with its own scope and tests, not as a side feature.

### 3.5 Multi-protocol health pings

- `MultiProtocolPingAdapter` (629 lines) supports HTTP, WebSocket, TCP, UDP and gRPC.
  Two of those are not real checks:
  - **UDP:** sends a 1-byte datagram and immediately marks the node `ONLINE` without
    waiting for any response.
  - **gRPC:** only opens a TCP socket; it does not speak gRPC/HTTP2.
- WebSocket ping expects a JSON telemetry payload (`language`, `cpu`), coupling health
  checks to the telemetry control plane.
- **Recommendation:** keep HTTP and TCP checks only. Delete UDP/gRPC/WS ping code and the
  telemetry field parsing.

### 3.6 Java 8 / Java 17 overlays and multi-JDK build

- `java/src-java8` duplicates 22 files (2,887 lines), including a full copy of
  `WsTransport` (788 lines), `DebugUtils` (340), `MultiProtocolPingAdapter` (314) and
  `ClusterEvent` (248). `java/src-java17` adds 2 files (224 lines).
- The Java 8 profile sets `maven.test.skip=true` — Java 8 is compile-only, never tested —
  and pins Undertow 2.2.x instead of 2.3.x.
- Java 8 cannot use virtual threads, so the proxy path differs materially between
  profiles.
- **Recommendation:** target Java 21 only for v1. Drop both overlays, the
  `source-overlay-plugin` (an external JitPack plugin), the Java 8/17 CI jobs and the
  `build-workflow.md` documentation. If compatibility is ever needed, it should be a
  separate build target with tests, not hand-copied sources.

### 3.7 Embedded benchmark engine

- `infra/benchmark` (9 files, 1,890 lines) contains an in-JVM load generator
  (`BenchmarkRunner`, modes `quick`, `stress`, `compare-fastpath`, `compare-cap`),
  `BenchmarkChartGenerator`, `SystemMetricsCollector`, HTTP/TCP/Telnet/WS benchmark
  clients.
- It is shipped inside the library JAR (22 benchmark class entries in
  `target/gatebridge-core-1.4.9-release.jar`).
- It overlaps with the container harness (`BenchMain`, `Dockerfile.bench`,
  `docker-compose.bench.yml`, `scripts/bench_docker.sh`, `docker/bench.sh`,
  `docker/prepare_host.sh`, `docker/summarize.py`), which is the harness that actually
  produced the published numbers.
- **Recommendation:** keep only the container harness (move `BenchMain`/`bench/` out of
  the core artifact) and delete `infra/benchmark` and the old in-JVM scripts.

### 3.8 Second ingress engine (`JDK_DEFAULT`)

- `HttpTransport` (369 lines) uses `com.sun.net.httpserver.HttpServer`; `UndertowHttpTransport`
  (558 lines) uses Undertow. Both contain their own copy of the proxy dispatch logic
  (fast-path checks, filters, error handling) and have separate request/response wrappers.
- `ServerManager` defaults to `HttpEngine.JDK_DEFAULT`, while `BenchMain` hardcodes
  `UNDERTOW` — so the benchmarked engine is not the default one.
- `docs/security.md` shows TLS setup for both.
- **Recommendation:** keep Undertow only. Delete `HttpTransport`, its wrappers and the
  `HttpEngine` switch. One engine means one proxy path to optimize and test.

### 3.9 Cluster state persistence and control-plane features

- `ClusterStatePersistence`, batch mode, state files under `.state/`, telemetry update
  endpoints, `ClusterService`, `ClusterRegistry`, threshold/alerting logic in the model.
- Useful for a control plane, not for a single-process edge proxy configured by env/file.
- **Recommendation:** freeze. Keep an immutable/pushed node list, health state and
  config; drop persistence and runtime mutation.

### 3.10 Showcase apps, native binaries, deployment examples

- `show_case/` (`node_node.js`, `python_node.py`, `bash_control.sh`, `run.sh`,
  `go_node.go`) is a demo playground and the README "Quickstart" entrypoint.
- Tracked binaries: two copies of `libhexaterminal.so`.
- Deployment examples (`docker/Dockerfile`, `docker/docker-compose.yml`,
  `systemd/gatebridge.service`, `k8s/*`) are currently **not runnable** (see §4.1).
- **Recommendation:** move showcase apps to `examples/` or delete; keep only deployment
  artifacts that are tested in CI.

---

## 4. Technical debt inside the scope

### P0 — Correctness and deployability (must fix before anything else)

#### 4.1 The production artifact cannot start

Verified on `mvn -DskipTests package`:

- `target/gatebridge-core-1.4.9-release.jar` has **220 entries, no `Main-Class`, no
  dependencies and no `hexacloud/application/**` classes** — `maven-jar-plugin` explicitly
  excludes the application package, and there is no shade/assembly plugin.
- `docker/Dockerfile` copies only that JAR and runs
  `java -jar /app/gatebridge-core-1.4.9-release.jar` → fails with
  `no main manifest attribute`.
- `systemd/gatebridge.service` runs the same `java -jar` command → fails.
- `docker/docker-compose.yml` healthchecks run `java -jar ... --health`, but no
  `--health` flag exists in `Main` or `BenchMain`; and `BenchMain` is not in the JAR.
- `docker/entrypoint.sh` is a **bench** entrypoint (expects `/app/classes`, `/app/lib`,
  `/app/bin/bench.sh`, runs `BenchMain`) and is not used by the production Dockerfile.
- `k8s/gatebridge-deployment.yaml`:
  - probes `/health` and `/ready` on port 4001, but the only routes are `/v1/*` on the
    admin port (9090) → probes always 404, pod never becomes ready;
  - `envFrom.configMapRef` points to a ConfigMap whose data key is
    `application.properties`, not environment variables;
  - exposes port 3001 (upstream) on the gateway and uses image
    `gatebridge/gatebridge:1.4.9-release`, which no workflow publishes.
- `docker-compose.yml` / `Dockerfile` / `systemd` / `k8s` default to `-Xmx1g`, while the
  benchmark profile and the "1 GB VPS" positioning use a 512 MB heap; a 1 GiB container
  with `-Xmx1g` is an OOM risk.

**Fix:** create a real edge entrypoint (env/properties config, no TUI), produce an
executable fat JAR (shade or `classes + lib/` layout), make `Dockerfile`, compose, systemd
and k8s use it, add a smoke test that starts the artifact and hits it with `curl`, and
remove the bench entrypoint from the production image.

#### 4.2 No health, readiness or metrics endpoints

- No `/health` or `/ready` handler exists anywhere in the codebase.
- No `/metrics` endpoint (Prometheus or otherwise); observability relies on logs and the
  `/v1/*` control-plane routes.
- An edge gateway needs these to be deployable behind a load balancer or orchestrator.
- **Fix:** add an unauthenticated, minimal operations listener (or reserved paths) with
  `/health` (liveness), `/ready` (upstream/config readiness) and `/metrics` (RPS, status
  codes, latency histogram, upstream health, heap/GC). Test them in CI.

#### 4.3 Dead code

Classes with **zero references outside their own file** (searched across `java/src`,
overlays, TUI and tests):

| File | Lines |
|---|---:|
| `core/utils/terminal/NativeTerminal.java` | 386 |
| `core/utils/terminal/TerminalScanner.java` | 52 |
| `core/utils/network/HttpHeader.java` | 28 |
| `core/utils/network/HttpHeaderUtils.java` | 27 |
| `core/utils/network/ContentType.java` | 22 |
| `core/contracts/SchedulerOperations.java` | 10 |
| `core/utils/network/HttpMethod.java` | 5 |

About 530 lines, most of it already out of scope (terminal) or unused network helpers.
**Fix:** delete together with the out-of-scope modules.

### P1 — Performance and resource behavior (measured)

These are the reasons for the gap documented in the diagnosis (~41k vs ~46k RPS ceiling
vs Spring Cloud Gateway, ~147k for nginx; p99 17.6 ms vs 5.6 ms at 30k; 648 MiB vs
470 MiB RSS; ~144 µs CPU/request vs ~128 µs SCG and ~24 µs nginx).

#### 4.4 Upstream client path

`JdkHttpProxyClient` + `ReverseProxyService` + Undertow dispatch:

- Undertow IO thread dispatches to a virtual-thread pool, then `JdkHttpProxyClient` calls
  blocking `HttpClient.send()` on a **second** virtual-thread executor.
- Per request: copies request headers into a `LinkedHashMap`, rebuilds the URL by string
  concatenation, creates `URI`, `HttpRequest`, `BodyPublisher`, copies response headers
  into another map, opens an `InputStream`, allocates an **8 KiB `byte[]`** for a 256 B
  body, and schedules/cancels a `ScheduledFuture` (`BodyIdleWatchdog`).
- At 20k RPS the heap histogram showed **89,174 live `ScheduledFutureTask`** instances:
  cancelled watchdog tasks stay queued until their 5 s deadline.
- The watchdog runs on a shared single-thread `ScheduledThreadPoolExecutor`, adding
  contention on every request.
- **Fix (highest impact):** replace the JDK `HttpClient` proxy path with a pooled
  NIO/Netty (or raw-socket pool) upstream client; remove the second virtual-thread hop;
  replace the per-request watchdog with a connection-level idle timeout or timer wheel;
  avoid per-request 8 KiB buffers for small bodies; reuse header structures where safe.
  Re-run the container harness after each change.

#### 4.5 Fast-path is not exercised by normal host routes

- `BALANCED_1GB`, `RESILIENT` and `MAX_PERFORMANCE` enable `fastPathEnabled`.
- `RouteRegistry.isRouteFastPath()` is only true for routes explicitly marked fast-path;
  the benchmark route (`routeHost("*", "/proxy/**", ...)`) is **not** eligible, so the
  "fast path" never runs in the published benchmark (or in typical host-based routing).
- **Fix:** either make fast-path cover `routeHost` routes or delete the flag and the
  duplicated branch; don't ship a profile switch that does nothing for the main use case.

#### 4.6 Heap churn, GC and the 1 GiB claim

- Live set after a forced Full GC: **43 MB**. No leak.
- During the official run: heap sits at ~440/512 MB, **7,018** young/mixed pauses
  (p99 8.5 ms, max 30 ms) and **1,675** G1 concurrent mark cycles (~76 s) in 56 min.
- Raising the heap to 768 MB raised RSS to 911 MiB of the 1 GiB limit and made p99
  **worse** (23.2 ms vs 17.6 ms at 30k).
- RSS is flat at **647–651 MiB** from the first minute regardless of offered rate
  (`-Xms256m -Xmx512m -XX:+AlwaysPreTouch` plus buffers/threads). On a 1 GiB VPS there is
  no room for a co-located Spring Boot service (typically 200–400 MiB).
- `PerformanceProfile.BALANCED_1GB` javadoc still claims "14,800+ Goodput RPS" and
  "Recommended for 1GB VPS" — stale and misleading after the official measurement.
- **Fix:** after 4.4, re-measure allocation rate and GC; reconsider `AlwaysPreTouch` and
  default heap; rename/reposition the profile ("gateway-only container", not shared VPS);
  update or remove the RPS claim.

#### 4.7 Rate limiter leaks per-client state and allocates per request

- `RateLimiter` keeps `ConcurrentHashMap<String, ClientWindow>` and **never removes
  entries**; every distinct client IP stays forever (unbounded memory growth).
- Each window uses a `ConcurrentLinkedQueue<Long>` (boxed timestamps) guarded by a
  `ReentrantLock`, and every allowed request boxes a `Long`.
- **Fix:** if rate limiting stays in v1, use a bounded/expiring map and a fixed-window or
  token-bucket counter without per-request boxing. Otherwise drop it from v1.

#### 4.8 External auth filter blocks on the request path

- `ExternalAuthFilter` performs a blocking `HttpClient.send()` inside `doFilter`, with the
  default JDK client (no virtual-thread executor configured), and sends a new request per
  client request.
- **Fix:** after 4.4, reuse the new upstream client or a dedicated async client; add
  timeouts and a test for the 401/403/502 paths. Keep it optional.

#### 4.9 Duplicated proxy pipeline across two ingress engines

- `HttpTransport` and `UndertowHttpTransport` each implement route resolution, fast-path
  selection, filter chain dispatch and error handling, with separate wrappers.
- Any optimization or bug fix must be applied twice, and only Undertow is benchmarked.
- **Fix:** covered by removing `JDK_DEFAULT` (§3.8).

### P2 — Engineering hygiene

#### 4.10 CI quality gates are non-blocking or incomplete

- `maven-checkstyle-plugin`: `failOnViolation=false`.
- `dependency-check-maven`: `failBuildOnCVSS=0` **and** `failOnError=false`.
- JaCoCo thresholds: 50% line / 40% instruction — low for a proxy with a focused hot path.
- Java 8 profile sets `maven.test.skip=true`, so the "native JDK 8" CI job runs no tests.
- CI runs only JDK 21 for tests (plus overlay compile checks), and there is no packaging
  or deployment smoke test.
- **Fix:** once scope is cut, turn on checkstyle/OWASP failures, raise coverage on the
  proxy path, add a packaging smoke test, and drop the Java 8/17 jobs with the overlays.

#### 4.11 Two benchmark toolchains and three deployment stories

- Benchmark: `infra/benchmark` + `scripts/benchmark.sh` (in-JVM) vs `BenchMain` +
  `Dockerfile.bench` + `docker-compose.bench.yml` + `scripts/bench_docker.sh` (container).
- Deployment: `docker/Dockerfile` + `docker-compose.yml`, `systemd/`, `k8s/`, plus
  `docker/entrypoint.sh` (bench) and `show_case/run.sh` (source compile + TUI).
- Only the container bench image and `show_case/run.sh` actually work today.
- **Fix:** one benchmark harness (the container one, with the comparison scripts from the
  diagnosis promoted to versioned harness), one production entrypoint, one deployment
  example set tested in CI.

#### 4.12 Documentation is larger than the scoped product and partly stale

- 3,774 lines of Markdown across `README` + `docs/`.
- False or outdated claims:
  - "exactly 9 OS platform threads" (`docs/architecture.md`, `docs/operations/runbooks.md`);
  - "14,800+ Goodput RPS" (`PerformanceProfile`);
  - `docs/build-workflow.md` and `docs/architecture.md` reference
    `.github/workflows/build.yml`, which does not exist; `release.yml` and `jitpack.yml`
    describe a JitPack multi-JDK release flow;
  - `docs/deployment.md` documents Docker/systemd/k8s artifacts that cannot start;
  - `docs/index.md` / `README.md` lead with TUI, events, terminal and multi-protocol
    features.
- **Fix:** rewrite `README` around the one-sentence scope and the measured numbers; keep
  only in-scope docs; delete or archive TUI/events/terminal/ping/control-plane docs; add
  a "current limitations" section with the honest diagnosis numbers.

#### 4.13 Defaults and configuration confusion

- `ServerManager` defaults to `HttpEngine.JDK_DEFAULT` while the benchmark uses
  `UNDERTOW`.
- Admin control plane enabled by default on `127.0.0.1:9090`.
- `Main` hardcodes demo nodes and a demo secret; `BenchMain` is the only env-driven
  entrypoint and lives in the application package excluded from the JAR.
- **Fix:** one entrypoint with explicit env/properties config; safe defaults (no admin
  surface, Undertow engine, heap sized for the target).

---

## 5. Proposed execution order

| Step | Action | Why |
|---|---|---|
| 0 | Freeze the v1 scope in this document (decisions below) | Stop new features until the base is honest |
| 1 | Build a real executable: edge entrypoint, fat JAR, `/health` `/ready` `/metrics`, fix Docker/systemd/k8s or delete them | Without this the project cannot be deployed at all |
| 2 | Cut out-of-scope modules: TUI/JNI, Telnet, WS, management control plane, event bus/autodiscovery, L4, multi-protocol pings, persistence, embedded benchmark, overlays, JDK_DEFAULT engine, showcase, dead code | Removes ~half the code and most of the maintenance surface |
| 3 | Rewrite the upstream client path (pooled NIO, no per-request watchdog, no 8 KiB buffer per request, fewer allocations) | The measured performance gap is here |
| 4 | Re-run the container harness (and the SCG/nginx comparison) and tune heap/profile from data | Verify the gain, retire the 1 GiB/14.8k claims |
| 5 | Prune docs to scope, turn on CI gates, add packaging smoke test | Prevent regression and documentation drift |

Expected code size after step 2: roughly **6–8k lines of main code + 3–4k lines of tests**
instead of ~24k main+overlay+TUI lines and ~8.6k test lines. The exact number depends on
how much of `core/cluster` survives the config/health simplification.

---

## 6. Decisions needed before coding

1. **Java baseline:** Java 21 only (recommended) or keep 17/21?
2. **L4 TCP proxy:** in v1 or frozen? (recommended: frozen)
3. **Management/control plane:** remove completely (config via env/file only) or keep a
   read-only status API? (recommended: remove; `/metrics` covers observability)
4. **TUI:** separate repository/branch or deleted? (recommended: separate, out of core)
5. **Benchmark tooling:** keep in this repo under `bench/` as a separate module/image
   (recommended) or move to its own repo?
6. **TLS:** must be in v1 for an edge gateway; confirm certificate config format
   (files + reload) and add TLS to the benchmark matrix.

---

## 7. Definition of done for v1

- [ ] One executable artifact starts with env/properties config and serves HTTP(S) proxy
      traffic; no TUI, no hardcoded demo data.
- [ ] `/health`, `/ready`, `/metrics` return correct results and are used by the
      deployment examples.
- [ ] Docker, systemd and k8s examples are tested in CI (at least build + start + curl).
- [ ] Java 21 single target; no source overlays; no JitPack dependencies.
- [ ] One ingress engine (Undertow), one upstream client path.
- [ ] No out-of-scope modules in the main artifact.
- [ ] Benchmark harness in-repo reproduces the published numbers; comparison with
      Spring Cloud Gateway and nginx is versioned alongside it.
- [ ] Published memory/throughput claims match the latest measured data; 1 GiB
      positioning states clearly whether it is gateway-only or shared with apps.
- [ ] CI fails on checkstyle/OWASP violations and runs packaging + proxy integration tests.
