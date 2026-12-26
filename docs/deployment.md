# Production Deployment Guide — GateBridge

This document consolidates the production deployment examples for GateBridge.
Every example runs the executable edge artifact:

```text
target/gatebridge-core-1.4.9-release-edge.jar
```

The plain `gatebridge-core-1.4.9-release.jar` is the embeddable library JAR
(`hexacloud.` classes without runtime dependencies). The `-edge.jar` is the shaded,
executable artifact built by the `maven-shade-plugin` with `Main-Class:
hexacloud.cli.EdgeMain`. It bundles the runtime dependencies and excludes the
benchmark-only and demo application classes.

The examples in this repository are starting points: replace the upstream image
(`nginx:stable-alpine` in the examples) and the published gateway image with your own
services.

## 1. Executable entrypoint (`EdgeMain`)

`EdgeMain` is configured exclusively through environment variables (or JVM system
properties for the admin token). No TUI, demo nodes or hardcoded secrets are started.

| Variable | Default | Description |
|---|---|---|
| `GB_BASE_PORT` | `4000` | Base port; the HTTP data listener binds `GB_BASE_PORT + 1` (`4001`) |
| `GB_UPSTREAMS` | — (required) | Comma-separated `host:port` or `http(s)://host:port` upstream list |
| `GB_ROUTE` | `/proxy/**` | Ingress route pattern forwarded to the upstream cluster |
| `GB_TARGET_PATH` | `/` | Path requested on the upstream |
| `GB_PROFILE` | `STANDARD` | `STANDARD`, `BALANCED_1GB`, `RESILIENT`, `MAX_PERFORMANCE` |
| `GB_TIMEOUT_MS` | `5000` | Upstream connect/read/request timeout in milliseconds |
| `GB_CLUSTER` | `gatebridge` | Cluster name used by the gateway |
| `GB_ADMIN_ENABLED` | `true` when `GB_ADMIN_TOKEN` is set | Enables the management listener |
| `GB_ADMIN_HOST` | `127.0.0.1` | Management listener bind host |
| `GB_ADMIN_PORT` | `9090` | Management listener port |
| `GB_ADMIN_TOKEN` | — (required if admin enabled) | Token for `/v1/*` and `/metrics` (`Authorization: Bearer <token>` or `X-Admin-Token: <token>`) |
| `GB_HEALTH_PORT` | `GB_BASE_PORT + 1` | Port probed by the built-in `--health` / `--ready` flags |
| `JAVA_OPTS` | — | JVM flags (for example `-Xms256m -Xmx512m ...`) |

The management listener is **disabled when no token is configured**. If it is enabled
without a token, the gateway refuses to start and logs the missing token. When a token
is configured, every `/v1/*` and `/metrics` request without a matching token returns
`401 Unauthorized`.

Endpoints on the HTTP data listener (`GB_BASE_PORT + 1`):

- `GET /health` — liveness (`200 {"status":"UP"}`)
- `GET /ready` — readiness (`200 {"status":"READY"}` or `503 {"status":"NOT_READY"}`)
- `GET /metrics` — Prometheus text format on the management listener (token required)
- routes matching `GB_ROUTE` — L7 reverse proxy

Probe helpers (no token needed; they call the HTTP data listener):

```bash
java -jar gatebridge-core-1.4.9-release-edge.jar --health
java -jar gatebridge-core-1.4.9-release-edge.jar --ready
```

`--help` prints the usage banner.

### Build the artifact

```bash
mvn -DskipTests package
# library JAR:  target/gatebridge-core-1.4.9-release.jar
# edge JAR:     target/gatebridge-core-1.4.9-release-edge.jar
```

### Run directly

```bash
GB_BASE_PORT=4000 \
GB_UPSTREAMS=127.0.0.1:3001 \
GB_PROFILE=BALANCED_1GB \
GB_ADMIN_TOKEN="$(cat /run/secrets/gatebridge-admin-token)" \
java -Xms256m -Xmx512m -jar target/gatebridge-core-1.4.9-release-edge.jar
```

---

## 2. systemd — Linux service

File: `systemd/gatebridge.service`

Runs the edge JAR as a non-root Linux service:

- `ExecStart`: `java $JAVA_OPTS -jar /opt/gatebridge/gatebridge-core-1.4.9-release-edge.jar`
- Environment: `GB_BASE_PORT=4000` (HTTP `4001`), `GB_UPSTREAMS`, `GB_ROUTE`,
  `GB_TARGET_PATH`, `GB_PROFILE`, `GB_ADMIN_TOKEN` (commented out by default)
- Resource limits: `CPUWeight`, `MemoryMax=1G`, `LimitNOFILE`, `LimitNPROC`
- Restart policy: `Restart=always` with `RestartSec=5`
- Non-root user/group: `gatebridge:gatebridge`
- Hardening: `NoNewPrivileges`, `ProtectSystem=full`, `ProtectHome`, `PrivateTmp`

### Installation

```bash
mvn -DskipTests package
sudo useradd -r -g gatebridge -s /sbin/nologin gatebridge
sudo mkdir -p /opt/gatebridge
sudo cp target/gatebridge-core-1.4.9-release-edge.jar /opt/gatebridge/
sudo chown -R gatebridge:gatebridge /opt/gatebridge
sudo cp systemd/gatebridge.service /etc/systemd/system/gatebridge.service
# Edit Environment=GB_UPSTREAMS for your upstream service(s).
sudo systemctl daemon-reload
sudo systemctl enable --now gatebridge
```

