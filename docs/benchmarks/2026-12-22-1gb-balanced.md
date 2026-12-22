# Reference Benchmark — `BALANCED_1GB` (2026-12-22)

Post-Phase-3 reference run of the GateBridge HTTP reverse proxy, replacing the
exploratory sanity check (single run, 13 tiers, closed-loop client, CPU/RAM columns
measured on the load generator). This run removes those caveats: open-loop `wrk2`,
isolated containers with disjoint CPU sets, 90 s JIT warm-up, 5 repetitions × 60 s per
point, host kernel tuning, explicit profile and per-container SUT telemetry.

SUT commit: `fc1013414e394e95755f5a2a72bd97080f732ef7` (`master`, clean working tree).

## TL;DR

| Metric | Result |
|---|---|
| Peak sustained throughput | **29,840 RPS** (offered 30,000 RPS, 99.5% goodput), **0 errors** |
| Latency @ peak (median of 5 reps) | p50 **1.89 ms**, p99 **17.31 ms**, p99.9 26.21 ms |
| Gateway latency overhead @ peak (vs direct) | +0.79 ms p50, +14.93 ms p99 |
| Gateway CPU @ peak | 4.18 of 6 pinned SMT threads (70%) |
| Gateway memory @ peak | VmHWM **667 MiB** (RSS), cgroup peak **653 MiB**, heap capped at 512 MB |
| Gateway GC | 0 full GCs; 7,018 young/mixed pauses, max 30.0 ms, p99 8.5 ms, 1.4% total pause time; 1,675 G1 concurrent mark cycles |
| Upstream + loadgen memory | 611 MiB VmHWM / 8 MiB peak RSS |

