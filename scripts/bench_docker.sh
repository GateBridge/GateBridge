#!/usr/bin/env bash
# Reproducible GateBridge benchmark: open loop, constant rate, baseline vs gateway.
#
# Usage (from the repository root):
#   scripts/bench_docker.sh
#   RATES="5000 10000" REPS=3 DURATION=30 scripts/bench_docker.sh
#
# 1GB / BALANCED_1GB run (pinned cores, 512MB heap, 1GB container limit):
#   BENCH_BUILD=1 MEM_LIMIT=1g GB_PROFILE=BALANCED_1GB \
#   GATEWAY_JAVA_OPTS="-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-gateway.log:time,uptime" \
#   CPUSET_UP=0-1 CPUSET_GW=2-9 CPUSET_LG=10-13 scripts/bench_docker.sh
#
# Defaults take roughly 55 minutes (2 targets x 5 rates x 5 reps x ~65 s).
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

export GIT_SHA="${GIT_SHA:-$(git rev-parse HEAD 2>/dev/null || echo unknown)}"
RATES="${RATES:-2000 5000 10000 20000 30000}"   # requests per second, total across connections
REPS="${REPS:-5}"                               # independent repetitions per point
DURATION="${DURATION:-60}"                      # seconds measured per run
WARMUP="${WARMUP:-90}"                          # seconds of JIT warm-up through the gateway
CONNS="${CONNS:-256}"
THREADS="${THREADS:-2}"
PAUSE="${PAUSE:-5}"                             # seconds between runs

COMPOSE="docker compose -f docker-compose.bench.yml"
OUT="results/$(date +%Y%m%d-%H%M%S)"
RAW="$OUT/raw"
mkdir -p "$RAW"

STATS_PID=""
cleanup() {
  if [ -n "$STATS_PID" ]; then
    kill "$STATS_PID" 2>/dev/null || true
    wait "$STATS_PID" 2>/dev/null || true
    STATS_PID=""
  fi
}
trap cleanup EXIT

URL_DIRECT="http://upstream:3001/hello"
URL_GATEWAY="http://gateway:4001/proxy/hello"

wrk() { $COMPOSE exec -T loadgen wrk "$@"; }

echo "== Starting containers"
if [ "${BENCH_BUILD:-0}" = "1" ]; then
  $COMPOSE up -d --build            # build from the local checkout
else
  $COMPOSE pull                     # use BENCH_IMAGE / LOADGEN_IMAGE from the registry
  $COMPOSE up -d --no-build
fi

echo "== Waiting for readiness"
for url in "$URL_DIRECT" "$URL_GATEWAY"; do
  ok=0
  for _ in $(seq 1 60); do
    code=$($COMPOSE exec -T loadgen curl -s -o /dev/null -w '%{http_code}' "$url" || true)
    if [ "$code" = "200" ]; then ok=1; break; fi
    sleep 1
  done
  [ "$ok" = 1 ] || { echo "FAILED: $url did not return 200"; $COMPOSE logs gateway upstream | tail -40; exit 1; }
done

# Both paths must return the same body size, otherwise the comparison is unfair.
size_direct=$($COMPOSE exec -T loadgen curl -s "$URL_DIRECT" | wc -c)
size_gateway=$($COMPOSE exec -T loadgen curl -s "$URL_GATEWAY" | wc -c)
echo "   body bytes: direct=$size_direct gateway=$size_gateway"
[ "$size_direct" = "$size_gateway" ] || echo "   WARNING: body sizes differ"

