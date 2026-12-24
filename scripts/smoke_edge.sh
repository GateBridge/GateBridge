#!/usr/bin/env bash
# Smoke test for the executable edge artifact: starts a local upstream, runs
# target/gatebridge-core-<version>-edge.jar, and verifies health/readiness,
# proxying, admin token enforcement, /metrics and the --health/--ready probes.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

JAR="${EDGE_JAR:-target/gatebridge-core-1.4.9-release-edge.jar}"
if [ ! -f "$JAR" ]; then
  echo "Missing $JAR; building..."
  mvn -q -DskipTests package
fi

free_port() {
  python3 - "$1" <<'PY'
import socket, sys
kind = sys.argv[1]
if kind == "udp":
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("127.0.0.1", 0))
    print(s.getsockname()[1])
    s.close()
else:
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.bind(("127.0.0.1", 0))
    print(s.getsockname()[1])
    s.close()
PY
}

UP_PORT="$(free_port tcp)"
BASE_PORT="$(free_port tcp)"
ADMIN_PORT="$(free_port tcp)"
TOKEN="smoke-token-$$"
WORK="$(mktemp -d)"
printf 'upstream-hello' > "$WORK/hello"

UP_PID=""
EDGE_PID=""
cleanup() {
  [ -n "$EDGE_PID" ] && kill "$EDGE_PID" 2>/dev/null || true
  [ -n "$UP_PID" ] && kill "$UP_PID" 2>/dev/null || true
  rm -rf "$WORK"
}
trap cleanup EXIT

python3 -m http.server "$UP_PORT" --bind 127.0.0.1 --directory "$WORK" >/dev/null 2>&1 &
UP_PID=$!

GB_BASE_PORT="$BASE_PORT" \
GB_UPSTREAMS="127.0.0.1:$UP_PORT" \
GB_ADMIN_ENABLED=true \
GB_ADMIN_TOKEN="$TOKEN" \
GB_ADMIN_HOST=127.0.0.1 \
GB_ADMIN_PORT="$ADMIN_PORT" \
GB_PROFILE=BALANCED_1GB \
GB_TIMEOUT_MS=2000 \
java -jar "$JAR" >"$WORK/edge.log" 2>&1 &
EDGE_PID=$!

HTTP_PORT=$((BASE_PORT + 1))
HEALTH_URL="http://127.0.0.1:${HTTP_PORT}/health"
READY_URL="http://127.0.0.1:${HTTP_PORT}/ready"
PROXY_URL="http://127.0.0.1:${HTTP_PORT}/proxy/hello"
ADMIN_URL="http://127.0.0.1:${ADMIN_PORT}"

ready=0
for _ in $(seq 1 60); do
  if curl -fsS "$HEALTH_URL" >/dev/null 2>&1; then ready=1; break; fi
  if ! kill -0 "$EDGE_PID" 2>/dev/null; then
    echo "FAIL: edge jar exited during startup"; cat "$WORK/edge.log"; exit 1
  fi
  sleep 0.5
done
[ "$ready" = 1 ] || { echo "FAIL: /health never became ready"; cat "$WORK/edge.log"; exit 1; }

[ "$(curl -s -o /dev/null -w '%{http_code}' "$READY_URL")" = "200" ] || { echo "FAIL: /ready"; exit 1; }
body="$(curl -fsS "$PROXY_URL")"
[ "$body" = "upstream-hello" ] || { echo "FAIL: proxy body '$body'"; exit 1; }

[ "$(curl -s -o /dev/null -w '%{http_code}' "$ADMIN_URL/v1/get_nodes_json")" = "401" ] || { echo "FAIL: admin without token"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer wrong" "$ADMIN_URL/v1/get_nodes_json")" = "401" ] || { echo "FAIL: admin wrong token"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "$ADMIN_URL/v1/get_nodes_json")" = "200" ] || { echo "FAIL: admin bearer token"; exit 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -H "X-Admin-Token: $TOKEN" "$ADMIN_URL/metrics")" = "200" ] || { echo "FAIL: /metrics"; exit 1; }
curl -fsS -H "Authorization: Bearer $TOKEN" "$ADMIN_URL/metrics" | grep -q "gatebridge_ready 1" || { echo "FAIL: metrics ready gauge"; exit 1; }

GB_BASE_PORT="$BASE_PORT" java -jar "$JAR" --health
GB_BASE_PORT="$BASE_PORT" java -jar "$JAR" --ready

echo "Edge JAR smoke test passed (http=$HTTP_PORT admin=$ADMIN_PORT)"