This meets the 20,000+ RPS / ≤512 MB heap design target and roughly doubles the
historical PR #10 figure (14,892 RPS with `-Xms256m -Xmx512m`, closed-loop) — see
[Comparison with PR #10](#comparison-with-pr-10).

## 1. What changed vs. the exploratory run

| Caveat in the exploratory run | This run |
|---|---|
| Sanity check, not comparable | Fixed, documented, versioned artifacts |
| Closed-loop virtual-thread client co-located on the same JVM/host | `wrk2` open-loop in a separate container and cpuset |
| No `wrk2` open-loop | `wrk2 -t2 -c256 -R <rate> --latency` |
| No container isolation | 3 containers, 1 GiB memory limit each, disjoint cpusets |
| 2 s warm-up, 1 run, 3 s duration | 90 s warm-up, 5 reps × 60 s, 5 s pause, interleaved target order |
| No kernel tuning | Governor `performance`, turbo off, swap off, network sysctls |
| Default profile | Explicit `GB_PROFILE=BALANCED_1GB` |
| CPU/RAM columns were the load generator's JVM | Per-container CPU and memory (`docker stats`, `/proc/1/status`, `memory.peak`) |
| Proxy limited to 512 MB without RSS | `MEM_LIMIT=1g`, `-Xmx512m`, RSS and cgroup peak measured |

## 2. Environment

| Item | Value |
|---|---|
| CPU | 13th Gen Intel Core i7-13620H (6 P-cores + 4 E-cores, 16 threads) |
| Host RAM | 30 GiB |
| Kernel | `Linux 7.0.0-48-generic` |
| Docker | 29.1.3 |
| JVM | Eclipse Temurin 21.0.13.1 LTS |
| Load generator | `wrk2` (giltene/wrk2), 2 threads, 256 connections |
| Gateway | `gatebridge-bench:local` @ `fc10134` |
| Workload | `GET /proxy/hello` → upstream `GET /hello`, 256 B payload, 0 ms delay, HTTP/1.1 keep-alive |

Host tuning applied before the run (recorded in `env.txt`):

- `scaling_governor=performance` on all CPUs; `intel_pstate/no_turbo=1`
- swap disabled (`swapoff -a`)
- `net.core.somaxconn=65535`, `net.ipv4.tcp_max_syn_backlog=65535`,
  `net.core.netdev_max_backlog=65535`, `net.ipv4.tcp_tw_reuse=1`,
  `net.ipv4.ip_local_port_range=1024 65535`
- The same network sysctls are also set per container in `docker-compose.bench.yml`
  (the gateway container reports `somaxconn=65535`, `tcp_max_syn_backlog=65535`,
  `tcp_tw_reuse=1`, `ip_local_port_range=1024 65535`)

## 3. Isolation and SUT configuration

| Service | CPU set | Physical cores | Memory limit | Notes |
|---|---|---|---|---|
| `upstream` | `0-1` | 1 (SMT pair) | 1 GiB | `BenchMain` upstream, 2 IO threads |
| `gateway` | `2-7` | 3 (SMT pairs) | 1 GiB | `GB_PROFILE=BALANCED_1GB`, `-Xms256m -Xmx512m` |
| `loadgen` | `8-11` | 2 (SMT pairs) | 1 GiB | `wrk2` only |
| Host desktop apps | `12-15` | 2 E-cores | — | Firefox, VS Code, language server moved off the P-cores |

Gateway JVM flags:

```text
-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError
-Xlog:gc:file=/results/gc-gateway.log:time,uptime
```

Gateway startup log confirms the effective configuration:

```text
[BenchMain] gateway ready: http://0.0.0.0:4001/proxy/** -> [http://upstream:3001]/hello
            | profile=BALANCED_1GB | cap=2500 | cpus=6 | maxHeap=512MB
```

`BALANCED_1GB` = 500-socket upstream pool, 2,500 in-flight request cap (HTTP 503
shedding above it), 64-buffer pool, fast-path flag enabled, maxConnections 2500,
Undertow IO threads `max(6/2, 2) = 3`, worker threads `6 × 2 = 12`.

**Fast-path note.** `/proxy/**` is registered via `routeHost`, not
`@RouteMapping(fastPath=true)`, so the route is not marked as fast-path. Even with
`BALANCED_1GB.isFastPathEnabled() = true`, benchmark traffic traverses the full
pipeline (filters, path resolution, load balancer, proxy adapter, response writer).

## 4. Load model

- Offered rates: 2,000 / 5,000 / 10,000 / 20,000 / 30,000 req/s (constant, open-loop).
- Warm-up: 90 s through the gateway at 10,000 req/s, 20 s direct, once before measuring.
- Measurement: 5 repetitions × 60 s per target and rate, 5 s pause between runs.
- Order: `direct, gateway` on odd reps and `gateway, direct` on even reps, so time drift
  affects both targets equally.
- Targets: `direct = http://upstream:3001/hello` (no proxy) and
  `gateway = http://gateway:4001/proxy/hello`; both return the same 256 B body.
- Errors counted: non-2xx/3xx responses plus socket errors.

## 5. Results

Median of 5 repetitions. `p99 min..max` shows the spread across repetitions.

| Target | Offered rate | RPS | % of offered | p50 ms | p99 ms | p99.9 ms | max ms | p99 min..max | Errors |
|---|---:|---:|---:|---:|---:|---:|---:|---|---:|
| direct | 2,000 | 1,979 | 98.95% | 0.99 | 2.46 | 2.89 | 4.8 | 1.76..2.49 | 0 |
| gateway | 2,000 | 1,991 | 99.55% | 0.95 | 2.06 | 6.80 | 12.4 | 2.02..9.12 | 0 |
| direct | 5,000 | 4,975 | 99.50% | 0.82 | 1.86 | 2.11 | 5.1 | 1.84..2.51 | 0 |
| gateway | 5,000 | 4,975 | 99.50% | 0.98 | 3.46 | 8.07 | 14.1 | 3.43..3.85 | 0 |
| direct | 10,000 | 9,949 | 99.49% | 0.84 | 1.89 | 2.18 | 6.2 | 1.87..2.15 | 0 |
| gateway | 10,000 | 9,947 | 99.47% | 1.12 | 6.90 | 10.42 | 16.8 | 6.54..9.06 | 0 |
| direct | 20,000 | 19,896 | 99.48% | 0.93 | 1.94 | 2.23 | 5.7 | 1.90..2.30 | 0 |
| gateway | 20,000 | 19,895 | 99.48% | 1.44 | 9.96 | 15.38 | 32.4 | 9.81..10.23 | 0 |
| direct | 30,000 | 29,671 | 98.90% | 1.10 | 2.38 | 2.84 | 7.2 | 2.15..2.57 | 0 |
| gateway | 30,000 | 29,840 | 99.47% | 1.89 | 17.31 | 26.21 | 49.1 | 16.59..111.74 | 0 |

No errors (non-2xx or socket) were recorded in any of the 50 measured runs.
`summary.txt` marks `direct` at 2,000 and 30,000 as `NO` because its automated check
requires ≥99% of the offered rate and those points landed at 98.9%; the shortfall is
wrk2's rate pacing, not loss — see [Anomalies](#anomalies-and-noise).

### 5.1 Proxy overhead

Median gateway latency minus median direct latency, same rate and repetition schedule:

| Offered rate | Δ p50 ms | Δ p99 ms | Δ p99.9 ms |
|---:|---:|---:|---:|
| 2,000 | -0.04 | -0.40 | +3.91 |
| 5,000 | +0.16 | +1.60 | +5.96 |
| 10,000 | +0.28 | +5.01 | +8.24 |
| 20,000 | +0.51 | +8.02 | +13.15 |
| 30,000 | +0.79 | +14.93 | +23.37 |

Throughput through the gateway is indistinguishable from the direct baseline at every
rate (within wrk2's ~0.5% pacing quantisation). The proxy's cost shows up in the tail:
p50 overhead stays below 1 ms, while p99 overhead grows from ~1.6 ms at 5k to ~15 ms at
30k. At 30k the direct baseline's p99 is 2.4 ms, so essentially all of the gateway's
17.3 ms p99 comes from queueing inside the gateway.

### 5.2 SUT resource usage

CPU from the 5 s `docker stats` sampler, attributed to the 60 s measurement window of
each phase (medians across samples in those windows). 100% = one SMT thread.

| Target | Offered rate | Gateway CPU (cores of 6) | Gateway CPU max | Upstream CPU (cores of 2) | Loadgen CPU (cores of 4) |
|---|---:|---:|---:|---:|---:|
| direct | 2,000 | 0.00 | 1.8% | 0.06 | 0.07 |
| direct | 5,000 | 0.00 | 0.2% | 0.11 | 0.18 |
| direct | 10,000 | 0.00 | 0.2% | 0.18 | 0.27 |
| direct | 20,000 | 0.00 | 0.4% | 0.32 | 0.43 |
| direct | 30,000 | 0.00 | 0.2% | 0.47 | 0.50 |
| gateway | 2,000 | 0.47 | 62.7% | 0.06 | 0.11 |
| gateway | 5,000 | 1.01 | 115.6% | 0.12 | 0.20 |
| gateway | 10,000 | 1.69 | 186.9% | 0.21 | 0.30 |
| gateway | 20,000 | 2.95 | 314.5% | 0.37 | 0.49 |
| gateway | 30,000 | 4.18 | 438.3% | 0.54 | 0.63 |

Memory, measured after the campaign on the live containers (peak values, so they cover
the whole run):

| Metric | Gateway | Upstream |
|---|---:|---:|
| `VmHWM` (peak RSS) | 683,112 kB (667 MiB) | 626,184 kB (611 MiB) |
| `VmRSS` (end of run) | 683,112 kB (667 MiB) | 615,604 kB (601 MiB) |
| cgroup `memory.peak` | 684,892,160 B (653 MiB) | — |
| cgroup `memory.current` | 684,699,648 B (653 MiB) | — |
| Threads | 43 | 22 |

The gateway stays at 65% of its 1 GiB container limit at peak. The load generator uses
under 1 core and 8 MiB, so it is never the bottleneck; the upstream uses at most 0.54
cores of its 2.

### 5.3 Garbage collection (gateway)

Parsed from `-Xlog:gc` over the full 3,373 s run:

| Metric | Gateway | Upstream |
|---|---:|---:|
| Young/mixed evacuation pauses | 7,018 | 268 |
| Remark + cleanup pauses | 3,350 | — |
| Total pause time | 48.5 s (1.44% of wall clock) | 0.40 s |
| Max pause | 29.99 ms | 6.66 ms |
| p99 young pause | 8.51 ms | 2.96 ms |
| Max heap before GC | 463 MB of 512 MB | 313 MB |
| Max heap after GC | 430 MB | 7 MB |
| Full GCs | 0 | 0 |
| G1 concurrent mark cycles | 1,675 (75.9 s total) | — |

No Full GC, no allocation failure, and the heap never exceeded the 512 MB ceiling.
Pause times stay in the single-digit-to-low-tens-of-milliseconds range, which is
consistent with the 17 ms p99 at 30k RPS.

## 6. Analysis

1. **Linear scaling to 30k with flat latency below 10k.** p50 rises from 0.95 ms at 2k
   to 1.89 ms at 30k; p99 stays under 7 ms up to 10k and grows to 17.3 ms at 30k as
   in-flight concurrency rises. At 30k RPS and 3.44 ms mean latency (wrk2, rep 1),
   Little's law gives ~103 requests in flight on average, well below the 2,500 cap, so
   the cap was not exercised and no 503 shedding occurred (0 errors).
2. **The gateway is not saturated at 30k, but headroom is limited.** It uses 4.18 of 6
   SMT threads (70%) at 30k, and the load generator and upstream have ample headroom.
   30k offered was the ceiling of the sweep, so 29,840 RPS is a lower bound on capacity.
   A follow-up saturation sweep on the same cpuset puts the real ceiling at **~41k RPS**
   (see the [diagnosis](2026-12-22-diagnosis.md)); 30k is ~73% of that ceiling.
3. **CPU cost per request is ~0.14 ms of one thread** at 30k (4.18 cores / 29,840
   RPS), down from ~0.24 ms at 2k where fixed per-request scheduling dominates. The
   inverse relationship is expected: fixed overheads amortise as load rises.
4. **Memory is bounded by the heap, not by concurrency.** RSS plateaus at 667 MiB with
   `AlwaysPreTouch`, no Full GC and max live set 430 MB. 1 GiB container limit leaves
   ~330 MiB headroom.
5. **Tail latency at 30k is proxy queueing, not GC.** Max GC pause is 30 ms and p99 is
   8.3 ms; the direct baseline's p99 at 30k is 2.4 ms. The 17.3 ms p99 reflects the
   request queueing in the gateway (IO threads + worker pool) under 30k open-loop load.

### Comparison with PR #10

| | PR #10 (historical) | This run |
|---|---|---|
| Client | closed-loop, N clients | `wrk2` open-loop, fixed rate |
| Peak reported | 14,892.4 RPS @ 25,000 clients | **29,840 RPS** @ 30,000 offered |
| Error rate | 0.00% | 0.00% (0 errors in 50 runs) |
| Heap | `-Xms256m -Xmx512m` | `-Xms256m -Xmx512m` |
| Profile | default | `BALANCED_1GB` |
| Raw data | not versioned | `docs/benchmarks/data/2026-12-22-1gb-balanced/` |

The two are not methodologically identical (closed-loop concurrency vs. open-loop rate),
so the ~2× figure is directional. What is directly comparable is the design target —
20,000+ RPS with a ≤512 MB heap — which this run exceeds with 0 errors, and the fact
that the full proxy pipeline (no fast-path route) sustains the rate.

### Anomalies and noise

- **`direct` at 2,000 and 30,000 RPS under-delivers by ~1%.** Per-rep values are
  bimodal: 1,991.5 / 1,979.0 at 2k and 29,671 / 29,842 at 30k, with identical pairs
  across targets. This is `wrk2`'s per-thread rate pacing quantisation (~0.5–1.1%),
  not request loss: 0 errors and no latency spike at those points. The gateway happened
  to land in the higher pacing bucket at 30k (29,840).
- **One outlier rep at 30k.** Rep 4 of `gateway @ 30000` reported p99 111.7 ms (max
  199.7 ms) while the other four were 16.6–17.5 ms. GC during that run shows no pause
  above 30 ms, and the host desktop was running on E-cores sharing the same L3 and
  memory controller; this is treated as host interference. The median is reported, and
  the full range is in the table.
- **`direct @ 2000` p99 spread** (1.76..2.49 ms) is client-side scheduling noise at very
  low load and is visible in the overhead column as a slightly negative p50/p99 at 2k.

## 7. Limitations

- Client and SUT share one physical host: they have disjoint cpusets and containers, but
  still share L3 cache, memory bandwidth and the NIC stack (virtual bridge). Absolute
  numbers on dedicated hardware would be higher and quieter.
- Single workload: 256 B body, 0 ms upstream delay, HTTP/1.1 keep-alive, no TLS. TLS and
  large/slow bodies are not covered.
- Warm-up is performed once before the campaign (90 s gateway + 20 s direct), not before
  each point; JIT is fully warm for the whole run, but there is no per-rep warm-up.
- Rates stop at 30k, which was not a saturation point; a follow-up sweep measured a
  ~41k RPS ceiling on the same 3 P-cores ([diagnosis](2026-12-22-diagnosis.md)).
- 5 repetitions per point with a 5 s pause; no confidence intervals are computed beyond
  the median and min..max spread.

## 8. Reproduction

```bash
# host tuning (needs root; the benchmark host was tuned once before the run)
sudo docker/prepare_host.sh

BENCH_BUILD=1 MEM_LIMIT=1g GB_PROFILE=BALANCED_1GB \
GATEWAY_JAVA_OPTS='-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-gateway.log:time,uptime' \
CPUSET_UP=0-1 CPUSET_GW=2-7 CPUSET_LG=8-11 \
scripts/bench_docker.sh
```

Defaults: `RATES="2000 5000 10000 20000 30000" REPS=5 DURATION=60 WARMUP=90 CONNS=256
THREADS=2 PAUSE=5`, about 56 minutes. Results are written to `results/<timestamp>/`.

## 9. Artifacts

Published in [`data/2026-12-22-1gb-balanced/`](data/2026-12-22-1gb-balanced/):

| File | Contents |
|---|---|
| `results.csv` | Per-rep rows: target, rate, rep, p50/p99/p99.9/max ms, rps, errors |
| `summary.txt` | Aggregated medians and gateway overhead |
| `container-stats.csv` | 5 s `docker stats` samples for all three containers |
| `env.txt` | Host, JVM, image digests, effective env, sysctls and compose config |
| `memory.txt` | `VmHWM`/`VmRSS`, cgroup `memory.peak`/`current`, thread counts |

Kept locally in `results/20261222-074526/` (gitignored): raw `wrk2` output per run,
`gc-gateway.log`, `gc-upstream.log`, `gateway.log`, `upstream.log`.