Check the service:

```bash
curl -fsS http://127.0.0.1:4001/health
curl -fsS http://127.0.0.1:4001/ready
journalctl -u gatebridge -f
```

---

## 3. Kubernetes — Deployment

File: `k8s/gatebridge-deployment.yaml`

Contains:

1. **ConfigMap** `gatebridge-config` — `GB_BASE_PORT`, `GB_PROFILE`, `GB_UPSTREAMS`,
   `GB_ROUTE`, `GB_TARGET_PATH` (real environment variables consumed by `EdgeMain`)
2. **Deployment** `gatebridge-upstream` — example upstream (`nginx:stable-alpine`,
   port `80`), referenced by `gatebridge-upstream:3001`
3. **Deployment** `gatebridge-gateway` — two replicas of the edge JAR, port `4001`
4. **HPA** `gatebridge-gateway-hpa` — CPU (70%) and memory (80%) autoscaling from 2 to
   10 replicas

The gateway image in the manifest is `gatebridge:1.4.9-release` with `imagePullPolicy:
IfNotPresent`. Build and push that image from `docker/Dockerfile` to your registry,
then replace the image reference in the manifest. No CI workflow publishes it for you.

The optional management listener is not exposed by the Service; to use it in-cluster,
add `GB_ADMIN_TOKEN` from a Secret and scrape `gateway-pod:9090/metrics` on the pod
network.

### Probes

- `livenessProbe`: HTTP GET `/health` on port `4001`
- `readinessProbe`: HTTP GET `/ready` on port `4001`
- `startupProbe`: HTTP GET `/ready` on port `4001`

### Resource limits

- requests: `500m` CPU, `512Mi` memory
- limits: `2` CPU, `1Gi` memory
- JVM: `-Xms256m -Xmx512m`

### Apply

```bash
kubectl apply -f k8s/gatebridge-deployment.yaml
kubectl apply -f k8s/gatebridge-service.yaml
kubectl -n default rollout status deployment/gatebridge-gateway
```

---

## 4. Kubernetes — Service

File: `k8s/gatebridge-service.yaml`

Two `ClusterIP` services:

- `gatebridge-gateway` — port `4001` (HTTP data listener)
- `gatebridge-upstream` — port `3001` → target port `80`

To expose the gateway externally, change `type: ClusterIP` to `type: LoadBalancer` or
add an Ingress.

---

## 5. Docker — production image

File: `docker/Dockerfile`

- Multi-stage build: `maven:3.9-eclipse-temurin-21` builds the `-edge.jar`;
  `eclipse-temurin:21-jre-noble` is the runtime
- Runs as non-root user `gatebridge`
- Exposes port `4001` (data listener; base port `4000`)
- Default env: `GB_BASE_PORT=4000`, `GB_PROFILE=BALANCED_1GB`; pass `GB_UPSTREAMS`
- JVM opts: `-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError`
- Entrypoint: `java $JAVA_OPTS -jar /app/gatebridge-core-1.4.9-release-edge.jar`

### Build

```bash
docker build -f docker/Dockerfile -t gatebridge:1.4.9-release .
```

### Run

```bash
docker run --rm -p 4001:4001 \
  -e GB_UPSTREAMS=upstream:80 \
  gatebridge:1.4.9-release
```

With the optional token-protected management listener:

```bash
docker run --rm -p 4001:4001 -p 127.0.0.1:9090:9090 \
  -e GB_UPSTREAMS=upstream:80 \
  -e GB_ADMIN_HOST=0.0.0.0 \
  -e GB_ADMIN_TOKEN=change-me \
  gatebridge:1.4.9-release
```

### Healthcheck

The Compose example runs the built-in probe inside the container:

```yaml
healthcheck:
  test: ["CMD", "java", "-jar", "/app/gatebridge-core-1.4.9-release-edge.jar", "--health"]
```

Because `GB_BASE_PORT=4000` is set in the container, `--health` probes
`http://127.0.0.1:4001/health`.

---

## 6. Docker Compose — production

File: `docker/docker-compose.yml`

Two services:

- `upstream` — `nginx:stable-alpine`, published on `3001:80` (replace with your app)
- `gateway` — built from `docker/Dockerfile`, published on `4001:4001`, forwarding
  `/proxy/**` to `upstream:80`

The management listener is off unless you add `GB_ADMIN_TOKEN` (and optionally publish
`127.0.0.1:9090:9090` and set `GB_ADMIN_HOST=0.0.0.0`).

### Bring up

```bash
docker compose -f docker/docker-compose.yml up -d --build
curl -fsS http://127.0.0.1:4001/health
curl -fsS http://127.0.0.1:4001/proxy/
```

### Tear down

```bash
docker compose -f docker/docker-compose.yml down
```

---

## 7. Benchmark artifacts

The benchmark harness is separate from production:

- `Dockerfile.bench`, `docker-compose.bench.yml`, `scripts/bench_docker.sh` — canonical
  container benchmark harness (`BenchMain`, excluded from the runtime JARs)
- `docker-compose.compare.yml`, `scripts/bench_compare.sh`, `docker/nginx-bench.conf`,
  `docker/scg-bench/` — same-host side-by-side comparison against Spring Cloud Gateway
  and nginx (isolated cpusets, interleaved runs, telemetry)
- `docker/docker-compose.sut.yml`, `docker/bench.sh`, `docker/prepare_host.sh` — SUT
  helpers for the comparison runs

See `docs/benchmarks/README.md` and the published reports. Do not use these images in
production.
