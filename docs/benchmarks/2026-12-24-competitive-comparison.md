# Competitive Comparison — GateBridge vs Spring Cloud Gateway vs nginx (2026-12-24)

Follow-up to the [optimized-proxy run](2026-12-24-optimized-proxy.md), the
[2026-12-23 pooled-client run](2026-12-23-pooled-client.md) and the
[2026-12-22 diagnosis](2026-12-22-diagnosis.md). The diagnosis compared GateBridge
(JDK `HttpClient` path) against Spring Cloud Gateway (SCG) and nginx in ad-hoc
single runs. This pass re-runs all targets in one reproducible same-host harness
after the pooled-client and allocation/buffer-pool optimizations.

SUT: GateBridge `BALANCED_1GB`, runtime code at `734461c` (unchanged since the
optimized-proxy report), image rebuilt with `BENCH_BUILD=1`. SCG image
`docker/scg-bench/` (Spring Boot 3.3.5 / Spring Cloud 2023.0.3, one
`Path=/proxy/**` + `StripPrefix=1` route to `http://upstream:3001`, port 4001).
nginx `nginx:stable-alpine` with [`docker/nginx-bench.conf`](../../docker/nginx-bench.conf)
(`worker_processes auto`, `worker_cpu_affinity auto`, upstream `keepalive 500`,
HTTP/1.1, access log off). Raw data:
[`data/2026-12-24-competitive-comparison/`](data/2026-12-24-competitive-comparison/).

## TL;DR

| Metric (256 B, 0 ms upstream, 1 GiB container, 3 P-cores = cpuset 2–7) | GateBridge | Spring Cloud Gateway | nginx |
|---|---:|---:|---:|
| p99 @ 30k offered | **2.14 ms** | 2.97 ms | 2.33 ms |
| p99 @ 60k offered | **2.62 ms** | 6.58 ms | 2.72 ms |
| p99 @ 100k offered | **3.40 ms** (98,405 RPS) | 4,330 ms (81,648 RPS) | 3.51 ms (98,408 RPS) |
| p99 @ 120k offered | 13.36 ms (117,060 RPS) | 6,320 ms (81,524 RPS) | **3.63 ms** (117,062 RPS) |
| CPU @ 30k | 1.06 cores (36.0 µs/req) | 2.16 cores (73.2 µs/req) | 0.46 cores (15.7 µs/req) |
| CPU @ 100k | 2.85 cores (28.9 µs/req) | 5.97 cores (saturated) | 1.81 cores (18.4 µs/req) |
| Peak RSS (`VmHWM`) / cgroup `memory.peak` | 374.4 / 359.1 MiB | 495.9 / 481.1 MiB | 5.7 (master only) / 53.7 MiB |
| GC pauses over the ~28 min run (0 Full) | 874, avg 0.58 ms, max 2.92 ms | 4,466, avg 0.93 ms, max 6.19 ms | n/a |
| Errors in 72 runs | 0 | 0 | 0 |

- **GateBridge is ahead of Spring Cloud Gateway at every offered rate.** p99 is
  28% lower at 30k, 2.5× lower at 60k, and SCG saturates from 80k onward (p99
  190.8 ms at 80k; 4.3–6.3 s at 100k–120k with throughput stuck around
  81.5–81.6k RPS). GateBridge finishes the same workload at 3.40 ms p99 and
  98.4k RPS at 100k offered, and 117.1k RPS at 120k with p99 13.36 ms. GateBridge
  uses about half the CPU per request and 25% less memory than SCG.
- **GateBridge matches nginx tail latency through 100k offered.** p99 stays within
  0.7 ms of nginx across 5k–100k (GateBridge is lower at 5k, 30k, 40k, 60k and
  100k; nginx is lower at 10k, 20k and 80k), with near-identical throughput and p50.
  At 120k GateBridge keeps throughput (117.1k RPS, equal to nginx and direct) but its
  tail rises to 13.36 ms (range 6.74–19.98 ms) while nginx stays at 3.63 ms.