echo "== Recording environment"
{
  echo "date: $(date -Is)"
  echo "kernel: $(uname -srvm)"
  echo "cpu: $(grep -m1 'model name' /proc/cpuinfo 2>/dev/null || true)"
  echo "cores: $(nproc)"
  echo "governor: $(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor 2>/dev/null || echo n/a)"
  echo "turbo_no_turbo: $(cat /sys/devices/system/cpu/intel_pstate/no_turbo 2>/dev/null || echo n/a)"
  echo "host sysctls: somaxconn=$(cat /proc/sys/net/core/somaxconn 2>/dev/null || echo n/a) tcp_max_syn_backlog=$(cat /proc/sys/net/ipv4/tcp_max_syn_backlog 2>/dev/null || echo n/a) netdev_max_backlog=$(cat /proc/sys/net/core/netdev_max_backlog 2>/dev/null || echo n/a) tcp_tw_reuse=$(cat /proc/sys/net/ipv4/tcp_tw_reuse 2>/dev/null || echo n/a) ip_local_port_range=$(cat /proc/sys/net/ipv4/ip_local_port_range 2>/dev/null || echo n/a)"
  echo "swap: $(swapon --show --noheadings 2>/dev/null | tr '\n' ' ' || true)"
  echo "docker: $(docker --version)"
  echo "git: $(git rev-parse HEAD 2>/dev/null || echo n/a) dirty=$(git status --porcelain 2>/dev/null | wc -l)"
  echo "jvm: $($COMPOSE exec -T gateway java -version 2>&1 | head -1)"
  echo "images: $(docker image inspect --format '{{.RepoTags}} {{index .RepoDigests 0}}' $($COMPOSE images -q 2>/dev/null | sort -u) 2>/dev/null | tr '\n' ' ')"
  echo "params: RATES='$RATES' REPS=$REPS DURATION=$DURATION WARMUP=$WARMUP CONNS=$CONNS THREADS=$THREADS"
  echo "gateway env: $($COMPOSE exec -T gateway env 2>/dev/null | grep -E '^(GB_|JAVA_OPTS)' | sort | tr '\n' ' ')"
  echo "gateway sysctls: $($COMPOSE exec -T gateway sh -c 'cat /proc/sys/net/core/somaxconn /proc/sys/net/ipv4/tcp_max_syn_backlog /proc/sys/net/ipv4/tcp_tw_reuse /proc/sys/net/ipv4/ip_local_port_range 2>/dev/null | tr "\n" " "')"
  echo "--- compose config"
  $COMPOSE config
} > "$OUT/env.txt"

echo "== Starting container telemetry sampler"
echo "timestamp,container,cpu_percent,mem_usage,mem_percent,net_io,block_io" > "$OUT/container-stats.csv"
(
  while true; do
    ts=$(date -Is)
    ids=$($COMPOSE ps -q 2>/dev/null | tr '\n' ' ' || true)
    if [ -n "$ids" ]; then
      docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}},{{.MemPerc}},{{.NetIO}},{{.BlockIO}}' $ids 2>/dev/null \
        | sed "s/^/$ts,/" >> "$OUT/container-stats.csv" || true
    fi
    sleep 5
  done
) &
STATS_PID=$!

echo "== Warm-up (not recorded): ${WARMUP}s through the gateway, 20s direct"
mid_rate=$(echo "$RATES" | awk '{print $(int((NF+1)/2))}')
wrk -t"$THREADS" -c"$CONNS" -d"${WARMUP}s" -R"$mid_rate" "$URL_GATEWAY" > /dev/null
wrk -t"$THREADS" -c"$CONNS" -d20s -R"$mid_rate" "$URL_DIRECT" > /dev/null
sleep "$PAUSE"

# Parse one wrk2 output into a CSV row: target,rate,rep,p50,p99,p999,max,rps,errors   (latencies in ms)
parse() {
  awk -v t="$2" -v r="$3" -v rep="$4" '
    function ms(s,  v, u) {
      v = s; sub(/[a-z]+$/, "", v)
      u = s; sub(/^[0-9.]+/, "", u)
      if (u == "us") return v / 1000
      if (u == "ms") return v + 0
      if (u == "s")  return v * 1000
      if (u == "m")  return v * 60000
      return v + 0
    }
    /^ *[0-9.]+%/ { p = $1; sub(/%/, "", p); L[p + 0] = ms($2) }
    /Requests\/sec:/ { rps = $2 }
    /Non-2xx or 3xx responses:/ { bad += $NF }
    /Socket errors:/ { line = $0; gsub(/[^0-9 ]/, " ", line); n = split(line, a, " "); for (i = 1; i <= n; i++) bad += a[i] }
    END { printf "%s,%s,%s,%.3f,%.3f,%.3f,%.3f,%.2f,%d\n", t, r, rep, L[50], L[99], L[99.9], L[100], rps, bad }
  ' "$1"
}

