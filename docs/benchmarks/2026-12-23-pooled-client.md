# Benchmark — Pooled Upstream Client (`BALANCED_1GB`, 2026-12-23)

Follow-up to the [2026-12-22 reference run](2026-12-22-1gb-balanced.md) and
[diagnosis](2026-12-22-diagnosis.md). It re-measures the same isolated container
harness after replacing the JDK `HttpClient` path with `PooledHttpProxyClient`
(raw-socket HTTP/1.1 connection pool, per-connection reusable buffer, no per-request
`ScheduledFuture` watchdog, `transferTo` body streaming).

SUT: working tree based on commit `58dd9ffe5f9887e4f94f6e6c6ea8c462df03e24c` with the
pooled-client changes and cleanup (`BENCH_BUILD=1`, image `gatebridge-bench:local`).
Raw data: [`data/2026-12-23-pooled-client/`](data/2026-12-23-pooled-client/).

## TL;DR

| Metric | 2026-12-22 baseline | 2026-12-23 pooled client | Change |
|---|---:|---:|---:|
| Throughput @ 30k offered | 29,840 RPS, 0 errors | **29,527 RPS, 0 errors** | unchanged (within wrk2 pacing) |
| p50 @ 30k | 1.89 ms | **1.33 ms** | −30% |
| p99 @ 30k | 17.31 ms | **10.52 ms** | **−39%** (1.65× lower) |
| p99 @ 40k | 38.72 ms (20 s diagnosis) | **13.95 ms** | **−64%** (2.8× lower) |
| Gateway CPU @ 30k | 4.18 cores (of 6) | **~2.65 cores** | **−37%** |
| Peak RSS (`VmHWM`) | 667 MiB (cgroup 653 MiB) | **640 MiB** (cgroup 626 MiB) | −27 MiB |
| Heap | `-Xms256m -Xmx512m` | `-Xms256m -Xmx512m` | same |
| Full GC / max GC pause | 0 / 30.0 ms | **0 / 15.5 ms** | tail improved |

At 30k the gateway still trails Spring Cloud Gateway on p99 (5.6 ms measured on this
host), but the p99 gap narrowed from ~3.1× to ~1.9× and GateBridge now uses less CPU per
request than the SCG run (2.65 vs 3.79 cores for ~29.5k RPS). nginx remains far ahead on
throughput and memory (see the [diagnosis](2026-12-22-diagnosis.md) for the comparison
runs, which were not re-run here).

## 1. Method

Same harness (`scripts/bench_docker.sh`, `docker-compose.bench.yml`, `Dockerfile.bench`)
and isolation as the reference run:

| Service | CPU set | Memory limit | Notes |
|---|---|---|---|
| `upstream` | `0-1` (1 P-core) | 1 GiB | `BenchMain` upstream, 256 B body, 0 ms delay |
| `gateway` | `2-7` (3 P-cores, 6 SMT) | 1 GiB | `GB_PROFILE=BALANCED_1GB`, `-Xms256m -Xmx512m`, G1 |
| `loadgen` | `8-11` (2 P-cores) | 1 GiB | `wrk2 -t2 -c256 -R <rate> --latency` |

- **Open-loop**: fixed offered rates 5k / 10k / 20k / 30k / 40k req/s.
- **Warm-up**: 45 s through the gateway at 20k, 20 s direct at 20k.
- **Measurement**: 2 repetitions × 20 s per target and rate, 3 s pause, interleaved
  order (`direct, gateway` then `gateway, direct`), zero errors in all 20 runs.
- **Workload**: `GET /proxy/hello` → upstream `GET /hello`, HTTP/1.1 keep-alive.
- **Telemetry**: 5 s `docker stats` sampler, `/proc/1/status` (`VmHWM`/`VmRSS`/Threads),
  cgroup `memory.peak`, G1 GC log.
- Host: 13th Gen Intel Core i7-13620H, 30 GiB RAM, Linux 7.0.0-48, Temurin 21.0.13.1.
- Repetition count is shorter than the reference run (2 × 20 s vs 5 × 60 s); treat
  these numbers as a regression/improvement measurement of the same harness rather than
  a replacement 60 s statistical reference. The p99 spread across the two reps is small
  (see table).

## 2. Results (median of 2 reps, raw rows in `results.csv`)

