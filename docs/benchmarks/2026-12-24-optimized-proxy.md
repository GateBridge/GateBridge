# Benchmark — Optimized Proxy Hot Path (`BALANCED_1GB`, 2026-12-24)

Follow-up to the [2026-12-23 pooled-client run](2026-12-23-pooled-client.md),
[2026-12-22 reference](2026-12-22-1gb-balanced.md) and
[diagnosis](2026-12-22-diagnosis.md). After the pooled upstream client removed the
per-request watchdog and the JDK `HttpClient` hop, this pass removed the remaining
per-request allocation and buffer-pool pressure in Undertow, the reverse-proxy
service, the routing rules and the pooled client parser.

SUT: working tree based on `e20227c` (`master`) with the optimizations below
(`BENCH_BUILD=1`, image `gatebridge-bench:local`). Raw data:
[`data/2026-12-24-optimized-proxy/`](data/2026-12-24-optimized-proxy/).

## TL;DR

| Metric | 2026-12-23 pooled client | **2026-12-24 optimized** | Change |
|---|---:|---:|---:|
| Throughput @ 30k offered | 29,527 RPS, 0 errors | **29,528 RPS, 0 errors** | unchanged (wrk2 pacing) |
| Throughput @ 40k offered | 39,025 RPS, 0 errors | **39,367 RPS, 0 errors** | +0.9% |
| p50 @ 30k | 1.33 ms | **1.06 ms** | −20% |
| p99 @ 30k | 10.52 ms | **2.12 ms** | **−80%** (4.96× lower) |
| p99.9 @ 30k | 14.94 ms | **3.02 ms** | **−80%** (4.95× lower) |
| p99 @ 40k | 13.95 ms | **2.12 ms** | **−85%** (6.58× lower) |
| Proxy overhead p99 @ 30k vs direct | +8.36 ms | **+0.27 ms** | 31× smaller |
| Proxy overhead p99 @ 40k vs direct | +11.52 ms | **+0.05 ms** | ~230× smaller |
| Gateway CPU @ 30k (of 6 pinned SMT threads) | ~2.65 cores | **~1.05 cores** | −60% |
| Gateway CPU @ 40k | ~3.47 cores | **~1.31 cores** | −62% |
| Peak RSS (`VmHWM`) | 640 MiB | **381 MiB** | −259 MiB (−40%) |
| cgroup `memory.peak` | 626 MiB | **366 MiB** | −260 MiB (−42%) |
| Heap | `-Xms256m -Xmx512m` | `-Xms256m -Xmx512m` | same |
| Full GC / max GC pause | 0 / 15.5 ms | **0 / 4.06 ms** | 3.8× shorter max pause |
| GC pauses over ~505 s | 1,579 (avg 5.0 ms) | **228 (avg 0.61 ms)** | 6.9× fewer pauses |

Tail latency is now close to the direct upstream path: at 30k the gateway adds
**0.27 ms** at p99 (1.85 ms direct → 2.12 ms gateway), and at 40k **0.05 ms**
(2.06 ms → 2.12 ms). p50 overhead is 0.06–0.20 ms across the whole range.

> **Environment caveat.** This final run was measured with the host's stock settings
> (`powersave` governor, turbo on, swap enabled, default host sysctls), whereas the
> 2026-12-23 reference was measured after host tuning (`performance` governor, turbo
> off, swap off, tuned host sysctls). Container-level settings (disjoint cpusets,
> 1 GiB memory limits, per-container sysctls, 512 MB heap, same harness) are identical.
> Because the earlier run had the more favorable host tuning, the improvements above
> are conservative; still, treat cross-day comparisons as directional and the same-day
> intermediate run below as the direct attribution for the last change. The
> same-condition SCG/nginx comparison is in the
> [2026-12-24 competitive comparison](2026-12-24-competitive-comparison.md).

## 1. What changed

| Area | Change | File |
|---|---|---|
| Undertow buffer pool | `DefaultByteBufferPool(false, 4096, 2048, 0, 0)`: disables the thread-local cache (`threadLocalCacheSize=0`) that stranded one 4 KiB pooled buffer per short-lived virtual thread until GC, and enlarges the shared pool from 512 to 2048 buffers | `UndertowHttpTransport.java` |
| Upstream response parser | Removed `BufferedInputStream`, `readLine`, regexes and per-header lowercasing; status line and headers are parsed as bytes from the connection's reusable line buffer; allocation-free hop-by-hop / `Connection` token checks | `PooledHttpProxyClient.java`, `HttpHeaderNames.java` |
| Response header scan | Single pass over upstream headers extracts telemetry headers and `Connection` values without temporary `Set`/`Map` allocations or lowercased strings | `ReverseProxyService.java` |
| Undertow header strings | Cache lookup uses `get` + `putIfAbsent` instead of `computeIfAbsent` on the hot path | `UndertowHttpResponseImpl.java` |
| Routing | `RouteRule` precomputes path kind/prefix and does manual host/path/rewrite matching instead of regex + `replaceFirst`; `PathResolver` uses `Locale.ROOT` and reuses the uppercased path for local route lookup | `RouteRule.java`, `PathResolver.java` |

