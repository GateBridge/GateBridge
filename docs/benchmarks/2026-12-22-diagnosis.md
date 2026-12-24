# Diagnosis — what the 2026-12-22 benchmark really says

> **Historical document.** This diagnosis describes the JDK `HttpClient` upstream
> path and the design at commit `fc10134`. The follow-up fix (pooled raw-socket
> upstream client, request watchdog removal and dead-code/engine cleanup) and its
> measurements are in [2026-12-23-pooled-client.md](2026-12-23-pooled-client.md).

Follow-up to the [reference benchmark](2026-12-22-1gb-balanced.md). The official run
answered "does it sustain the target?"; this document answers "is that good, compared
with what, and why is it not better?".

Everything below was measured on the same host, same upstream (256 B, 0 ms delay,
HTTP/1.1 keep-alive), same `wrk2` load generator (`-t2 -c256`), same 3 physical P-cores
for the proxy under test (cpuset `2-7` = 6 SMT threads), same 1 GiB container limit and
same `-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch` JVM flags where applicable.

## Verdict

**It is a pass against the internal target and a mid-pack result against the market.**

- Pass: 29,840 RPS at 30k offered, 0 errors, 512 MB heap, 1 GiB container — the
  20,000+ RPS / ≤512 MB goal and the PR #10 number are both beaten.
- Mid-pack: on identical hardware and workload, **Spring Cloud Gateway** reaches a
  similar throughput ceiling (~46k vs ~41k RPS) with **3× better p99 at 30k**
  (5.6 ms vs 17.6 ms) and **28% less RSS** (470 MiB vs 648 MiB).
- **nginx** reaches **~147k RPS** (3.6× GateBridge) with **12× less memory**
  (54 MiB) and p99 2.3 ms at 30k.
- GateBridge costs **~144 µs of CPU per proxied request** vs ~128 µs for Spring Cloud
  Gateway, ~24 µs for nginx and ~16 µs for the upstream itself.
- The 1 GiB profile is **not co-location friendly**: RSS is a flat ~647 MiB from the
  first minute to the end, independent of offered rate. A 1 GiB VPS running GateBridge
  at this configuration has no room for a typical Spring Boot service (usually
  200–400 MiB RSS).

## 1. Saturation curve (GateBridge)

Same container/config as the official run, 20 s per step after 30 s warm-up at 20k:

| Offered rate | RPS | % offered | p50 | p99 | p99.9 | Gateway CPU | State |
|---:|---:|---:|---:|---:|---:|---:|---|
| 30,000 | 29,525 | 98.4% | 1.86 ms | 16.00 ms | 22.38 ms | 406% (4.06 threads) | stable |
| 40,000 | 38,664 | 96.7% | 9.80 ms | 38.72 ms | 46.65 ms | 526% (5.26 threads) | queueing starts |
| 50,000 | 40,480 | 81.0% | 2,600 ms | 4,240 ms | 4,420 ms | 568% (5.68 threads) | collapsed |
| 60,000 | 41,268 | 68.8% | 4,420 ms | 6,440 ms | 6,680 ms | — | collapsed |
| 80,000 | 40,662 | 50.8% | 7,150 ms | 9,790 ms | 10,010 ms | — | collapsed |

The real ceiling on 3 P-cores is **~41k RPS**. At 30k the gateway is already at ~73% of
its ceiling; 40k is the last usable point (p50 9.8 ms, p99 38.7 ms), and above that the
256-connection client queue absorbs the excess and p50 jumps to seconds. The
2,500 in-flight cap is never reached (only 256 client connections exist), so no 503
shedding occurs — the latency is pure service-side queueing.

Per physical P-core: ~13.8k RPS.

## 2. Same-host comparison

Ad-hoc single runs (15–30 s) under the same conditions. Spring Boot 3.3.5 / Spring
Cloud 2023.0.3 with a single `Path=/proxy/**` + `StripPrefix=1` route, default Reactor
Netty settings, same JVM flags. nginx 1.30.9 with `worker_processes auto`, upstream
`keepalive 500`, `proxy_http_version 1.1`, access log off.