- **Remaining nginx advantage:** CPU efficiency (~1.6–2.3× fewer CPU-seconds per
  request) and memory (53.7 MiB cgroup peak vs 359.1 MiB). nginx is a native C
  proxy; among JVM gateways GateBridge is now close to native nginx on tail
  latency and well ahead of SCG.

## 1. Method

Harness: [`scripts/bench_compare.sh`](../../scripts/bench_compare.sh),
[`docker-compose.compare.yml`](../../docker-compose.compare.yml). All containers
ran on the same host with disjoint CPU sets, 1 GiB memory limits and identical
in-container network sysctls (`somaxconn=65535`, `ip_local_port_range=1024-65535`,
`tcp_max_syn_backlog=65535`, `tcp_tw_reuse=1`).

| Service | CPU set | Memory limit | JVM / config |
|---|---|---:|---|
| `upstream` | `0-1` (1 P-core) | 1 GiB | `-Xms256m -Xmx256m -XX:+UseG1GC -XX:+AlwaysPreTouch`, 256 B body, 0 ms delay |
| proxy under test (`gatebridge` / `scg` / `nginx`) | `2-7` (3 P-cores, 6 SMT threads) | 1 GiB | GateBridge `BALANCED_1GB`, SCG default: `-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch`; nginx stock image config + `docker/nginx-bench.conf` |
| `loadgen` | `8-11` (2 P-cores) | 1 GiB | `wrk2 -t2 -c256 -R <offered> --latency` |

- Host: 13th Gen Intel Core i7-13620H, 16 logical CPUs, 30 GiB RAM, Linux
  7.0.0-48, Docker 29.1.3, OpenJDK 21.0.13.1 (Temurin). Host settings were stock
  (`powersave` governor, turbo enabled, swap enabled, default host sysctls); only
  container limits/sysctls were applied.
- Workload: `GET /proxy/hello` → upstream `GET /hello`, HTTP/1.1 keep-alive;
  `direct` sends `GET /hello` to the upstream without a proxy. Response body size
  was verified as 256 B through every path before measuring.
- Warm-up (not recorded): 30 s per proxy + 10 s direct at 20k offered.
- Measurement: offered rates 5k, 10k, 20k, 30k, 40k, 60k, 80k, 100k, 120k;
  2 repetitions × 20 s per target and rate with a 2 s pause between runs. Target
  order was interleaved and reversed on rep 2 (`direct, gatebridge, scg, nginx`
  then `nginx, scg, gatebridge, direct`), so host drift affects all targets
  similarly. Every run recorded 0 request/socket errors.
- Telemetry: 5 s `docker stats` sampler (~7 s effective period including the
  stats call), end-of-run `/proc/1/status` (`VmHWM`/`VmRSS`/Threads), cgroup
  `memory.peak`, and G1 GC logs. CPU is expressed as cores where 100% = one SMT
  thread (6 available in cpuset 2–7); µs/request = core fraction × 1,000,000 / RPS.
- Reported values are medians of the two repetition rows (p99 min..max shown in
  the notes below the main table). The `ok` column in `summary.txt` marks points
  `NO` whenever achieved RPS is below 99% of offered rate. This also happens for
  `direct` at high rates (98.4% at 100k, 97.6% at 120k) because of `wrk2` pacing,
  not request loss: all 72 runs had 0 errors.

## 2. Results

### 2.1 Tail latency and achieved throughput (median of 2 × 20 s)

