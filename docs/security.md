# Security — GateBridge

Consolidated security guide for GateBridge. Describes access control, rate limiting, network restriction, CORS, TLS/SSL, secrets management, and attack surface, with references to relevant code paths.

This document is intended for developers and operators deploying the gateway in staging and production environments.

---

## Summary

1. [Filter chain overview](#1-filter-chain-overview)
2. [Authentication — `X-Cluster-Token` header](#2-authentication---x-cluster-token-header)
3. [Rate limiting](#3-rate-limiting)
4. [IP restriction (whitelist)](#4-ip-restriction-whitelist)
5. [CORS](#5-cors)
6. [Secrets management in production](#6-secrets-management-in-production)
7. [TLS/SSL](#7-tlsssl)
8. [Telnet — attack surface](#8-telnet---attack-surface)
9. [Public endpoints](#9-public-endpoints)
10. [Dependency security and vulnerability scanning](#10-dependency-security-and-vulnerability-scanning)
11. [Production checklist](#11-production-checklist)

---

## 1. Filter chain overview

HTTP requests pass through a filter chain (`HttpFilter`) mounted in
`UndertowHttpTransport.rebuildFilters()`:

- `java/src/hexacloud/infra/server/UndertowHttpTransport.java` (the only HTTP
  ingress engine; the former JDK `HttpTransport` was removed)

Built-in filter execution order:

| Position | Filter | Responsibility | Code |
|---|---|---|---|
| 1 (order 0) | `CorsFilter` | CORS headers and preflight OPTIONS | `.../core/server/filter/builtin/CorsFilter.java` |
| `@Order(10)` | `IpRestrictionFilter` | Whitelist of allowed IPs | `.../core/server/filter/builtin/IpRestrictionFilter.java` |
| `@Order(20)` | `RateLimitFilter` | Request limit per IP | `.../core/server/filter/builtin/RateLimitFilter.java` |
| `@Order(30)` | `TokenAuthFilter` | Token authentication via `X-Cluster-Token` | `.../core/server/filter/builtin/TokenAuthFilter.java` |

Custom filters registered via `.registerFilter()` are added after built-in filters and ordered by the `@Order` annotation. A filter that ends the chain (returns without calling `chain.doFilter()`) prevents subsequent filters from executing.

---

## 2. Authentication — `X-Cluster-Token` header

### Token flow

HTTP request authentication is performed by `TokenAuthFilter`:

- **Path:** `java/src/hexacloud/core/server/filter/builtin/TokenAuthFilter.java` (`@Order(30)`)
- **Header:** `X-Cluster-Token`
- **Validation:** header value is passed to `cluster.authenticate(token)`, which compares it against the `secret` configured in the cluster (`ClusterSecurityManager.authenticate()`).
- **Invalid/missing result:** `401 Unauthorized` response with body `"401 Unauthorized - Invalid or Missing API Token"` and header `Connection: close`.

Example configuration (fluent builder):

```java
GatewayFactory.createGateway("gateway-1")
    .createCluster("production")
    .requireToken(true, "STRONG_SECRET_HERE")
    .port(3000)
    .enableHttp(true);
```

The `secret` can also be provided via environment variable (see [section 6](#6-secrets-management-in-production)): `CLUSTER_PRODUCTION_SECRET`.

### Token via query param removed

Support for token via query string (e.g. `?token=...`) existed in previous versions and was **removed for security** (commit `e216908 fix(security): remove token via query param and simplify public route check`). Tokens in query strings are exposed in proxy logs, browsers, and access histories. From now on, the token is only accepted via header `X-Cluster-Token`.

### Public routes (authentication bypass)

Routes registered as public in `RouteRegistry` skip token verification (`RouteRegistry.isRoutePublic()`):

```java
@RouteMapping(value = "/status", isPublic = true)
public void status(String args, PrintWriter out) { out.println("ok"); }
```

The built-in `/health` and `/ready` endpoints on the HTTP data listener are served
before the filter chain and do not require a cluster token. Path:
`java/src/hexacloud/core/server/route/RouteRegistry.java` (method `isRoutePublic`, set
`publicRoutes`). See also [section 9](#9-public-endpoints).

### Telnet

The Telnet transport also requires authentication when `requireToken` is active: the token must be the first token on the command line (`<TOKEN> COMMAND args`). Path: `java/src/hexacloud/infra/server/TelnetTransport.java`.

---

## 3. Rate limiting

### Algorithm and scope

Rate limiting is performed by **client IP** (`request.getClientIp()`), scoped per cluster:

- **Filter:** `RateLimitFilter` (`@Order(20)`) — `java/src/hexacloud/core/server/filter/builtin/RateLimitFilter.java`
- **Engine:** `RateLimiter` — `java/src/hexacloud/core/utils/network/RateLimiter.java`

Implementation: **sliding time window per client** with bounded memory. Each client
uses a preallocated `long[]` ring buffer of timestamps (no boxing or queue allocation
per request). Idle windows are evicted after one window elapses, and the tracked map
is capped at `gatebridge.rate.limit.max.clients` entries (default `10,000`).

### Configuration

```java
builder.rateLimit(200, 60); // 200 requests per 60-second window per IP
```

Path: `java/src/hexacloud/core/ports/GatewayBuilderPort.java` (method `rateLimit`) and `java/src/hexacloud/core/cluster/ClusterSecurityManager.java`.

Defaults (when not configured): 100 requests / 60 seconds, read via `EnvLoader`:

- `CLUSTER_<NAME>_RATELIMITREQUESTS`
- `CLUSTER_<NAME>_RATELIMITDURATIONSECONDS`

Rate limiting is **disabled** when `requests <= 0` or `durationSeconds <= 0` (used, for example, in the benchmark client `BenchMain`).

### Response

When the limit is exceeded:

- HTTP status: **429 Too Many Requests**
- Headers: `Retry-After: 10`, `Connection: close`
- Body: `"429 Too Many Requests"`

Telnet also applies rate limiting per IP (response `"ERROR: Too many requests"`).

---

## 4. IP restriction (whitelist)

### Operation

`IpRestrictionFilter` (`@Order(10)`) rejects requests from IPs not on the cluster whitelist:

- **Path:** `java/src/hexacloud/core/server/filter/builtin/IpRestrictionFilter.java`
- **Rule implementation:** `Cluster.isIpAllowed()` / `ClusterSecurityManager.isIpAllowed()` — `java/src/hexacloud/core/cluster/ClusterSecurityManager.java`

Configuration:

```java
builder.allowedIps("127.0.0.1,10.0.0.0/8");
```

Environment variable: `CLUSTER_<NAME>_ALLOWEDIPS` (comma-separated list). When empty or not configured, **all IPs are allowed**.

### CIDR/range support

The current core implementation performs **exact string match** of IP against the whitelist. There is no native CIDR validation (e.g. `10.0.0.0/8`) in `IpRestrictionFilter`. For CIDR/range-based restrictions in production, it is recommended to:

1. Implement a custom `HttpFilter` that performs network matching (e.g. using `java.net.InetAddress` / `SubnetUtils`) and register it via `.registerFilter()`, or
2. Delegate IP restriction to a reverse proxy/WAF in front of GateBridge (nginx, AWS ALB, Cloudflare, etc.).

### Response

IP not allowed:

- HTTP status: **403 Forbidden**
- Body: `"403 Forbidden - IP Not Allowed"`

---

## 5. CORS

GateBridge includes `CorsFilter`, registered **always as the first filter in the chain** (order 0, without `@Order` annotation):

- **Path:** `java/src/hexacloud/core/server/filter/builtin/CorsFilter.java`
- Automatically registered first in `UndertowHttpTransport.rebuildFilters()`.

Headers defined on every response:

| Header | Value |
|---|---|
| `Access-Control-Allow-Origin` | `*` |
| `Access-Control-Allow-Methods` | `GET, POST, OPTIONS, PUT, DELETE` |
| `Access-Control-Allow-Headers` | `X-Cluster-Token, Content-Type, Authorization` |

`OPTIONS` requests (preflight) are interrupted in the filter itself with status **204 No Content**.

### Production consideration

The current policy allows any origin (`*`). For production, it is recommended to replace or wrap `CorsFilter` with a custom filter that validates the request origin (`Origin`) against a list of trusted origins, instead of allowing `*` unrestricted.

---

## 6. Secrets management in production

### Configuration sources (`EnvLoader`)

Secrets and cluster configurations are resolved by `EnvLoader`:

- **Path:** `java/src/hexacloud/core/config/EnvLoader.java`
- Resolution order: environment variable `CLUSTER_<NAME>_<PROPERTY>` → file `hexacloud.properties` → defaults.

Examples of environment variables:

```bash
CLUSTER_PRODUCTION_SECRET=STRONG_SECRET_HERE
CLUSTER_PRODUCTION_ALLOWEDIPS=10.0.0.5,10.0.0.6
CLUSTER_PRODUCTION_RATELIMITREQUESTS=200
CLUSTER_PRODUCTION_RATELIMITDURATIONSECONDS=60
```

The path to the properties file can be overridden via `HEXACLOUD_CONFIG_FILE` (env) or `hexacloud.config.file` (system property).

### Secrets rules

1. **Do not persist secrets in plain text.** State files in `.state/<cluster>-state.properties` intentionally exclude sensitive values (secrets and ping headers with tokens). Secrets are kept only in memory/runtime.
2. **Do not hardcode secrets.** The showcase `Main` reads its optional TUI token from
   `GATEBRIDGE_TUI_TOKEN`; `EdgeMain` reads the admin token from `GB_ADMIN_TOKEN`.
3. **Provide secrets via environment variables or a secret manager** (Vault, AWS Secrets Manager, etc.) at container/pod initialization time.
4. **Rotation:** change the environment variable and restart the process, or update at runtime with `cluster.setSecret(...)` (also available via administrative route `/v1/...`). For TLS certificates, use `SslContextPort.reload()` (see section 7).

Delegated authentication is also supported via `ExternalAuthFilter` (`auth_request` pattern):

```java
gateway.authService("http://auth-service:9000/verify")
```

Path: `java/src/hexacloud/core/server/filter/builtin/ExternalAuthFilter.java`.

---

## 7. TLS/SSL

### SSL context SPI

GateBridge abstracts TLS termination through interface `SslContextPort`:

- **Path:** `java/src/hexacloud/core/ports/SslContextPort.java`
- Methods: `getSslContext()`, `getSslPort()`, `isSslEnabled()`, `reload()` (reloads keystores/certificates in memory without dropping active connections).

### How to configure

1. Implement `SslContextPort`, building an `SSLContext` from a `KeyStore` (certificate + private key) and, optionally, a `TrustStore`:

```java
public class MySslContextPort implements SslContextPort {
    private final SSLContext context;
    public MySslContextPort(KeyStore keyStore, char[] keyPassword, int sslPort) {
        // initialize KeyManagerFactory + SSLContext
        this.context = SSLContext.getInstance("TLSv1.3");
        // ...
    }
    public SSLContext getSslContext() { return context; }
    public int getSslPort() { return 8443; }
    public boolean isSslEnabled() { return true; }
    public void reload() { /* reload keystores */ }
}
```

2. Register in the gateway builder:

```java
gateway.sslContext(new MySslContextPort(keyStore, keyPassword.toCharArray(), 8443));
```

3. Register the port via `builder.sslContext(new MySslContextPort(...))`. `UndertowHttpTransport` adds the
   HTTPS listener on `SslContextPort.getSslPort()` using the configured SSL context.

### Certificate rotation

`SslContextPort.reload()` allows reloading keystores/certificates at runtime without dropping active connections. Call it after rotating certificate files on disk.

---

## 8. Telnet — attack surface

Telnet transport exposes line-based command execution over raw sockets:

- **Unencrypted traffic:** Telnet sends everything in plain text, including tokens and command output.
- **No TLS:** There is no TLS wrapper for Telnet in the core.
- **Authentication:** when `requireToken` is active, Telnet requires the token as the first token on the command line (`<TOKEN> COMMAND args`).

**Production recommendation:** disable Telnet (`enableTelnet(false)`) when exposing the gateway on public networks. Use HTTP/WS transports with TLS instead.

Path: `java/src/hexacloud/infra/server/TelnetTransport.java`.

---

## 9. Public endpoints

Routes registered as public bypass authentication. This includes:

- Route root `/` when marked as public via `RouteRegistry.isRoutePublic("/")`.
- Any route registered with `isPublic = true` in `@RouteMapping`.
- Built-in data-listener probe endpoints `/health` and `/ready` (always public).
- The management listener is a separate HTTP server: `/v1/*` and `/metrics` are **not**
  public and always require the admin token (`Authorization: Bearer <token>` or
  `X-Admin-Token: <token>`). See `docs/deployment.md` for configuration.

**Risk:** if a sensitive route is accidentally marked public, it will be exposed without token validation. Audit the public route list before deploying to production.

Path: `java/src/hexacloud/core/server/route/RouteRegistry.java` (method `isRoutePublic`, set `publicRoutes`).

---

## 10. Dependency security and vulnerability scanning

Third-party dependencies (Undertow, gRPC, protobuf, slf4j, tui4j, JUnit and
friends) are scanned during `mvn verify` by OWASP dependency-check 12.2.2. The
gate is blocking (`failBuildOnCVSS=0`, `failOnError=true`): any reported
vulnerability fails the build, and an unreachable NVD feed fails it as well
rather than passing silently.

- **Feed and caching:** NVD 2.0 JSON datafeed, refreshed at most every 24 hours.
  Set `NVD_API_KEY` in CI/release environments to avoid rate limits. Test-scope
  dependencies are excluded from the report (`skipTestScope=true`) and the
  assembly/OSS Index analyzers are disabled (this project ships no native
  assembly and uses NVD as the single source of truth).
- **Suppressions:** `owasp-suppressions.xml` contains reviewed, documented
  suppressions only. Current entry: `CVE-2026-3260` (Undertow
  multipart/form-data parsing on HTTP GET). No fixed Undertow release exists in
  the 2.3.x/2.4.x lines yet; GateBridge only reads the request line, headers,
  query string and raw body and never calls Undertow's form/multipart parameter
  parser, so the vulnerable code path is unreachable. Re-evaluate and remove the
  suppression when Undertow ships a fix. The current scan reports 0 vulnerabilities
  (the suppression rule itself currently has zero matches in the NVD data and is kept
  as protection until a fixed release is adopted).
- **Release check:** run `mvn -B verify` (or
  `mvn -B org.owasp:dependency-check-maven:12.2.2:check`) with network access
  and a fresh NVD cache before tagging a release. Offline builds can use
  `-Ddependency-check.skip=true`, but must not be used to certify a release.
- **Dependency policy:** prefer the latest patched lines (currently Undertow
  2.3.27.Final, gRPC 1.86.0, protobuf 3.25.9, slf4j 2.0.17). Adding a dependency
  or changing a version requires a clean blocking scan.

---

## 11. Production checklist

- [ ] Remove `?token=` query param support (already removed in `e216908`)
- [ ] Set `requireToken(true, <secret>)` on production clusters
- [ ] Provide secrets via environment variables (`CLUSTER_<NAME>_SECRET`), not hardcoded
- [ ] Configure `allowedIps()` to restrict client IPs when possible
- [ ] Enable TLS/SSL via `SslContextPort` if exposing on public networks
- [ ] Disable Telnet (`enableTelnet(false)`) on public networks
- [ ] Review public routes (`isRoutePublic`) — no sensitive routes should be public
- [ ] Configure `rateLimit()` to prevent abuse (bounded client windows)
- [ ] Set `GB_ADMIN_TOKEN` when enabling the management listener; keep it bound to
      `127.0.0.1` unless remote access is required
- [ ] Restrict `CorsFilter` origins (`*`) to trusted origins in production
- [ ] Audit `ExternalAuthFilter` delegated authentication endpoints
- [ ] Run `mvn -B verify` with `NVD_API_KEY` and review `owasp-suppressions.xml`
      before each release; keep the CVE-2026-3260 suppression only until a fixed
      Undertow release is adopted

---

## References

- `java/src/hexacloud/core/server/filter/builtin/TokenAuthFilter.java`
- `java/src/hexacloud/core/server/filter/builtin/RateLimitFilter.java`
- `java/src/hexacloud/core/server/filter/builtin/IpRestrictionFilter.java`
- `java/src/hexacloud/core/server/filter/builtin/CorsFilter.java`
- `java/src/hexacloud/core/server/filter/builtin/ExternalAuthFilter.java`
- `java/src/hexacloud/core/server/route/RouteRegistry.java`
- `java/src/hexacloud/core/cluster/ClusterSecurityManager.java`
- `java/src/hexacloud/core/config/EnvLoader.java`
- `java/src/hexacloud/core/ports/SslContextPort.java`
- `java/src/hexacloud/infra/server/TelnetTransport.java`