| Target | Offered | RPS | p50 | p99 | p99.9 | CPU at that rate | RSS | Errors |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| GateBridge (`BALANCED_1GB`) | 30,000 | 29,684 | 1.87 ms | **17.63 ms** | 25.17 ms | 429% (4.29 threads) | 648 MiB | 0 |
| Spring Cloud Gateway | 30,000 | 29,684 | 1.70 ms | **5.61 ms** | 12.17 ms | 379% (3.79 threads) | 470 MiB | 0 |
| nginx | 30,000 | 29,369 | 1.10 ms | **2.29 ms** | 2.97 ms | n/a | 54 MiB | 0 |
| GateBridge | 40,000 | 38,664 | 9.80 ms | 38.72 ms | 46.65 ms | 526% | 645 MiB | 0 |
| Spring Cloud Gateway | 40,000 | 37,308 | 3.70 ms | 10.06 ms | 17.09 ms | n/a | 470 MiB | 0 |
| nginx | 40,000 | 39,155 | 1.11 ms | 2.50 ms | 3.07 ms | n/a | 54 MiB | 0 |
| GateBridge (ceiling) | 60,000 | 41,268 | 4,420 ms | 6,440 ms | 6,680 ms | 568% | 645 MiB | 0 |
| Spring Cloud Gateway (ceiling) | 50,000 | 46,230 | 389 ms | 2,110 ms | 2,190 ms | n/a | 470 MiB | 0 |
| nginx (ceiling) | 200,000 | 146,995 | 3,120 ms | 3,770 ms | 3,870 ms | 366% | 54 MiB | 0 |
| Upstream direct | 60,000 | 59,047 | 1.26 ms | 2.80 ms | 3.93 ms | — | — | 0 |

Per-request CPU cost (proxy CPU / achieved RPS):

| Target | µs of CPU per request | RPS per physical P-core |
|---|---:|---:|
| Upstream direct (HTTP server only, 1 P-core) | ~16 | ~59,000 |
| nginx (3 P-cores, at 147k) | ~24 | ~49,000 |
| Spring Cloud Gateway (3 P-cores, at 30k) | ~128 | ~15,400 |
| GateBridge (3 P-cores, at 30k) | ~144 | ~13,800 |

Reading of the comparison:

- **Throughput** is in the same class as Spring Cloud Gateway (GateBridge ~41k vs SCG
  ~46k ceiling, i.e. SCG is ~12% higher). That is a reasonable result for a Java
  framework proxy, but it is not competitive with native proxies (nginx is 3.6× higher).
- **Tail latency is the weak point.** At 30k RPS, GateBridge p99 is 3.1× SCG and 7.7×
  nginx. Its p50 is also 1.7× SCG. The latency gap exists at every rate from 5k upward
  (see the reference report overhead table), so it is structural, not a 30k-only effect.
- **Memory is the second weak point.** 648 MiB vs 470 MiB for SCG and 54 MiB for nginx.
  This is not a leak (see §4), it is the committed 512 MB heap + pre-touch + per-request
  buffers, and it is paid even when idle after warm-up.

## 3. Why GateBridge loses on CPU and tail latency

The request path in `BenchMain` is:

1. Undertow IO thread parses the request, then dispatches the exchange to a **virtual
   thread pool** (`UndertowHttpTransport`, `ThreadManager.newVirtualThreadPool()`).
2. `ReverseProxyService` copies all request headers into a new `LinkedHashMap`, adds
   `X-Forwarded-*` headers, and builds the upstream URL by string concatenation.
3. `JdkHttpProxyClient` copies the headers again, scans `Connection` tokens, builds a
   `URI`, an `HttpRequest` and a `BodyPublisher`, then calls the **blocking JDK
   `HttpClient.send()`** on a *second* virtual-thread executor.
4. `ReverseProxyService` copies the response headers into another map, opens an
   `InputStream`, allocates an **8 KiB `byte[]` per request** and streams the 256 B body
   through `InputStream`/`OutputStream`, scheduling a **per-request timeout task** on a
   shared `ScheduledThreadPoolExecutor` (`BodyIdleWatchdog`) and cancelling it at the end.

This is a lot of machinery per request compared to a pooled NIO proxy:

- Two virtual-thread hops per request (Undertow dispatch + JDK HttpClient executor) and
  a blocking `send()`.
- Many short-lived allocations per request: header maps, `StringBuilder`, `URI`,
  `HttpRequest`, watchdog, 8 KiB buffer, response headers copy.
- The watchdog `ScheduledFuture` is cancelled but stays in the executor queue until its
  5 s deadline expires. At 20k RPS the heap histogram showed **89,174 live
  `ScheduledFutureTask` instances** (~6.4 MB) — roughly 4.5 s worth of requests queued
  in the scheduler. Every request also creates and cancels a task, contending on one
  scheduler thread.