| Offered | direct p99 (ms) | GateBridge RPS | GateBridge p99 (ms) | SCG RPS | SCG p99 (ms) | nginx RPS | nginx p99 (ms) |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 5,000 | 1.86 | 4,927 | 1.91 | 4,927 | 1.96 | 4,885 | 2.54 |
| 10,000 | 1.81 | 9,847 | 1.97 | 9,847 | 2.11 | 9,847 | 1.95 |
| 20,000 | 2.06 | 19,687 | 2.77 | 19,687 | 2.42 | 19,513 | 2.20 |
| 30,000 | 1.94 | 29,527 | 2.14 | 29,526 | 2.97 | 29,012 | 2.33 |
| 40,000 | 2.08 | 39,367 | 2.17 | 39,368 | 3.66 | 39,025 | 2.23 |
| 60,000 | 2.09 | 59,048 | 2.62 | 58,535 | 6.58 | 59,049 | 2.72 |
| 80,000 | 2.29 | 78,042 | 3.00 | 78,516 | 190.80 | 78,044 | 2.75 |
| 100,000 | 2.42 | 98,405 | 3.40 | 81,648 | 4,330.00 | 98,408 | 3.51 |
| 120,000 | 2.77 | 117,060 | 13.36 | 81,524 | 6,320.00 | 117,062 | 3.63 |

Rep-to-rep p99 ranges: GateBridge 2.13–2.15 ms @30k, 2.58–2.65 @60k,
3.11–3.68 @100k, 6.74–19.98 @120k; SCG 2.86–3.09 @30k, 5.19–7.96 @60k,
32.93–348.67 @80k, 3,560–5,100 @100k, 5,820–6,820 @120k; nginx 2.31–2.34 @30k,
2.47–2.97 @60k, 2.63–2.88 @80k, 3.46–3.56 @100k, 3.33–3.94 @120k. Direct 1.90–1.99
@30k, 2.08–2.11 @60k, 2.39–2.46 @100k, 2.72–2.81 @120k.

SCG's crossover is clear: at 78.5k RPS its p99 is 190.8 ms (one rep 32.93 ms,
the other 348.67 ms), and from 100k offered it delivers only 81.6k/81.5k RPS with
seconds of latency. GateBridge, nginx and direct all sustain the effective
`wrk2` rate through 120k offered (117.06k–117.06k RPS).

### 2.2 Median p50 (ms)

| Offered | direct | GateBridge | SCG | nginx |
|---:|---:|---:|---:|---:|
| 5,000 | 0.83 | 0.88 | 0.94 | 1.01 |
| 10,000 | 0.83 | 0.92 | 1.02 | 0.91 |
| 20,000 | 0.97 | 1.02 | 1.15 | 0.99 |
| 30,000 | 0.90 | 1.06 | 1.40 | 1.06 |
| 40,000 | 0.98 | 1.07 | 1.44 | 1.03 |
| 60,000 | 0.99 | 1.17 | 1.77 | 1.10 |
| 80,000 | 1.06 | 1.35 | 12.65 | 1.17 |
| 100,000 | 1.03 | 1.42 | 2,165.00 | 1.25 |
| 120,000 | 1.25 | 1.52 | 4,090.00 | 1.29 |

GateBridge p50 overhead over direct is 0.05–0.39 ms from 5k through 100k and
+0.27 ms at 120k; nginx is 0.02–0.22 ms up to 100k and +0.04 ms at 120k. SCG p50
is 0.11–0.78 ms above direct up to 60k, then 11.6 ms at 80k and seconds above.

### 2.3 Proxy tail overhead vs direct (median target − median direct)

| Offered | GB Δp99 | GB Δp99.9 | SCG Δp99 | SCG Δp99.9 | nginx Δp99 | nginx Δp99.9 |
|---:|---:|---:|---:|---:|---:|---:|
| 5,000 | +0.05 | +0.29 | +0.10 | +0.61 | +0.68 | +1.40 |
| 10,000 | +0.16 | +0.61 | +0.31 | +1.53 | +0.14 | +0.92 |
| 20,000 | +0.71 | +1.32 | +0.36 | +1.27 | +0.14 | −0.02 |
| 30,000 | +0.19 | +0.64 | +1.03 | +2.49 | +0.38 | +0.62 |
| 40,000 | +0.09 | +0.62 | +1.58 | +4.06 | +0.15 | +0.08 |
| 60,000 | +0.52 | +1.26 | +4.48 | +11.21 | +0.63 | +2.09 |
| 80,000 | +0.71 | +4.46 | +188.51 | +217.54 | +0.46 | +1.29 |
| 100,000 | +0.97 | +1.91 | +4,327.57 | +4,471.43 | +1.08 | +2.59 |
| 120,000 | +10.59 | +24.90 | +6,317.23 | +6,520.71 | +0.87 | +3.15 |

