# Scope & Technical Debt Audit — 2026-12-22 (rev. 2)

> **Status (2026-12-24):** the cleanup has been implemented and the remaining quality
> gates were closed. Decisions, results and the updated definition-of-done checklist are
> recorded in [§8 Resolution](#8-resolution--2026-12-23) and
> [§9 Resolution](#9-resolution--2026-12-24).
> Original findings below are kept as historical context.

> **Revision note:** the first version of this audit proposed cutting TUI, Telnet,
> WebSocket telemetry, L4 TCP proxy, event bus/autodiscovery, state persistence, Java 8/17
> overlays and the benchmark runner as "out of scope". That was wrong: those are existing
> product features. This revision keeps them and separates only what is genuinely broken,
> contradictory, dead or leaking from what is debt inside features that stay.

## 1. Closed scope

**Product:** GateBridge is a multi-protocol gateway and reverse proxy framework for edge
servers. The existing feature set defines the scope:

- **Data plane:** HTTP/1.1 L7 reverse proxy (JDK and Undertow ingress engines), L4 TCP
  proxy, routing by host/path, filters, load balancing, streaming.
- **Control and telemetry:** Telnet command transport, WebSocket telemetry stream,
  management `/v1/*` HTTP API, DevOps TUI.
- **Health:** HTTP, TCP, WebSocket, UDP and gRPC ping adapters, node status and ping
  scheduler.
- **Framework:** fluent builder, route controllers/filters, event bus, annotation
  autodiscovery, state persistence and batch mode.
- **Compatibility:** Java 8, 17 and 21 builds via source overlays.
- **Tooling:** in-JVM benchmark runner, container benchmark harness, showcase apps.

**Closed scope means:** these features remain supported; no new feature area is added
until the "does not make sense" list below is fixed. New features are allowed later, one
at a time, with an explicit contract and tests.

## 2. What genuinely does not make sense

### 2.1 The deployable artifacts do not run, and are built on the benchmark app (P0)

Verified with `mvn -DskipTests package`:

- `target/gatebridge-core-1.4.9-release.jar` has **220 entries, no `Main-Class`, no
  dependencies and no `hexacloud/application/**` classes**: `maven-jar-plugin` excludes the
  application package and there is no shade/assembly step. It is a library JAR (published
  through JitPack), not an executable.
- `docker/Dockerfile`, `systemd/gatebridge.service` and `docker/docker-compose.yml` all run
  `java -jar` on that JAR. None can start.
- `BenchMain` is the only environment-driven gateway application (`GB_ROLE`,
  `GB_UPSTREAMS`, `GB_PROFILE`, …) and it is excluded from the JAR. The deployment docs
  and manifests are therefore describing the benchmark application, not a product
  entrypoint.
- `docker/entrypoint.sh` is a **bench** entrypoint (expects `/app/classes`, `/app/lib`,
  `/app/bin/bench.sh`, starts `BenchMain`); the production Dockerfile does not use it.
- `docker/docker-compose.yml` healthchecks run `java -jar … --health`, but no `--health`
  flag exists in any entrypoint.
- `k8s/gatebridge-deployment.yaml`:
  - probes `/health` and `/ready` on port 4001, but the only routes are `/v1/*` on the
    admin listener (default `127.0.0.1:9090`) → 404 forever;
  - `envFrom.configMapRef` references a ConfigMap whose only key is
    `application.properties`, not environment variables;
  - exposes port 3001 (upstream) on the gateway and uses image
    `gatebridge/gatebridge:1.4.9-release`, which no workflow publishes (only the bench
    image is published; releases go to JitPack).
- Deployment defaults use `-Xmx1g` while the measured profile and the "1 GB VPS"
  positioning use `-Xmx512m`; a 1 GiB container with `-Xmx1g` is an OOM risk.
- `Main.java` — the only complete application — is a hardcoded demo (localhost ports
  3006–3010, `watashi_secretKey`) that opens the TUI.

**What makes sense:** an executable edge entrypoint (env/properties config, no TUI
required) in the product artifact, with `BenchMain` staying bench-only; one packaging
story used by Docker, systemd and k8s; a smoke test that starts the artifact and hits it.

### 2.2 Health checks that do not check, and probes that do not exist (P0)

- `MultiProtocolPingAdapter`:
  - **UDP:** sends a 1-byte datagram and immediately returns `ONLINE` without waiting for
    a response. It cannot detect a dead service.
  - **gRPC:** only opens a TCP socket; it does not speak gRPC/HTTP2.
  - **WebSocket:** marks the node online and parses telemetry JSON (`language`, `cpu`),
    mixing health with telemetry collection.
- There is no `/health`, `/ready` or `/metrics` handler in the codebase. The k8s probes
  and `--health` healthcheck target endpoints that do not exist.
- `docs/operations/monitoring.md` documents `GET /v1/clusters`, `GET /v1/ping` and
  `GET /v1/telemetry`; the actual routes are `/v1/get_nodes`, `/v1/list_clusters`,
  `/v1/telemetry`, etc. `docs/security.md` shows a public `/health` route as an example
  that does not exist.
- The management listener has **no authentication, IP filter or rate limit**: it calls the
  route handler directly. It is enabled by default and bound to `127.0.0.1:9090`; changing
  `gatebridge.admin.host` exposes cluster-mutating routes (`/v1/register`,
  `/v1/deregister`, `/v1/set_timeout`, `/v1/set_rate_limit`, …) without auth.
- The OSS core explicitly ships no metrics scraping endpoint; Prometheus/Datadog/OTel
  are described as private `gatebridge-enterprise` exporters. An edge gateway without a
  local health/metrics surface is not operable.

**What makes sense:** real HTTP/TCP health checks; real gRPC health check or honest
"TCP connect" semantics; UDP either with a request/response protocol or dropped as a
health-check claim; `/health`, `/ready`, `/metrics` on a defined listener; auth or
localhost-only enforcement for `/v1/*`; docs matching the actual routes.

### 2.3 Features that do nothing, leak, or contradict themselves

| Item | Evidence | What makes sense |
|---|---|---|
| **Fast-path switch is dead for the main route** | `BALANCED_1GB`, `RESILIENT`, `MAX_PERFORMANCE` enable `fastPathEnabled`, but `canUseFastPath` requires `registry.isRouteFastPath(...)`; `routeHost("*", "/proxy/**", …)` is not eligible, so the published benchmark never ran the fast path. | Either make fast-path cover `routeHost` routes or delete the flag/branch. |
| **Rate limiter leaks per-client state** | `RateLimiter` stores `ConcurrentHashMap<String, ClientWindow>` and never removes entries; each window is a `ConcurrentLinkedQueue<Long>` with a `ReentrantLock` and boxed timestamps per request. | Bounded/expiring map and allocation-free counter (if rate limiting stays). |
| **Dead code** | Zero references outside their own files: `NativeTerminal` (386), `TerminalScanner` (52), `HttpHeader` (28), `HttpHeaderUtils` (27), `ContentType` (22), `SchedulerOperations` (10), `HttpMethod` (5) — ~530 lines. | Delete, except terminal code that is actually wired into the TUI (verify and wire or delete). |
| **Stray native binary** | `src/main/resources/native/linux-x86_64/libhexaterminal.so` is tracked but `src/main/resources` is not a Maven resource root; `java/resources/native/libhexaterminal.so` is the real one. `NativeTerminal` also searches source paths and `/tmp`. | One canonical resource location, one binary, no source-tree fallbacks. |
| **Engine default contradicts the benchmark** | `ServerManager` defaults to `HttpEngine.JDK_DEFAULT`; `BenchMain` forces `UNDERTOW`. Both engines duplicate route resolution, fast-path, filter dispatch and error handling. | Keep both if they are product features, but make Undertow the default and share the proxy pipeline instead of duplicating it. |
| **Stale performance claims** | `PerformanceProfile.BALANCED_1GB` says "Delivers up to 14,800+ Goodput RPS" and "Recommended for 1GB VPS". Measured: 29,840 RPS at 30k offered, ~41k ceiling, 647–667 MiB RSS, no room for a co-located Spring Boot app. | Update claims to the measured data and rename the 1 GiB positioning to gateway-only. |
| **Stale architecture docs** | "exactly 9 OS platform threads" (`docs/architecture.md`, `docs/operations/runbooks.md`), `docs/build-workflow.md` and `architecture.md` reference `.github/workflows/build.yml` which does not exist, `deployment.md` documents non-runnable artifacts. | Truth pass; delete or archive obsolete docs. |
| **Two benchmark systems, one in the runtime JAR** | `infra/benchmark` (9 files, 1,890 lines; 22 classes in the published JAR) duplicates the container harness (`BenchMain` + `Dockerfile.bench` + `docker-compose.bench.yml` + `scripts/bench_docker.sh`). The official numbers came from the container harness. | Pick one canonical harness; keep the in-JVM runner only as an explicit tool (separate module/classifier), not in the runtime artifact. |
| **Java 8 support is untested and duplicated** | `java/src-java8` is 22 files / 2,887 lines, including a full second `WsTransport` (788 lines), `DebugUtils` (340) and `MultiProtocolPingAdapter` (314); `maven.test.skip=true` on the Java 8 profile. | If Java 8 is a supported product target, it needs tests and a maintainable overlay strategy; otherwise state it as compile-only/legacy. Do not silently ship a different proxy path. |
| **Management control plane unauthenticated** | `UndertowManagementTransport` invokes handlers without filters; 12 `/v1/*` routes mutate cluster state; admin enabled by default on localhost. | Require token/IP when admin is enabled; keep localhost default; document the port. |

### 2.4 Coupling and packaging oddities (not necessarily broken, but debt)

- `tui4j` is fetched from JitPack and is a runtime dependency of the Java 17/21 profiles
  even for deployments that do not use the TUI; the build also depends on the external
  `source-overlay-plugin` from JitPack. This makes the core artifact depend on a
  third-party build service.
- `Main` mixes the demo app, TUI startup and a hardcoded secret. It is fine as an example,
  but it is currently the only full application.
- `show_case/run.sh` is the README quickstart and compiles sources into `/tmp`; it is a
  showcase, not a deployment path.

## 3. Technical debt inside features that stay

### 3.1 Upstream client path (P1 — the measured bottleneck)

`JdkHttpProxyClient` + `ReverseProxyService` + Undertow dispatch:

- Undertow IO thread dispatches to a virtual-thread pool, then `JdkHttpProxyClient` calls
  blocking `HttpClient.send()` on a **second** virtual-thread executor.
- Per request: copies request headers into a `LinkedHashMap`, rebuilds the URL by string
  concatenation, creates `URI`, `HttpRequest`, `BodyPublisher`, copies response headers
  into another map, opens an `InputStream`, allocates an **8 KiB `byte[]`** for a 256 B
  body, and schedules/cancels a `ScheduledFuture` (`BodyIdleWatchdog`).
- At 20k RPS the heap histogram showed **89,174 live `ScheduledFutureTask`** instances:
  cancelled watchdog tasks remain queued until their 5 s deadline.
- Measured impact: ~144 µs CPU/request vs ~128 µs Spring Cloud Gateway and ~24 µs nginx;
  30k p99 17.6 ms vs 5.6 ms SCG and 2.3 ms nginx; ceiling ~41k vs ~46k SCG and ~147k nginx.
- GC: live set after forced Full GC is **43 MB** (no leak), but during the official run
  there were 7,018 young/mixed pauses and 1,675 G1 concurrent mark cycles in 56 min; RSS
  is flat at ~647 MiB. `-Xmx768m` raised RSS to 911 MiB and made p99 worse (23.2 ms).

**Fix:** pooled NIO/Netty (or raw-socket pool) upstream client; remove the second
virtual-thread hop and the per-request watchdog (use connection-level idle timeout or a
timer wheel); avoid 8 KiB buffers for small bodies; reduce header/URI/HttpRequest
allocations; re-run the container harness and the SCG/nginx comparison.

### 3.2 Other debt tied to the data plane

- `ExternalAuthFilter` performs a blocking `HttpClient.send()` inside `doFilter` on the
  request path, with a default JDK client (no virtual-thread executor). Reuse the new
  upstream client or a dedicated async client.
- Two ingress engines duplicate proxy dispatch; every optimization and bug fix must be
  applied twice. Extract a shared pipeline (or reduce to one engine) while keeping the
  engine selection as a feature if needed.
- `fastPath` eligibility only covers explicit fast-path routes, not `routeHost`; the
  benchmark profile therefore measured the non-fast path.

### 3.3 CI and test gaps (P2)

- `maven-checkstyle-plugin`: `failOnViolation=false`.
- `dependency-check-maven`: `failBuildOnCVSS=0` **and** `failOnError=false`.
- JaCoCo thresholds: 50% line / 40% instruction.
- Java 8 profile sets `maven.test.skip=true`, so the "native JDK 8" CI job runs no tests.
- No packaging/deployment smoke test (would have caught §2.1).
- 67 test classes / 24 ITs cover the feature set well, but mostly the existing transports
  and routing; there are no tests for health endpoints, metrics, packaging, or k8s
  manifests.

**Fix:** turn on blocking checkstyle/OWASP gates, raise coverage for the proxy path, add
artifact/Docker smoke tests, and decide the Java 8 test strategy.

### 3.4 Documentation drift (P2)

- 3,774 lines of Markdown across `README` + `docs/` describe the full product, but several
  sections are stale or wrong: thread-count guarantee, 14,800 RPS claim, `build.yml`,
  monitoring endpoints, deployment guides, k8s probes.
- `README.md` leads with the TUI showcase (`./show_case/run.sh`) instead of a deployable
  edge gateway; the benchmark docs are accurate and should be linked from the top.

**Fix:** rewrite the top-level docs around the actual product and measured numbers; keep
feature docs that match the code; remove or archive obsolete build-workflow docs.

## 4. Product features kept (not cut)

None of the following is proposed for removal:

- DevOps TUI (`java/src-tui`, 2,939 lines), JNI terminal helper and C source.
- Telnet command transport, WebSocket telemetry transport, management `/v1/*` API.
- L4 TCP proxy (`TcpProxyTransport`, 451 lines).
- Event bus, annotation autodiscovery, route controllers, batch/state persistence.
- Multi-protocol health pings (fix UDP/gRPC semantics; keep the feature).
- Java 8/17/21 compatibility promise (make it honest with tests or explicit limits).
- Fluent builder and embeddable framework API.
- Benchmark runner and container harness (consolidate, don't discard the capability).
- Showcase apps (move to `examples/` if desired).

The goal of the closed scope is to stop adding new feature areas while these are fixed
and documented, not to shrink the product to an HTTP-only proxy.

## 5. Revised execution order

| Step | Action | Outcome |
|---|---|---|
| 1 | Decide the standalone entrypoint/identity (`EdgeMain` vs library-only) and fix packaging, Docker, systemd, k8s and `/health` `/ready` `/metrics` | Deployable artifact and manifests that actually start and pass probes |
| 2 | Fix "doesn't make sense" bugs: fake UDP/gRPC pings, dead fast-path, RateLimiter leak, dead code, stray `.so`, management auth, defaults/claims | No broken or misleading switches/endpoints |
| 3 | Rewrite the upstream client path and remove per-request watchdog/buffer churn; re-measure with the container harness and SCG/nginx comparison | Close the measured CPU/tail/RSS gap |
| 4 | Decide Java 8 testing/overlay strategy and benchmark consolidation; turn on CI gates; add packaging smoke test | Honest compatibility and build gates |
| 5 | Documentation truth pass and updated benchmark/claims | Docs match the product and measurements |

## 6. Decisions needed

1. **Standalone artifact:** add a real executable edge entrypoint (env/properties config)
   to the product JAR, keeping `BenchMain` bench-only? (recommended: yes) Or keep
   GateBridge as an embeddable library only and delete the Docker/systemd/k8s deployment
   examples?
2. **Java 8:** keep it as a supported target with tests and a maintainable overlay, or
   declare Java 8 compile-only/legacy? (not "remove the feature" unless you decide so)
3. **Ingress engines:** keep both JDK and Undertow engines (make Undertow the default,
   share the pipeline) or standardize on Undertow?
4. **Benchmark runner:** container harness is canonical; should the in-JVM runner stay as
   an optional tool in a separate module/classifier, or be retired?
5. **Management `/v1/*`:** require token/IP when enabled (recommended), or keep it
   localhost-only and document that? Default port stays 9090?
6. **UDP/gRPC health checks:** implement real checks (gRPC health protocol; UDP needs a
   response contract) or drop those two protocol claims? HTTP/TCP/WS stay.
7. **Confirm:** TUI, Telnet, WebSocket telemetry, L4 TCP proxy, events/autodiscovery,
   persistence, overlays and showcase all remain product features.

## 7. Definition of done for the cleanup

- [x] A real product entrypoint starts from the packaged artifact with env/properties
      config; Docker, systemd and k8s examples start it and pass `/health`/`/ready`.
      (`EdgeMain` in `-edge.jar`, smoke-tested by `scripts/smoke_edge.sh`.)
- [x] `/health`, `/ready`, `/metrics` exist and match the docs; k8s probes point to them.
- [x] Health pings are real for every advertised protocol; UDP/gRPC are either fixed or
      explicitly marked unsupported. (UDP request/response and gRPC health check implemented.)
- [x] Fast-path either works for `routeHost` routes or is removed; no profile switch is a
      no-op. (Removed.)
- [x] Rate limiter has bounded memory; dead code and stray binaries are gone.
- [x] Management API has auth or a documented localhost-only contract.
      (Token required for `/v1/*` and `/metrics`; legacy single-port only by explicit property.)
- [x] Upstream client rewritten; benchmark shows improved CPU/tail/RSS; claims updated.
      (`PooledHttpProxyClient`; see [2026-12-23 report](benchmarks/2026-12-23-pooled-client.md).)
- [x] Java 8/17/21 status is honest and tested (or explicitly limited).
      (Java 8 removed; Java 17 overlay and Java 21 tested.)
- [x] One canonical benchmark harness; runtime JAR does not carry benchmark-only classes
      unless intended. (Container harness canonical; in-JVM runner and `BenchMain` excluded
      from library/edge artifacts.)
- [x] CI blocks on checkstyle and includes packaging smoke tests; coverage thresholds
      are 70% line / 70% instruction / 55% branch and OWASP dependency-check is blocking
      (`failBuildOnCVSS=0`, `failOnError=true`) with the NVD 2.0 feed and documented
      suppressions; CI/release pass `NVD_API_KEY`. See §9 and `docs/build-workflow.md`.
- [x] Docs match the product: no "9 threads", no "14,800+ RPS", no nonexistent
      `build.yml` or `/v1/clusters` endpoints.


---

## 8. Resolution — 2026-12-23

### 8.1 Decisions taken

1. **Standalone artifact:** added `hexacloud.cli.EdgeMain` configured through `GB_*`
   environment variables (no TUI, no demo nodes, no hardcoded secrets), with
   `--health`/`--ready`/`--help`. Packaging produces a shaded
   `gatebridge-core-1.4.9-release-edge.jar`; `BenchMain` and `infra/benchmark/**` stay
   bench-only and are excluded from the library and edge JARs. Docker, Compose, systemd
   and k8s manifests now run the edge JAR.
2. **Java 8:** removed (`java/src-java8`, profile, overlay, CI/JitPack jobs and stale docs).
   Java 17 and Java 21 remain supported; the Java 17 overlay only replaces virtual-thread
   concurrency (`ThreadManager`) with bounded platform pools.
3. **Ingress engines:** standardized on Undertow. The duplicate JDK HTTP engine,
   `HttpEngine` and engine-selection methods were removed.
4. **Benchmark:** the container harness (`scripts/bench_docker.sh` +
   `docker-compose.bench.yml` + `Dockerfile.bench` + `BenchMain`) is canonical. The in-JVM
   runner remains available for local protocol checks and is excluded from runtime artifacts.
5. **Management API:** `/v1/*` and `/metrics` live on a token-protected management listener
   (`gatebridge.admin.token` / `GB_ADMIN_TOKEN`, Bearer or `X-Admin-Token`, constant-time
   comparison). Without a token the listener is not started. `/health` and `/ready` live on
   the data listener (`base_port + 1`). The old single-port admin behavior requires
   `gatebridge.admin.legacy.singleport=true`.
6. **Health checks:** UDP performs a real request/response exchange, gRPC calls the standard
   health service (`grpc-netty-shaded` + `grpc-services`), and WebSocket marks `ONLINE` on a
   successful handshake with telemetry collected separately.
7. **Features kept:** TUI, Telnet, WebSocket telemetry, L4 TCP proxy, event bus/autodiscovery,
   state persistence, multi-protocol pings, overlays and showcase remain. Dead code
   (`NativeTerminal`, `TerminalScanner`, `AnsiEscapeParser`, `HttpHeader`, `HttpHeaderUtils`,
   `ContentType`, `SchedulerOperations`, `HttpMethod`, `c/hexaterminal.c` and stray `.so`
   binaries) was deleted.
8. **Fast-path:** removed the flag/branch from profiles, routing, transport, tests and docs;
   it did not apply to `routeHost` benchmark routes.
9. **RateLimiter:** rewritten with bounded per-client state (max 10,000 entries + idle
   eviction) and an allocation-free ring buffer.
10. **Upstream client:** `JdkHttpProxyClient` replaced by `PooledHttpProxyClient`
    (raw-socket HTTP/1.1 connection pool, keep-alive, TLS hostname verification,
    content-length/chunked/until-close framing, per-connection reusable buffers, simple
    retry and hop-by-hop filtering). `BodyIdleWatchdog` and per-request scheduled tasks were
    removed; `ReverseProxyService` streams via `PooledBodyStream.transferTo`.

### 8.2 Verification and results

- **Tests:** `mvn -B clean verify` (JDK 21): 179 unit tests + 74 integration tests, 0
  failures/errors; checkstyle 0 violations with `failOnViolation=true`. The `java17`
  profile (`mvn -B clean verify -Pjava17` on JDK 21) also passes all 179 + 74 tests. The CI
  matrix runs the native JDK 17 job as well.
- **Edge smoke:** `./scripts/smoke_edge.sh` passed against the packaged `-edge.jar`
  (health/readiness, proxy, admin 401/token Bearer + X-Admin-Token, `/metrics`,
  `--health`/`--ready`).
- **Benchmark (2026-12-23, `BALANCED_1GB`, 2 × 20 s, 0 errors):** 29,527 RPS @ 30k
  offered (baseline 29,840), p50 1.33 ms (1.89), p99 10.52 ms (17.31, −39%), p99 @ 40k
  13.95 ms (38.72 in the diagnosis sweep), gateway CPU ~2.65 cores at 30k (4.18), peak RSS
  640 MiB (667), 0 Full GCs. Full report:
  [docs/benchmarks/2026-12-23-pooled-client.md](benchmarks/2026-12-23-pooled-client.md).
- **Remaining limitation:** OWASP dependency-check cannot be made reliably blocking in
  offline environments where NVD returns 403/fetch errors; it runs in `verify` with
  `failBuildOnCVSS=0` and `failOnError=false`, and `docs/build-workflow.md` documents that a
  release scan needs NVD network/API-key access. JaCoCo thresholds remain 50% line / 40%
  instruction; the proxy path is covered by the existing `ReverseProxyServiceIT`,
  `L7ProxyFixesIT`, `UndertowHttpTransportIT` and smoke test.
- **Docs:** truth pass updated README, architecture, deployment, build workflow, monitoring,
  security, gateway, events, logging, ping contract, TUI/threading docs and added the
  2026-12-23 benchmark report and data.

---

## 9. Resolution — 2026-12-24

### 9.1 Quality gates and dependency security

1. **OWASP dependency-check:** upgraded from 8.4.3 to 12.2.2, moved to the NVD 2.0 JSON
   datafeed with a 24-hour validity cache, `skipTestScope=true`,
   `assemblyAnalyzerEnabled=false`, `ossIndexAnalyzerEnabled=false`. The gate is now
   **blocking** (`failBuildOnCVSS=0`, `failOnError=true`); `NVD_API_KEY` is read from the
   environment and passed in the CI and release workflows. `owasp-suppressions.xml` was
   migrated to the 1.4 suppression schema and contains one documented suppression,
   `CVE-2026-3260` (Undertow multipart/form-data parsing on GET; no fixed 2.3.x/2.4.x
   release yet and GateBridge never invokes Undertow's form/multipart parameter parser).
   The current scan reports 0 vulnerabilities; the rule currently has zero matches in
   the NVD data and is kept as documented protection until a fixed Undertow release is
   adopted. `mvn verify` passes with the gate blocking.
2. **Dependencies:** Undertow 2.3.27.Final, gRPC 1.86.0, protobuf 3.25.9, slf4j 2.0.17.
3. **JaCoCo:** added report generation at `verify` and raised bundle thresholds to
   **70% line / 70% instruction / 55% branch**. New tests cover the pooled upstream
   client parser/reuse/retry paths, route rule/path resolution, response-header scanning
   and reverse proxy service, TUI prompts, node/screen renderers, `NodeView`,
   `ExternalAuthFilter`, `EdgeMain` parsing/help, and `HttpHeaderNames`; plus the
   `TuiPrompts`/renderer tests increased `src-tui` coverage. At the gate change the
   full `verify` coverage measured 74.28% line / 74.74% instruction / 59.40% branch on
   Java 21 and 75.69% line / 76.01% instruction / 59.63% branch with the Java 17 profile;
   after the additional tests in §9.2–§9.3 it is 76.75% line / 76.99% instruction /
   61.36% branch (Java 21) and 78.18% line / 78.27% instruction / 61.59% branch (Java 17).
4. **Test flakiness:** `IngressRoutingIT` now allocates ephemeral backend ports and
   gateway ports in 20000–29999, avoiding ephemeral-port collisions on Linux.
5. **Checkstyle:** fixed the remaining violations; `verify` reports 0 violations.

### 9.2 Performance — optimized proxy hot path

- **What changed:** disabled Undertow's thread-local byte-buffer cache
  (`DefaultByteBufferPool(false, 4096, 2048, 0, 0)`) so short-lived virtual threads no
  longer strand a 4 KiB buffer per request; replaced string/regex/lowercasing work in
  `PooledHttpProxyClient`, `ReverseProxyService`, `RouteRule` and `PathResolver` with
  byte-level parsing, reusable buffers, `HttpHeaderNames` helpers and precomputed route
  structure; switched the `HttpString` cache to `get`/`putIfAbsent`.
- **Benchmark (2026-12-24, `BALANCED_1GB`, 2 × 20 s, 0 errors, 5k–40k offered):**
  p99 **2.12 ms** at 30k and 40k (was 10.52 ms and 13.95 ms on 2026-12-23), proxy p99
  overhead **+0.27 ms** at 30k and **+0.05 ms** at 40k, p50 1.06 ms, gateway CPU
  ~1.05/6 cores at 30k and ~1.31/6 at 40k, peak RSS 381 MiB (was 640 MiB), 0 Full GCs,
  228 Young pauses (avg 0.61 ms, max 4.06 ms). Full report:
  [docs/benchmarks/2026-12-24-optimized-proxy.md](benchmarks/2026-12-24-optimized-proxy.md).
- **Caveat:** the final run used the host's stock settings (`powersave` governor,
  tuned sysctls not applied) rather than the tuned 2026-12-22/23 environment; container
  isolation, cpusets, memory limits and heap were unchanged. The SCG/nginx comparison
  was re-run same-day in one harness under those same stock settings (§9.3).
- **Verification:** `mvn -B clean verify` (JDK 21, OWASP enabled) passes with 270 unit
  tests + 74 integration tests, 0 failures, 0 checkstyle violations, all coverage
  checks met (76.75% line / 76.99% instruction / 61.36% branch), and 0 vulnerabilities.
  `mvn -B clean verify -Pjava17 -Ddependency-check.skip=true` passes the same 270 + 74
  tests and gates on the Java 17 overlay (78.18% line / 78.27% instruction / 61.59%
  branch). `./scripts/smoke_edge.sh` passes against the packaged edge JAR.

### 9.3 Performance — competitive comparison (GateBridge vs Spring Cloud Gateway vs nginx)

- **Harness:** `scripts/bench_compare.sh` + `docker-compose.compare.yml` runs `direct`,
  GateBridge (`BALANCED_1GB`), Spring Cloud Gateway 2023.0.3 / Spring Boot 3.3.5
  (`docker/scg-bench/`, one `StripPrefix=1` route) and nginx (`docker/nginx-bench.conf`,
  keepalive 500) on the same host with disjoint cpusets (upstream `0-1`, proxy `2-7`,
  loadgen `8-11`), 1 GiB memory limits, 256 B payload and interleaved 2 × 20 s runs
  (target order reversed on rep 2), plus warm-up, 5 s telemetry, RSS/cgroup and G1 GC
  logs. 9 offered rates (5k–120k) × 4 targets × 2 reps = 72 runs, 0 errors.
- **Results (2026-12-24, `results/compare-20261224-165739/`):** GateBridge p99 **2.14 ms**
  at 30k, **2.62 ms** at 60k, **3.40 ms** at 100k and 13.36 ms at 120k; SCG p99 2.97 ms
  at 30k, 6.58 ms at 60k, then saturates (190.8 ms at 80k, 4.3–6.3 s at 100k–120k while
  delivering only ~81.5k RPS); nginx p99 2.33 ms at 30k, 2.72 ms at 60k, 3.51 ms at
  100k and 3.63 ms at 120k, with 117k RPS at 120k. GateBridge uses ~2× fewer CPU-seconds
  per request than SCG and 25% less memory (cgroup peak 359 vs 481 MiB), while using
  ~1.6–2.3× more CPU and ~6.7× more memory than nginx. Full report:
  [docs/benchmarks/2026-12-24-competitive-comparison.md](benchmarks/2026-12-24-competitive-comparison.md).
- **Test additions:** `ClusterControllerTest` (all `/v1/*` routes, 9 tests),
  `PathUtilsTest` (directory/JAR/classpath scanning, 6 tests) and 9 additional
  `LocalGatewayAdapterTest` cases covering admin configuration, scheduler lifecycle,
  node management, validation, `authService`, profiles/TCP/scan packages and
  start/stop. `LocalGatewayAdapterTest` now isolates `hexacloud.state.dir` per test, so
  persisted `.state` files from earlier runs cannot leak into cluster assertions.
- **Verification:** `mvn -B clean verify` (JDK 21, OWASP enabled): 270 unit + 74
  integration tests, 0 failures/errors, checkstyle 0, coverage 76.75% line / 76.99%
  instruction / 61.36% branch, 0 vulnerabilities. `mvn -B clean verify -Pjava17
  -Ddependency-check.skip=true`: same 270 + 74 tests, coverage 78.18% line / 78.27%
  instruction / 61.59% branch. `./scripts/smoke_edge.sh` and `git diff --check` pass.
