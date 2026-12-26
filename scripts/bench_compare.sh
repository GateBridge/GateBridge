#!/usr/bin/env bash
# Side-by-side proxy comparison benchmark: GateBridge vs Spring Cloud Gateway vs nginx.
#
# Usage (from the repository root):
#   scripts/bench_compare.sh
#   RATES="30000 60000 120000" REPS=2 DURATION=20 scripts/bench_compare.sh
#   SCG_BUILD=1 scripts/bench_compare.sh          # build docker/scg-bench first
#   TARGETS="gatebridge nginx" scripts/bench_compare.sh
#
# Defaults: 3 P-cores (cpuset 2-7) for the proxy, 1 P-core (0-1) for upstream,
# 2 P-cores (8-11) for wrk2, 1 GiB container limit, 512 MiB heap, 0 errors,
# interleaved target order across repetitions, 5 s docker stats telemetry.
#
# Container names are project-scoped (`gatebridge-compare-*`) so this can run
# alongside a normal bench image build; do not run it in parallel with other
# benchmarks because all runs compete for the same pinned cores.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

export GIT_SHA="${GIT_SHA:-$(git rev-parse HEAD 2>/dev/null || echo unknown)}"
TARGETS="${TARGETS:-gatebridge scg nginx}"
INCLUDE_DIRECT="${INCLUDE_DIRECT:-1}"
RATES="${RATES:-5000 10000 20000 30000 40000 60000 80000 100000 120000}"
REPS="${REPS:-2}"
DURATION="${DURATION:-20}"
WARMUP="${WARMUP:-30}"
WARMUP_RATE="${WARMUP_RATE:-20000}"
WARMUP_DIRECT="${WARMUP_DIRECT:-10}"
CONNS="${CONNS:-256}"
THREADS="${THREADS:-2}"
PAUSE="${PAUSE:-2}"
MEM_LIMIT="${MEM_LIMIT:-1g}"
GB_PROFILE="${GB_PROFILE:-BALANCED_1GB}"

UPSTREAM_JAVA_OPTS="${UPSTREAM_JAVA_OPTS:--Xms256m -Xmx256m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-upstream.log:time,uptime}"
GATEWAY_JAVA_OPTS="${GATEWAY_JAVA_OPTS:--Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-gatebridge.log:time,uptime}"
SCG_JAVA_OPTS="${SCG_JAVA_OPTS:--Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError -Xlog:gc:file=/results/gc-scg.log:time,uptime}"
export UPSTREAM_JAVA_OPTS GATEWAY_JAVA_OPTS SCG_JAVA_OPTS GB_PROFILE MEM_LIMIT

if [ "${SCG_BUILD:-0}" = "1" ]; then
  docker build -f docker/scg-bench/Dockerfile -t "${SCG_IMAGE:-scg-bench:local}" docker/scg-bench
fi

OUT="results/compare-$(date +%Y%m%d-%H%M%S)"
export OUT_DIR="$(pwd)/$OUT"
RAW="$OUT/raw"
mkdir -p "$RAW"

COMPOSE=(docker compose -f docker-compose.compare.yml)
ALL_TARGETS=()
if [ "$INCLUDE_DIRECT" = "1" ]; then ALL_TARGETS+=(direct); fi
for t in $TARGETS; do ALL_TARGETS+=("$t"); done

url_for() {
  case "$1" in
    direct) echo "http://upstream:3001/hello" ;;
    *) echo "http://$1:4001/proxy/hello" ;;
  esac
}