| Target | Offered rate | RPS | p50 ms | p99 ms | p99.9 ms | max ms | p99 min..max | Errors |
|---|---:|---:|---:|---:|---:|---:|---|---:|
| direct | 5,000 | 4,927 | 0.81 | 1.81 | 2.25 | 3.8 | 1.80..1.83 | 0 |
| gateway | 5,000 | 4,842 | 1.15 | 7.79 | 12.72 | 14.2 | 7.68..7.91 | 0 |
| direct | 10,000 | 9,675 | 1.06 | 2.38 | 2.80 | 5.1 | 2.32..2.45 | 0 |
| gateway | 10,000 | 9,760 | 1.11 | 7.84 | 12.07 | 17.4 | 6.10..9.58 | 0 |
| direct | 20,000 | 19,344 | 1.02 | 2.35 | 3.02 | 6.4 | 2.23..2.47 | 0 |
| gateway | 20,000 | 19,338 | 1.29 | 8.86 | 14.04 | 19.6 | 8.53..9.20 | 0 |
| direct | 30,000 | 29,526 | 1.02 | 2.16 | 2.80 | 6.1 | 2.12..2.19 | 0 |
| gateway | 30,000 | 29,527 | 1.33 | 10.52 | 14.94 | 21.9 | 10.49..10.54 | 0 |
| direct | 40,000 | 38,674 | 1.18 | 2.43 | 3.01 | 5.4 | 2.32..2.55 | 0 |
| gateway | 40,000 | 39,025 | 1.71 | 13.95 | 18.96 | 27.1 | 13.01..14.89 | 0 |

The `ok` column in `summary.txt` marks points `NO` when RPS is below 99% of offered
rate; this is wrk2 pacing at low rates (and at 40k the upstream itself caps around
38.7k), not request loss: 0 errors in every measured run.

### 2.1 Proxy overhead vs direct (median gateway − median direct)

| Offered rate | Δ p50 ms | Δ p99 ms | Δ p99.9 ms |
|---:|---:|---:|---:|
| 5,000 | +0.34 | +5.98 | +10.47 |
| 10,000 | +0.06 | +5.46 | +9.26 |
| 20,000 | +0.27 | +6.51 | +11.02 |
| 30,000 | +0.31 | +8.36 | +12.14 |
| 40,000 | +0.53 | +11.52 | +15.95 |

p50 overhead is ≤0.53 ms through 40k. At 30k the p99 overhead fell from +14.93 ms
(2026-12-22) to +8.36 ms.

## 3. Resources

### Gateway CPU (median of `docker stats` samples inside gateway runs, 100% = 1 SMT thread)

| Offered rate | Rep 1 CPU % | Rep 2 CPU % | Median cores (of 6) |
|---:|---:|---:|---:|
| 5,000 | 54.6 | 53.1 | 0.54 |
| 10,000 | 107.5 | 96.4 | 1.02 |
| 20,000 | 184.3 | 170.4 | 1.77 |
| 30,000 | 271.0 | 258.7 | 2.65 |
| 40,000 | 337.0 | 357.1 | 3.47 |

### Memory and threads (end of run)

| Metric | Gateway | Upstream |
|---|---:|---:|
| `VmHWM` (peak RSS) | 655,700 kB (640 MiB) | 358,224 kB (350 MiB) |
| `VmRSS` at end | 650,740 kB (635 MiB) | 343,804 kB (336 MiB) |
| cgroup `memory.peak` | 656,240,640 B (626 MiB) | — |
| Threads | 39 | 22 |

Heap stayed at the configured 512 MB cap with 0 Full GCs. The GC log contains 1,579
Young/Mixed evacuation pauses and 672 concurrent mark cycles over ~509 s; max pause
15.5 ms, average pause 5.0 ms, total pause time 11.2 s (2.2% of process uptime).

## 4. Interpretation

- **Tail latency improved substantially at the high end.** At 30k p99 dropped from
  17.31 ms to 10.52 ms and CPU from 4.18 to 2.65 cores, consistent with removing the
  second virtual-thread hop, the JDK `HttpClient` request/response allocations and the
  per-request `BodyIdleWatchdog` scheduled tasks.
- **40k is now usable instead of queueing.** The earlier 20 s sweep at 40k measured
  38,664 RPS with p99 38.72 ms; this run holds ~39k RPS with p99 13.95 ms and 3.47
  gateway cores.
- **Memory is slightly lower, not higher.** Peak RSS is 640 MiB (cgroup 626 MiB) in a
  1 GiB container, still gateway-only headroom (~384 MiB in the container).
- **Remaining gap:** p99 at 30k (10.5 ms) is still ~1.9× Spring Cloud Gateway's
  5.6 ms on this host and ~4.6× nginx's 2.3 ms, and peak throughput is still bounded by
  the ~41k range on 3 P-cores. This report only re-ran GateBridge; the SCG/nginx figures
  are the historical comparison runs linked above.

## 5. Reproduction

```bash
BENCH_BUILD=1 MEM_LIMIT=1g GB_PROFILE=BALANCED_1GB \
GATEWAY_JAVA_OPTS='-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-gateway.log:time,uptime' \
UPSTREAM_JAVA_OPTS='-Xms256m -Xmx256m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-upstream.log:time,uptime' \
RATES='5000 10000 20000 30000 40000' REPS=2 DURATION=20 WARMUP=45 CONNS=256 THREADS=2 PAUSE=3 \
CPUSET_UP=0-1 CPUSET_GW=2-7 CPUSET_LG=8-11 \
scripts/bench_docker.sh
docker compose -f docker-compose.bench.yml down
```

Results are written under `results/<timestamp>/`; the raw tables for this report are in
`docs/benchmarks/data/2026-12-23-pooled-client/`.