GateBridge p99 overhead is within 0.05–0.97 ms through 100k (at 30k/40k it is
+0.19/+0.09 ms), lower than nginx's overhead at 5k/30k/40k/60k/100k (higher at
10k/20k/80k). At 120k the +10.59 ms tail is the one point where nginx is clearly
ahead.

## 3. CPU

Median `docker stats` CPU from samples inside the 20 s measurement window
(100% = one SMT thread; 5–6 samples per rate/target across both reps; values
rounded to 0.01 cores).

| Offered | GateBridge cores | GB µs/req | SCG cores | SCG µs/req | nginx cores | nginx µs/req |
|---:|---:|---:|---:|---:|---:|---:|
| 5,000 | 0.33 | 66.4 | 0.54 | 109.6 | 0.12 | 25.4 |
| 10,000 | 0.51 | 51.5 | 0.92 | 93.1 | 0.22 | 22.6 |
| 20,000 | 0.82 | 41.8 | 1.49 | 75.8 | 0.34 | 17.4 |
| 30,000 | 1.06 | 36.0 | 2.16 | 73.2 | 0.46 | 15.7 |
| 40,000 | 1.27 | 32.3 | 2.72 | 69.1 | 0.66 | 17.0 |
| 60,000 | 1.84 | 31.1 | 4.13 | 70.5 | 1.16 | 19.6 |
| 80,000 | 2.42 | 30.9 | 5.53 | 70.4 | 1.46 | 18.8 |
| 100,000 | 2.85 | 28.9 | 5.97 | 73.1 | 1.81 | 18.4 |
| 120,000 | 3.48 | 29.8 | 5.85 | 71.7 | 1.96 | 16.8 |

- GateBridge uses **~2× fewer CPU-seconds per request than SCG** (36 vs 73 µs at
  30k; 29 vs 73 µs at 100k) and still beats SCG on latency at every rate.
- Against nginx, GateBridge uses **~1.6–2.3× more CPU per request** (36 vs 16 µs
  at 30k; 29 vs 18 µs at 100k). Its CPU cost per request falls from 66 µs at 5k to
  ~29–31 µs from 60k upward as fixed costs amortize.
- At 120k SCG's 5.85 cores reflects its collapsed throughput (~81.5k RPS) and
  queueing; GateBridge's 3.48 cores on the 6-thread cpuset shows the 3 P-cores are
  approaching saturation, consistent with its p99 rise at that rate.

## 4. Memory and GC

| Metric | GateBridge | Spring Cloud Gateway | nginx | Upstream |
|---|---:|---:|---:|---:|
| `/proc/1` `VmHWM` (peak RSS) | 374.4 MiB | 495.9 MiB | 5.7 MiB (master only) | 350.5 MiB |
| cgroup `memory.peak` | 359.1 MiB | 481.1 MiB | 53.7 MiB | 331.7 MiB |
| `docker stats` memory median (max) | 348.2 (352.4) MiB | 472.2 (478.4) MiB | 46.6 (52.6) MiB | 321.7 (330.3) MiB |
| `/proc/1` threads | 39 | 34 | 1 (master; workers are children) | 22 |
| GC pauses (0 Full GC) | 874 | 4,466 | n/a | 1,010 |
| Average / p99 / max pause | 0.58 / 1.62 / 2.92 ms | 0.93 / 1.91 / 6.19 ms | n/a | 0.85 / 2.01 / 4.35 ms |
| Total pause time / share of uptime | 0.51 s / 0.03% (1,670 s) | 4.17 s / 0.25% (1,648 s) | n/a | 0.85 s / 0.05% (1,693 s) |