STATS_PID=""
stop_sampler() {
  if [ -n "$STATS_PID" ]; then
    kill "$STATS_PID" 2>/dev/null || true
    wait "$STATS_PID" 2>/dev/null || true
    STATS_PID=""
  fi
}
cleanup() {
  stop_sampler
  if [ "${KEEP_RUNNING:-0}" != "1" ]; then
    "${COMPOSE[@]}" down -v >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

wrk() { "${COMPOSE[@]}" exec -T loadgen wrk "$@"; }
exec_loadgen() { "${COMPOSE[@]}" exec -T loadgen "$@"; }

echo "== Starting upstream and loadgen"
if [ "${BENCH_BUILD:-0}" = "1" ]; then
  "${COMPOSE[@]}" up -d --build upstream loadgen
else
  "${COMPOSE[@]}" up -d upstream loadgen
fi

wait_http() {
  local name="$1" url="$2" ok=0 code=""
  for _ in $(seq 1 90); do
    code=$(exec_loadgen curl -s -o /dev/null -w '%{http_code}' "$url" || true)
    if [ "$code" = "200" ]; then ok=1; break; fi
    sleep 1
  done
  if [ "$ok" != "1" ]; then
    echo "FAILED: $name at $url (last http=$code)"
    "${COMPOSE[@]}" logs "$name" 2>/dev/null | tail -40 || true
    exit 1
  fi
}

echo "== Starting proxy targets"
for target in $TARGETS; do
  echo "   starting $target"
  "${COMPOSE[@]}" up -d --no-deps "$target"
done

echo "== Waiting for readiness and checking response bodies"
direct_body=$(exec_loadgen curl -s -o /dev/null -w '%{size_download}' "$(url_for direct)")
echo "   direct body bytes=$direct_body"
for target in $TARGETS; do
  url=$(url_for "$target")
  wait_http "$target" "$url"
  size=$(exec_loadgen curl -s -o /dev/null -w '%{size_download}' "$url")
  echo "   $target body bytes=$size"
  if [ "$size" != "$direct_body" ]; then
    echo "FAILED: body size mismatch for $target ($size vs $direct_body)"
    exit 1
  fi
done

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
  echo "jvm: $("${COMPOSE[@]}" exec -T upstream java -version 2>&1 | head -1)"
  echo "targets: $TARGETS"
  echo "images: $(docker image inspect --format '{{.RepoTags}} {{index .RepoDigests 0}}' ${BENCH_IMAGE:-gatebridge-bench:local} ${LOADGEN_IMAGE:-gatebridge-loadgen:local} ${SCG_IMAGE:-scg-bench:local} ${NGINX_IMAGE:-nginx:stable-alpine} 2>/dev/null | tr '\n' ' ')"
  echo "params: RATES='$RATES' REPS=$REPS DURATION=$DURATION WARMUP=$WARMUP WARMUP_RATE=$WARMUP_RATE CONNS=$CONNS THREADS=$THREADS"
  echo "gatebridge env: $("${COMPOSE[@]}" exec -T gatebridge env 2>/dev/null | grep -E '^(GB_|JAVA_OPTS)' | sort | tr '\n' ' ' || true)"
  echo "scg env: $("${COMPOSE[@]}" exec -T scg env 2>/dev/null | grep -E '^(JAVA_TOOL_OPTIONS|BOOT_)' | sort | tr '\n' ' ' || true)"
  echo "nginx config sha256: $(sha256sum docker/nginx-bench.conf | awk '{print $1}')"
  echo "--- compose config"
  "${COMPOSE[@]}" config
} > "$OUT/env.txt"

echo "== Starting container telemetry sampler"
echo "timestamp,container,cpu_percent,mem_usage,mem_percent,net_io,block_io" > "$OUT/container-stats.csv"
(
  while true; do
    ts=$(date -Is)
    ids=$("${COMPOSE[@]}" ps -q 2>/dev/null | tr '\n' ' ' || true)
    if [ -n "$ids" ]; then
      docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}},{{.MemPerc}},{{.NetIO}},{{.BlockIO}}' $ids 2>/dev/null \
        | sed "s/^/$ts,/" >> "$OUT/container-stats.csv" || true
    fi
    sleep 5
  done
) &
STATS_PID=$!

echo "== Warm-up (not recorded): ${WARMUP}s per proxy at ${WARMUP_RATE} req/s, ${WARMUP_DIRECT}s direct"
for target in $TARGETS; do
  wrk -t"$THREADS" -c"$CONNS" -d"${WARMUP}s" -R"$WARMUP_RATE" "$(url_for "$target")" > /dev/null
