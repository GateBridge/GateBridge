# Guia de Deploy em Produção — GateBridge

Este documento consolida os exemplos de deploy em produção do GateBridge.
Cada seção refere-se a um arquivo de exemplo real neste repositório.

## Visão geral

| Meio | Arquivo | Descrição |
|------|---------|-----------|
| systemd (Linux) | `systemd/gatebridge.service` | Unit file para rodar o GatewayBridge como serviço Linux |
| Kubernetes | `k8s/gatebridge-deployment.yaml` | Deployment, ConfigMap, probes, resource limits e HPA |
| Kubernetes | `k8s/gatebridge-service.yaml` | Services ClusterIP (gateway e upstream) |
| Docker | `docker/Dockerfile` | Imagem de produção baseada em `eclipse-temurin:21-jre-noble` |
| Docker Compose | `docker/docker-compose.yml` | Gateway + upstream em produção |

A artefatato implantado é o JAR `gatebridge-core-1.4.9-release.jar` (conforme `pom.xml`, artifactId `gatebridge-core`, versão `1.4.9-release`).

---

## 1. systemd — serviço Linux

Arquivo: `systemd/gatebridge.service`

Executa o GatewayBridge como serviço Linux não-root:

- `ExecStart`: `java -jar gatebridge-core-1.4.9-release.jar`
- Variáveis de ambiente: `GB_BASE_PORT`, `GB_ROLE`, `GB_UPSTREAMS`, `GB_ROUTE`, `GB_TARGET_PATH`, `JAVA_OPTS`
- Limites de recursos: `CPUWeight`, `MemoryMax`, `LimitNOFILE`, `LimitNPROC`
- Restart policy: `Restart=always` com `RestartSec=5`
- Usuário/Grupo não-root: `gatebridge:gatebridge`
- Hardening: `NoNewPrivileges`, `ProtectSystem=full`, `PrivateTmp`

### Instalação

```bash
sudo cp systemd/gatebridge.service /etc/systemd/system/gatebridge.service
sudo useradd -r -s /sbin/nologin gatebridge
sudo mkdir -p /opt/gatebridge
sudo cp target/gatebridge-core-1.4.9-release.jar /opt/gatebridge/
sudo chown -R gatebridge:gatebridge /opt/gatebridge
sudo systemctl daemon-reload
sudo systemctl enable --now gatebridge
```

### Portas

- `4001` — gateway
- `3001` — upstream

---

## 2. Kubernetes — Deployment

Arquivo: `k8s/gatebridge-deployment.yaml`

Contém três objetos:

1. **ConfigMap** `gatebridge-config` — configuração externa (`GB_BASE_PORT`, `GB_ROLE`, etc.)
2. **Deployment** `gatebridge-gateway` — 2 réplicas, container porta `4001` (gateway) e `3001` (upstream)
3. **HPA** `gatebridge-gateway-hpa` — autoscaling baseado em CPU (70%) e memória (80%), de 2 a 10 réplicas

### Probes

- `livenessProbe`: HTTP GET `/health` na porta `4001`
- `readinessProbe`: HTTP GET `/ready` na porta `4001`
- `startupProbe`: HTTP GET `/ready` na porta `4001`

### Resource limits

- requests: `500m` CPU, `512Mi` memory
- limits: `2` CPU, `2Gi` memory

### Aplicar

```bash
kubectl apply -f k8s/gatebridge-deployment.yaml
```

---

## 3. Kubernetes — Service

Arquivo: `k8s/gatebridge-service.yaml`

Dois serviços `ClusterIP`:

- `gatebridge-gateway` — porta `4001` (gateway) e `3001` (upstream)
- `gatebridge-upstream` — porta `3001` (upstream)

Para expor externamente, altere `type: ClusterIP` para `type: LoadBalancer` ou adicione um Ingress.

### Aplicar

```bash
kubectl apply -f k8s/gatebridge-service.yaml
```

---

## 4. Docker — imagem de produção

Arquivo: `docker/Dockerfile`

- Base: `eclipse-temurin:21-jre-noble`
- Copia `gatebridge-core-1.4.9-release.jar` construído pelo Maven
- Usuário não-root `gatebridge`
- Expõe portas `4001` e `3001`
- Entrypoint executa `java -jar /app/gatebridge-core-1.4.9-release.jar`

### Build

```bash
docker build -f docker/Dockerfile -t gatebridge:1.4.9-release .
```

### Run

```bash
docker run --rm -p 4001:4001 -p 3001:3001 \
  -e GB_ROLE=gateway -e GB_UPSTREAMS=upstream:3001 \
  gatebridge:1.4.9-release
```

---

## 5. Docker Compose — produção

Arquivo: `docker/docker-compose.yml`

Dois serviços (`upstream` e `gateway`) com healthcheck, `restart: unless-stopped`, limits de `nofile` e portas mapeadas:

- `upstream:3001`
- `gateway:4001`

### Subir

```bash
docker compose -f docker/docker-compose.yml up -d
```

### Derribar

```bash
docker compose -f docker/docker-compose.yml down
```

---

## Variáveis de ambiente principais

| Variável | Exemplo | Descrição |
|----------|---------|-----------|
| `GB_BASE_PORT` | `4001` | Porta base do gateway |
| `GB_ROLE` | `gateway` / `upstream` | Papel da instância |
| `GB_UPSTREAMS` | `upstream:3001` | Endereços das upstreams |
| `GB_ROUTE` | `/proxy/**` | Rota de proxy |
| `GB_TARGET_PATH` | `/hello` | Caminho alvo |
| `JAVA_OPTS` | `-Xms512m -Xmx1g ...` | Opções da JVM |

---

## Notas

- Os exemplos de **bench** (`docker/Dockerfile.bench`, `docker-compose.bench.yml`, `docker/docker-compose.sut.yml`) são destinados a testes de carga e **não** devem ser usados em produção.
- O JAR de release é gerado pelo Maven: `target/gatebridge-core-1.4.9-release.jar`.
