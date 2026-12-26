# Benchmarks

Performance evidence for GateBridge, with the methodology and raw data needed to reproduce it.

| Run | Date | Profile | Heap | Peak sustained | Report |
|---|---|---|---|---|---|
| Competitive comparison (GateBridge vs SCG vs nginx) | 2026-12-24 | `BALANCED_1GB` | `-Xms256m -Xmx512m` | **98,405 RPS** @100k offered, p99 **3.40 ms** (nginx 3.51 ms, SCG 4,330 ms @81.6k RPS); **117,060 RPS** @120k (p99 13.36 ms vs nginx 3.63 ms); 0 errors | [2026-12-24-competitive-comparison.md](2026-12-24-competitive-comparison.md) |
| Optimized proxy hot path | 2026-12-24 | `BALANCED_1GB` | `-Xms256m -Xmx512m` | **29,528 RPS** @ 30k offered, 0 errors, p99 **2.12 ms**, ~1.05 cores, 381 MiB RSS; 40k @ p99 2.12 ms | [2026-12-24-optimized-proxy.md](2026-12-24-optimized-proxy.md) |
| Pooled upstream client | 2026-12-23 | `BALANCED_1GB` | `-Xms256m -Xmx512m` | **29,527 RPS** @ 30k offered, 0 errors, p99 **10.5 ms**, 2.65 cores; 40k @ p99 13.9 ms | [2026-12-23-pooled-client.md](2026-12-23-pooled-client.md) |
| Reference — `BALANCED_1GB` (historical) | 2026-12-22 | `BALANCED_1GB` | `-Xms256m -Xmx512m` | 29,840 RPS @ 30k offered, 0 errors, p99 17.3 ms | [2026-12-22-1gb-balanced.md](2026-12-22-1gb-balanced.md) |
| Diagnosis & comparison (historical) | 2026-12-22 | `BALANCED_1GB` vs Spring Cloud Gateway vs nginx | `-Xms256m -Xmx512m` | ~41k RPS ceiling on 3 P-cores; mid-pack vs SCG, 3.6× below nginx | [2026-12-22-diagnosis.md](2026-12-22-diagnosis.md) |

## How a run is produced

The harness lives in [`scripts/bench_docker.sh`](../../scripts/bench_docker.sh) and
[`docker-compose.bench.yml`](../../docker-compose.bench.yml):

- **Open loop** — `wrk2 -R <rate>` issues requests at a fixed offered rate instead of
  closing the loop on responses, so latency is measured against the intended rate.
- **Isolated containers** — `upstream`, `gateway` and `loadgen` each get their own
  container, memory limit and CPU set. The load generator never shares a cgroup with
  the system under test, and CPU/RSS are reported per container.
- **Explicit profile** — `GB_PROFILE` selects the `PerformanceProfile`
  (`STANDARD`, `BALANCED_1GB`, `RESILIENT`, `MAX_PERFORMANCE`); `GB_CAP` overrides the
  active-request cap only when set.
- **Interleaved baseline** — every repetition runs `direct` (upstream only) and
  `gateway` back to back, alternating which goes first, so drift affects both equally.
- **Telemetry** — 5 s `docker stats` sampler, `VmHWM`/`VmRSS`, cgroup `memory.peak`,
  JVM GC logs and the effective host/container tuning are stored next to the results.

Results land in `results/<timestamp>/` (gitignored). Published runs are copied to
`docs/benchmarks/data/<run>/`.

## Side-by-side comparison harness

[`scripts/bench_compare.sh`](../../scripts/bench_compare.sh) measures `direct`,
`gatebridge`, Spring Cloud Gateway and nginx on the same host, workload
(`GET /proxy/hello` → upstream `GET /hello`, 256 B) and isolated cpusets/memory limits:

- `docker-compose.compare.yml` defines the four targets plus upstream/loadgen;
  `docker/scg-bench/` is the Spring Cloud Gateway image (Spring Boot 3.3.5, Spring
  Cloud 2023.0.3, single `StripPrefix=1` route); `docker/nginx-bench.conf` is the nginx
  upstream (`keepalive 500`, HTTP/1.1, access log off).
- Each target is warmed up separately, its response body size is verified against
  `direct`, and measurement repeats run interleaved across targets (order reversed on
  even repetitions) so host drift affects all proxies equally.
- The same 5 s `docker stats` sampler, `VmHWM`/`VmRSS`, cgroup `memory.peak` and G1 GC
  logs are captured. Results land in `results/compare-<timestamp>/` with `summary.txt`,
  `results.csv`, `container-stats.csv`, `memory.txt`, `env.txt` and raw `wrk2` output.

```bash
# defaults: 5k..120k offered, 2 reps × 20 s, 30 s warm-up per proxy
REPS=2 DURATION=20 BENCH_BUILD=1 scripts/bench_compare.sh
```