done
if [ "$INCLUDE_DIRECT" = "1" ]; then
  wrk -t"$THREADS" -c"$CONNS" -d"${WARMUP_DIRECT}s" -R"$WARMUP_RATE" "$(url_for direct)" > /dev/null
fi
sleep "$PAUSE"

# Parse one wrk2 output into a CSV row: target,rate,rep,p50,p99,p999,max,rps,errors (ms)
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

echo "== Measuring (interleaved across target order)"
for rep in $(seq 1 "$REPS"); do
  order=("${ALL_TARGETS[@]}")
  if [ $((rep % 2)) -eq 0 ]; then
    rev=()
    for ((i=${#order[@]}-1; i>=0; i--)); do rev+=("${order[$i]}"); done
    order=("${rev[@]}")
  fi
  for rate in $RATES; do
    for target in "${order[@]}"; do
      url=$(url_for "$target")
      f="$RAW/${target}_r${rate}_rep${rep}.txt"
      echo "   rep=$rep target=$target rate=$rate"
      wrk -t"$THREADS" -c"$CONNS" -d"${DURATION}s" -R"$rate" --latency "$url" > "$f" || true
      parse "$f" "$target" "$rate" "$rep" >> "$OUT/results.csv"
      sleep "$PAUSE"
    done
  done
done

stop_sampler
"${COMPOSE[@]}" ps --no-trunc > "$OUT/container-stats.txt" 2>/dev/null || true
{
  for target in $TARGETS upstream; do
    echo "$target /proc/1/status:"
    "${COMPOSE[@]}" exec -T "$target" sh -c 'grep -E "^(VmHWM|VmRSS|VmSize|Threads):" /proc/1/status' 2>/dev/null || true
    echo "$target cgroup memory.peak / memory.current:"
    "${COMPOSE[@]}" exec -T "$target" sh -c 'cat /sys/fs/cgroup/memory.peak /sys/fs/cgroup/memory.current 2>/dev/null || true' 2>/dev/null || true
  done
} > "$OUT/memory.txt" || true

# Stop containers only after collecting /proc and cgroup memory.
"${COMPOSE[@]}" down -v >/dev/null 2>&1 || true
trap - EXIT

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

print(f"{'target':10} {'rate':>7} {'rps':>9} {'p50':>7} {'p99':>8} {'p99.9':>8} {'max':>8} {'p99 min..max':>16} {'err':>5} ok")
for (t, rate) in sorted(g, key=lambda k: (k[1], k[0])):
    rs = g[(t, rate)]
    errs = sum(int(x["errors"]) for x in rs)
    rps = med(rs, "rps")
    lo, hi = spread(rs, "p99_ms")
    ok = "yes" if errs == 0 and rps >= 0.99 * rate else "NO"
    print(f"{t:10} {rate:>7} {rps:>9.0f} {med(rs,'p50_ms'):>7.2f} {med(rs,'p99_ms'):>8.2f} "
          f"{med(rs,'p999_ms'):>8.2f} {med(rs,'max_ms'):>8.1f} {lo:>7.2f}..{hi:<7.2f} {errs:>5} {ok}")

print("\nProxy overhead vs direct (median target minus median direct, ms)")
targets = sorted({k[0] for k in g if k[0] != "direct"})
print(f"{'target':10} {'rate':>7} {'d p50':>8} {'d p99':>8} {'d p99.9':>8}")
for t in targets:
    for rate in sorted({k[1] for k in g}):
        if (t, rate) in g and ("direct", rate) in g:
            a, b = g[(t, rate)], g[("direct", rate)]
            print(f"{t:10} {rate:>7} {med(a,'p50_ms')-med(b,'p50_ms'):>8.2f} "
                  f"{med(a,'p99_ms')-med(b,'p99_ms'):>8.2f} {med(a,'p999_ms')-med(b,'p999_ms'):>8.2f}")
PY

echo "Results in $OUT"