The last change alone (the Undertow buffer pool) is visible in the same-day
intermediate run `results/20261224-154909` (same untuned host, 1 rep × 15 s, 30k/40k):
p99 5.45 ms @30k and 6.20 ms @40k before the pool fix versus 2.12 ms and 2.12 ms in
this final 2 × 20 s run. The earlier 2026-12-24 opt1 run is short and single-rep, so
use it only for attribution, not as a statistical reference.

## 2. Method

Same harness as the 2026-12-23 run: `scripts/bench_docker.sh`,
`docker-compose.bench.yml`, `Dockerfile.bench` (no cache mount).

| Service | CPU set | Memory limit | Notes |
|---|---|---|---|
| `upstream` | `0-1` (1 P-core) | 1 GiB | `BenchMain` upstream, 256 B body, 0 ms delay |
| `gateway` | `2-7` (3 P-cores, 6 SMT) | 1 GiB | `GB_PROFILE=BALANCED_1GB`, `-Xms256m -Xmx512m`, G1 |
| `loadgen` | `8-11` (2 P-cores) | 1 GiB | `wrk2 -t2 -c256 -R <rate> --latency` |

- **Open-loop**: fixed offered rates 5k / 10k / 20k / 30k / 40k req/s.
- **Warm-up**: 45 s through the gateway at 20k, 20 s direct at 20k.
- **Measurement**: 2 repetitions × 20 s per target and rate, 3 s pause, interleaved
  target order (`direct, gateway` on rep 1; `gateway, direct` on rep 2), 0 errors in
  all 20 runs.
- **Workload**: `GET /proxy/hello` → upstream `GET /hello`, HTTP/1.1 keep-alive.
- **Telemetry**: 5 s `docker stats` sampler, `/proc/1/status` (`VmHWM`/`VmRSS`/Threads),
  cgroup `memory.peak`, G1 GC log.
- Host: 13th Gen Intel Core i7-13620H, 30 GiB RAM, Linux 7.0.0-48, Temurin 21.0.13.1.
- The gateway image was rebuilt from the current working tree (`BENCH_BUILD=1`).

The `ok` column in `summary.txt` marks points `NO` when RPS is below 99% of offered
rate; this happens for the direct upstream path too and reflects wrk2's effective
schedule, not gateway request loss: every run had 0 errors and direct/gateway RPS match.

## 3. Results (median of 2 reps, raw rows in `results.csv`)

| Target | Offered rate | RPS | p50 ms | p99 ms | p99.9 ms | max ms | p99 min..max | Errors |
|---|---:|---:|---:|---:|---:|---:|---|---:|
| direct | 5,000 | 4,927 | 0.82 | 1.85 | 2.05 | 3.1 | 1.85..1.85 | 0 |
| gateway | 5,000 | 4,927 | 0.88 | 1.90 | 2.12 | 3.3 | 1.90..1.91 | 0 |
| direct | 10,000 | 9,847 | 0.83 | 1.83 | 2.09 | 4.5 | 1.83..1.83 | 0 |
| gateway | 10,000 | 9,672 | 1.00 | 2.03 | 2.78 | 4.6 | 2.00..2.06 | 0 |
| direct | 20,000 | 19,515 | 0.93 | 1.95 | 2.25 | 4.5 | 1.94..1.96 | 0 |
| gateway | 20,000 | 19,515 | 1.01 | 2.14 | 3.27 | 5.3 | 2.07..2.21 | 0 |
| direct | 30,000 | 29,528 | 0.85 | 1.85 | 3.40 | 9.8 | 1.82..1.89 | 0 |
| gateway | 30,000 | 29,528 | 1.06 | 2.12 | 3.02 | 5.0 | 2.11..2.13 | 0 |
| direct | 40,000 | 39,367 | 0.98 | 2.06 | 2.29 | 5.6 | 2.06..2.07 | 0 |
| gateway | 40,000 | 39,367 | 1.06 | 2.12 | 2.88 | 5.0 | 2.11..2.12 | 0 |