- The 8 KiB body buffer is allocated per request even for a 256 B body.
- Undertow's `DefaultByteBufferPool$ThreadLocalData` showed ~12.5k live instances after
  load, i.e. per-thread buffer-pool state is also accumulating.

By contrast, Spring Cloud Gateway runs on Netty event loops with pooled direct buffers
and no per-request thread hop; nginx does the same in C with connection-level buffers.

### GC is a symptom, not the root cause

From the official 56-minute run (`-Xlog:gc`):

- Live set after a forced full GC following the 20k run: **43 MB**. The heap is not
  leaking.
- During load the heap sits at ~440 MB used / 512 MB max, because the allocation rate is
  high relative to the heap and G1 keeps occupancy high.
- **7,018** young/mixed evacuation pauses, p99 8.5 ms, max 30.0 ms; **1,675 G1
  concurrent mark cycles** (~76 s of concurrent marking, one cycle every ~2 s).
- Raising the heap to 768 MB (`-Xmx768m`) increased RSS to **911 MiB** of the 1 GiB
  limit and made 30k p99 **worse** (23.2 ms vs 17.6 ms). So "give it more heap" is not
  the fix; reducing allocations is.

## 4. What this means for a 1 GiB deployment with other services

The `BALANCED_1GB` profile is documented as "recommended for 1 GB VPS / Docker
containers". Measured behavior:

- Container RSS is **647 MiB median, 651 MiB max**, and the sampler shows ~645 MiB
  already at 30k and at 80k — the footprint is flat and paid as soon as the JVM starts
  with `-Xms256m -Xmx512m -XX:+AlwaysPreTouch`.
- A typical Spring Boot 3 service needs ~200–400 MiB RSS depending on heap flags and
  dependencies (the Spring Cloud Gateway test itself used 470 MiB under load with the
  same 512 MB heap).
- Therefore on a 1 GiB box: GateBridge + a Spring Boot service does **not** fit at load
  (647 + 250+ + OS > 1024 MiB). nginx (54 MiB) + a Spring Boot service does fit. Spring
  Cloud Gateway (470 MiB) + a small Spring Boot service is marginal.
- If the 1 GiB target means "the gateway alone fits in a 1 GiB container", it passes
  with ~370 MiB headroom. If it means "a 1 GiB VPS can run the gateway and the services
  it fronts", it does not.

## 5. Was the benchmark itself a fair/strong test?

The methodology is solid for what it measures, but the workload is the easiest possible:

- 256 B response, 0 ms upstream delay, no TLS, HTTP/1.1 keep-alive, single upstream,
  same physical host for client and server.
- TLS termination, larger bodies, connection churn and cross-host networking will all
  reduce throughput and increase CPU cost; none of those were measured.
- The official 30k result is ~73% of the measured ~41k ceiling, so "29,840 RPS" is not
  a capacity number; the capacity on 3 P-cores is ~41k, and on a 6-core box with more
  headroom it would scale with cores but not per-core efficiency.
- The comparison runs are single 15–30 s runs without the 5-rep protocol of the official
  run. They are consistent with the official numbers (GateBridge 29.7k / p99 17.6 ms at
  30k vs 29.8k / p99 17.3 ms median), but should be treated as indicative, not as a
  second official benchmark. Raw outputs are in `comparison.csv` and
  `results/compare-20261222/`.

## 6. What to do next (ordered by impact)

1. **Replace the upstream client path.** Use pooled NIO/Netty or a raw-socket pool
   instead of JDK `HttpClient.send()` on virtual threads; avoid the double thread hop.
2. **Remove per-request allocations**: reuse header maps, skip `URI`/`HttpRequest`
   rebuilds, stream small bodies without an 8 KiB buffer, and replace the per-request
   `ScheduledFuture` watchdog with a timer wheel or connection-level idle timeout.
3. **Re-measure GC after (2)**; only then decide whether the 512 MB heap needs tuning
   (and test Generational ZGC inside the 1 GiB limit).
4. **Re-run the official 5-rep suite** and add a comparison harness for SCG/nginx so the
   claims are reproducible, plus TLS and larger-body scenarios.
5. **Adjust the 1 GiB positioning** until RSS is reduced: the current profile is a
   gateway-only container profile, not a gateway-plus-apps VPS profile.