echo "target,rate,rep,p50_ms,p99_ms,p999_ms,max_ms,rps,errors" > "$OUT/results.csv"

echo "== Measuring (interleaved: target order alternates every repetition)"
for rep in $(seq 1 "$REPS"); do
  if [ $((rep % 2)) -eq 1 ]; then order="direct gateway"; else order="gateway direct"; fi
  for rate in $RATES; do
    for target in $order; do
      url="$URL_DIRECT"; [ "$target" = gateway ] && url="$URL_GATEWAY"
      f="$RAW/${target}_r${rate}_rep${rep}.txt"
      echo "   rep=$rep target=$target rate=$rate"
      wrk -t"$THREADS" -c"$CONNS" -d"${DURATION}s" -R"$rate" --latency "$url" > "$f" || true
      parse "$f" "$target" "$rate" "$rep" >> "$OUT/results.csv"
      sleep "$PAUSE"
    done
  done
done

cp results/gc-*.log "$OUT/" 2>/dev/null || true
cleanup
$COMPOSE stats --no-stream > "$OUT/container-stats.txt" 2>/dev/null || true
$COMPOSE logs gateway > "$OUT/gateway.log" 2>&1 || true
$COMPOSE logs upstream > "$OUT/upstream.log" 2>&1 || true
{
  echo "gateway /proc/1/status:"
  $COMPOSE exec -T gateway sh -c 'grep -E "^(VmHWM|VmRSS|VmSize|Threads):" /proc/1/status' || true
  echo "gateway cgroup memory.peak / memory.current:"
  $COMPOSE exec -T gateway sh -c 'cat /sys/fs/cgroup/memory.peak /sys/fs/cgroup/memory.current 2>/dev/null || true' || true
  echo "upstream /proc/1/status:"
  $COMPOSE exec -T upstream sh -c 'grep -E "^(VmHWM|VmRSS|VmSize|Threads):" /proc/1/status' || true
} > "$OUT/memory.txt"

echo "== Summary"
python3 - "$OUT/results.csv" <<'PY' | tee "$OUT/summary.txt"
import csv, statistics as st, sys
from collections import defaultdict

rows = list(csv.DictReader(open(sys.argv[1])))
g = defaultdict(list)
for r in rows:
    g[(r["target"], int(r["rate"]))].append(r)

def med(rs, k): return st.median(float(x[k]) for x in rs)
def spread(rs, k):
    v = [float(x[k]) for x in rs]
    return min(v), max(v)

print(f"{'target':8} {'rate':>6} {'rps':>8} {'p50':>7} {'p99':>8} {'p99.9':>8} {'max':>8} {'p99 min..max':>16} {'err':>5} ok")
for (t, rate) in sorted(g, key=lambda k: (k[1], k[0])):
    rs = g[(t, rate)]
    errs = sum(int(x["errors"]) for x in rs)
    rps = med(rs, "rps")
    lo, hi = spread(rs, "p99_ms")
    ok = "yes" if errs == 0 and rps >= 0.99 * rate else "NO"
    print(f"{t:8} {rate:>6} {rps:>8.0f} {med(rs,'p50_ms'):>7.2f} {med(rs,'p99_ms'):>8.2f} "
          f"{med(rs,'p999_ms'):>8.2f} {med(rs,'max_ms'):>8.1f} {lo:>7.2f}..{hi:<7.2f} {errs:>5} {ok}")

print("\nGateway overhead (median gateway minus median direct, ms)")
print(f"{'rate':>6} {'d p50':>8} {'d p99':>8} {'d p99.9':>8}")
for rate in sorted({k[1] for k in g}):
    if ("gateway", rate) in g and ("direct", rate) in g:
        a, b = g[("gateway", rate)], g[("direct", rate)]
        print(f"{rate:>6} {med(a,'p50_ms')-med(b,'p50_ms'):>8.2f} "
              f"{med(a,'p99_ms')-med(b,'p99_ms'):>8.2f} {med(a,'p999_ms')-med(b,'p999_ms'):>8.2f}")
PY

echo "Results in $OUT"