### 3.1 Proxy overhead vs direct (median gateway − median direct)

| Offered rate | Δ p50 ms | Δ p99 ms | Δ p99.9 ms |
|---:|---:|---:|---:|
| 5,000 | +0.06 | +0.05 | +0.06 |
| 10,000 | +0.17 | +0.20 | +0.69 |
| 20,000 | +0.08 | +0.19 | +1.03 |
| 30,000 | +0.20 | +0.27 | −0.39 |
| 40,000 | +0.08 | +0.05 | +0.58 |

At 30k and 40k the gateway p99 (2.12 ms) is within 0.27 ms and 0.05 ms of the
unproxied upstream. The p99.9 spread at 30k is dominated by one direct outlier
(4.39 ms in rep 2) rather than the gateway.

## 4. Resources

### Gateway CPU (median of `docker stats` samples during each rate's two runs, 100% = 1 SMT thread)

| Offered rate | Gateway CPU % | Median cores (of 6) |
|---:|---:|---:|
| 5,000 | ~32% | 0.32 |
| 10,000 | ~44% | 0.44 |
| 20,000 | ~81% | 0.81 |
| 30,000 | ~105% | 1.05 |
| 40,000 | ~131% | 1.31 |

### Memory, threads and GC (end of run)

| Metric | Gateway | Upstream |
|---|---:|---:|
| `VmHWM` (peak RSS) | 389,944 kB (381 MiB) | 356,588 kB (348 MiB) |
| `VmRSS` at end | 378,652 kB (370 MiB) | 345,196 kB (337 MiB) |
| cgroup `memory.peak` | 383,549,440 B (366 MiB) | — |
| Threads | 38 | 22 |

Gateway GC log: 228 Young pauses over 505 s (no Full GC, no Mixed/Remark/Cleanup
pauses, no concurrent mark cycles), average pause 0.61 ms, p99 pause 1.56 ms, max pause
4.06 ms, total pause time 0.138 s (0.03% of process uptime). Heap occupancy after GC
stayed around 35 MB within the 257 MB currently committed region; max heap is 512 MB.

## 5. Interpretation

- **The gateway is no longer adding measurable tail latency at these rates.** p99 at
  30k and 40k is 2.12 ms, with 0.05–0.27 ms over the direct upstream. This closes the
  tail-latency gap that was the main weakness in the 2026-12-22 diagnosis.
- **CPU and GC pressure dropped sharply.** At 30k the gateway now uses ~1.05 of 6
  pinned SMT threads (was 2.65 after the pooled-client rewrite and 4.18 in the
  original reference), with 6.9× fewer GC pauses and a 3.8× shorter worst pause. The
  reduction matches removing per-request buffer stranding in Undertow's thread-local
  pool plus per-request header/string allocations in the parser and router.
- **Memory headroom increased.** Peak RSS fell from 640 MiB to 381 MiB (cgroup 366 MiB)
  in the 1 GiB container, leaving room for co-located workloads that was not there
  before.
- **Remaining limits:** this is a 2 × 20 s run on one host with stock (untuned) host
  settings; the 5-run × 60 s tuned reference protocol was not repeated in full. The
  same-host comparison against Spring Cloud Gateway and nginx was re-run in the
  [2026-12-24 competitive comparison](2026-12-24-competitive-comparison.md): along with
  this report's parity with the direct path, GateBridge matches nginx p99 through 100k
  offered and stays ahead of SCG at every rate measured.

## 6. Reproduction

```bash
BENCH_BUILD=1 BENCH_IMAGE=gatebridge-bench:local LOADGEN_IMAGE=gatebridge-loadgen:local \
MEM_LIMIT=1g GB_PROFILE=BALANCED_1GB \
GATEWAY_JAVA_OPTS='-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-gateway.log:time,uptime' \
UPSTREAM_JAVA_OPTS='-Xms256m -Xmx256m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-upstream.log:time,uptime' \
RATES='5000 10000 20000 30000 40000' REPS=2 DURATION=20 WARMUP=45 CONNS=256 THREADS=2 PAUSE=3 \
CPUSET_UP=0-1 CPUSET_GW=2-7 CPUSET_LG=8-11 \
scripts/bench_docker.sh
docker compose -f docker-compose.bench.yml down
```

Results are written under `results/<timestamp>/`; the raw tables for this report are in
`docs/benchmarks/data/2026-12-24-optimized-proxy/`.