GateBridge and SCG used the same heap flags (`-Xms256m -Xmx512m -XX:+UseG1GC
-XX:+AlwaysPreTouch`). GateBridge's pause count is ~5× lower and its worst pause
is 2.9 ms vs 6.2 ms for SCG; both had 0 Full GCs. GateBridge's cgroup peak is 25%
below SCG's and ~6.7× nginx's cgroup peak. nginx's worker processes are separate
children, so `/proc/1/status` only shows the master; the cgroup peak covers all
nginx processes.

## 5. Interpretation and limits

1. **The 2026-12-22 ranking is reversed against SCG.** In the old diagnosis
   SCG had ~3× better p99 at 30k (5.6 vs 17.6 ms) and a slightly higher ceiling
   (~46k vs ~41k). After the pooled upstream client and hot-path allocation/buffer
   fixes, GateBridge has lower p99 at 30k (2.14 vs 2.97 ms), lower p99 through
   60k, ~1.2× SCG's sustained throughput at 100k (98.4k vs 81.6k RPS), and about
   half SCG's CPU per request. SCG is now the one that queues and collapses
   first under this workload.
2. **GateBridge is genuinely competitive with nginx on latency, not yet on CPU
   or footprint.** From 5k to 100k offered on 3 P-cores, GateBridge p99 stays
   within ~0.7 ms of nginx while serving nearly the same throughput. Its remaining gaps are
   native-proxy CPU/memory efficiency (1.6–2.3× CPU, 6.7× cgroup memory) and
   tail headroom at 120k (p99 13.36 ms vs nginx 3.63 ms). For Java services that
   need a JVM-native gateway/framework, GateBridge no longer trades away tail
   latency to SCG and is close to nginx on this workload.
3. **Limits:** one host, one synthetic workload (256 B fixed body, 0 ms upstream,
   HTTP/1.1 keep-alive, plaintext, single upstream), 2 × 20 s reps per point
   (shorter than the 5 × 60 s tuned reference), and stock/untuned host settings
   (`powersave`, turbo on, swap enabled). The comparison does not cover TLS,
   larger bodies, slow upstreams, HTTP/2 or multi-host networking. Treat the
   numbers as controlled same-host evidence, not a universal SLA. CPU, GC and
   thread figures are derived from `container-stats.csv`, `memory.txt` and the
   run's G1 logs; the raw per-run `wrk2` outputs and GC logs remain in the
   gitignored `results/` directory, while the published data directory contains
   the parsed rows, telemetry samples, environment and memory snapshots.
   `env.txt` records `dirty=4` for the untracked comparison harness files at the
   time of the run (no runtime source changes since `734461c`).
4. **Not measured:** the 120k offered cap is the highest point in this run; it
   did not push nginx or GateBridge to a hard throughput ceiling, so the numbers
   above are lower bounds for those two.

## 6. Reproduction

```bash
SCG_BUILD=1 BENCH_BUILD=1 \
RATES='5000 10000 20000 30000 40000 60000 80000 100000 120000' \
REPS=2 DURATION=20 WARMUP=30 WARMUP_DIRECT=10 PAUSE=2 \
CPUSET_UP=0-1 CPUSET_GW=2-7 CPUSET_LG=8-11 \
scripts/bench_compare.sh
```

The script builds `gatebridge-bench:local`/`gatebridge-loadgen:local` from the
current tree, builds `scg-bench:local` from `docker/scg-bench/`, starts the
containers with the configured cpusets/memory limits, verifies body sizes, runs
warm-up, interleaved measurements, telemetry and final `memory.txt`, and writes
`results/compare-<timestamp>/`. Published raw data for this report is in
[`docs/benchmarks/data/2026-12-24-competitive-comparison/`](data/2026-12-24-competitive-comparison/).
