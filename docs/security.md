# Segurança — GateBridge

Guia consolidado de segurança do GateBridge. Descreve os mecanismos de controle de acesso, limitação de taxa, restrição de rede, CORS, TLS/SSL, gestão de segredos e superfície de ataque, com referências aos caminhos de código relevantes.

Este documento é destinado a desenvolvedores e operadores que implantam o gateway em ambientes de homologação e produção.

---

## Sumário

1. [Visão geral da cadeia de filtros](#1-visão-geral-da-cadeia-de-filtros)
2. [Autenticação — header `X-Cluster-Token`](#2-autenticação---header-x-cluster-token)
3. [Rate limiting](#3-rate-limiting)
4. [Restrição de IP (whitelist)](#4-restrição-de-ip-whitelist)
5. [CORS](#5-cors)
6. [Gestão de segredos em produção](#6-gestão-de-segredos-em-produção)
7. [TLS/SSL](#7-tlsssl)
8. [Telnet — superfície de ataque](#8-telnet---superfície-de-ataque)
9. [Endpoints públicos](#9-endpoints-públicos)
10. [Checklist de produção](#10-checklist-de-produção)

---

## 1. Visão geral da cadeia de filtros

As requisições HTTP passam por uma cadeia de filtros (`HttpFilter`) montada em `rebuildFilters()`:

- `java/src/hexacloud/infra/server/HttpTransport.java` (JDK HttpServer)
- `java/src/hexacloud/infra/server/UndertowHttpTransport.java` (Undertow)

A ordem de execução dos filtros built-in é:

| Posição | Filtro | Responsabilidade | Código |
|---|---|---|---|
| 1 (ordem 0) | `CorsFilter` | Cabeçalhos CORS e preflight OPTIONS | `.../core/server/filter/builtin/CorsFilter.java` |
| `@Order(10)` | `IpRestrictionFilter` | Whitelist de IPs permitidos | `.../core/server/filter/builtin/IpRestrictionFilter.java` |
| `@Order(20)` | `RateLimitFilter` | Limite de requisições por IP | `.../core/server/filter/builtin/RateLimitFilter.java` |
| `@Order(30)` | `TokenAuthFilter` | Autenticação por token `X-Cluster-Token` | `.../core/server/filter/builtin/TokenAuthFilter.java` |

Filtros custom registrados via `.registerFilter()` são adicionados após os built-in e ordenados pela anotação `@Order`. Um filtro que encerra a cadeia (retorna sem chamar `chain.doFilter()`) impede que os filtros subsequentes sejam executados.

---

## 2. Autenticação — header `X-Cluster-Token`

### Fluxo do token

A autenticação de requisições HTTP é feita pelo `TokenAuthFilter`:

- **Caminho:** `java/src/hexacloud/core/server/filter/builtin/TokenAuthFilter.java` (`@Order(30)`)
- **Header:** `X-Cluster-Token` (constante `HttpHeader.X_CLUSTER_TOKEN` em `java/src/hexacloud/core/utils/network/HttpHeader.java`)
- **Validação:** o valor do header é passado para `cluster.authenticate(token)`, que compara com a `secret` configurada no cluster (`ClusterSecurityManager.authenticate()`).
- **Resultado inválido/ausente:** resposta `401 Unauthorized` com corpo `"401 Unauthorized - Invalid or Missing API Token"` e header `Connection: close`.

Exemplo de configuração (fluent builder):

```java
GatewayFactory.createGateway("gateway-1")
    .createCluster("producao")
    .requireToken(true, "SECRETO_FORTE_AQUI")
    .port(3000)
    .enableHttp(true);
```

A `secret` também pode ser fornecida por variável de ambiente (ver [seção 6](#6-gestão-de-segredos-em-produção)): `CLUSTER_PRODUCAO_SECRET`.

### Token via query param foi removido

Suporte a token por parâmetro de query string (ex: `?token=...`) existia em versões anteriores e foi **removido por segurança** (commit `e216908 fix(security): remove token via query param and simplify public route check`). Tokens em query strings ficam expostos em logs de proxy, navegadores e históricos de acesso. A partir de agora o token só é aceito no header `X-Cluster-Token`.

### Rotas públicas (bypass de autenticação)

Rotas registradas como públicas no `RouteRegistry` pulam a verificação de token (`RouteRegistry.isRoutePublic()`):

```java
@RouteMapping(value = "/health", isPublic = true)
public void health(String args, PrintWriter out) { out.println("ok"); }
```

Caminho: `java/src/hexacloud/core/server/route/RouteRegistry.java` (método `isRoutePublic`, conjunto `publicRoutes`). Ver também [seção 9](#9-endpoints-públicos).

### Telnet

O transporte Telnet também exige autenticação quando `requireToken` está ativo: o token deve ser o primeiro token da linha de comando (`<TOKEN> COMANDO args`). Caminho: `java/src/hexacloud/infra/server/TelnetTransport.java`.

---

## 3. Rate limiting

### Algoritmo e escopo

O rate limiting é feito por **IP do cliente** (`request.getClientIp()`), com escopo por cluster:

- **Filtro:** `RateLimitFilter` (`@Order(20)`) — `java/src/hexacloud/core/server/filter/builtin/RateLimitFilter.java`
- **Motor:** `RateLimiter` — `java/src/hexacloud/core/utils/network/RateLimiter.java`

Implementação: contador baseado em **janela de tempo deslizante por cliente** (semântica próxima a token bucket). Cada IP mantém uma fila de timestamps de requisições; timestamps fora da janela são removidos e a requisição é liberada enquanto o contador estiver abaixo do limite configurado.

### Configuração

```java
builder.rateLimit(200, 60); // 200 requisições por janela de 60 segundos por IP
```

Caminho: `java/src/hexacloud/core/ports/GatewayBuilderPort.java` (método `rateLimit`) e `java/src/hexacloud/core/cluster/ClusterSecurityManager.java`.

Defaults (quando não configurado): 100 requisições / 60 segundos, lidas via `EnvLoader`:

- `CLUSTER_<NOME>_RATELIMITREQUESTS`
- `CLUSTER_<NOME>_RATELIMITDURATIONSECONDS`

O rate limiting é **desabilitado** quando `requests <= 0` ou `durationSeconds <= 0` (usado, por exemplo, no cliente de benchmark `BenchMain`).

### Resposta

Quando o limite é excedido:

- Status HTTP: **429 Too Many Requests**
- Cabeçalhos: `Retry-After: 10`, `Connection: close`
- Corpo: `"429 Too Many Requests"`

O Telnet também aplica rate limiting por IP (resposta `"ERROR: Too many requests"`).

---

## 4. Restrição de IP (whitelist)

### Funcionamento

O `IpRestrictionFilter` (`@Order(10)`) rejeita requisições de IPs que não estão na whitelist do cluster:

- **Caminho:** `java/src/hexacloud/core/server/filter/builtin/IpRestrictionFilter.java`
- **Implementação da regra:** `Cluster.isIpAllowed()` / `ClusterSecurityManager.isIpAllowed()` — `java/src/hexacloud/core/cluster/ClusterSecurityManager.java`

Configuração:

```java
builder.allowedIps("127.0.0.1,10.0.0.0/8");
```

Variável de ambiente: `CLUSTER_<NOME>_ALLOWEDIPS` (lista separada por vírgula). Quando vazia ou não configurada, **todos os IPs são permitidos**.

### Suporte a CIDR/ranges

A implementação atual do core faz **match exato de string** de IP contra a whitelist. Não há validação nativa de blocos CIDR (ex: `10.0.0.0/8`) no `IpRestrictionFilter`. Para restrições baseadas em CIDR/ranges em produção, recomenda-se:

1. Implementar um `HttpFilter` custom que faça a correspondência de rede (ex: usando `java.net.InetAddress` / `SubnetUtils`) e registrá-lo via `.registerFilter()`, ou
2. Delegar a restrição de IP a um reverse proxy/WAF na frente do GateBridge (nginx, AWS ALB, Cloudflare, etc.).

### Resposta

IP não permitido:

- Status HTTP: **403 Forbidden**
- Corpo: `"403 Forbidden - IP Not Allowed"`

---

## 5. CORS

O GateBridge inclui o `CorsFilter`, registrado **sempre como primeiro filtro da cadeia** (ordem 0, sem anotação `@Order`):

- **Caminho:** `java/src/hexacloud/core/server/filter/builtin/CorsFilter.java`
- Registrado automaticamente em `HttpTransport.rebuildFilters()` e `UndertowHttpTransport` (com otimização inline quando é o único filtro ativo).

Cabeçalhos definidos em toda resposta:

| Cabeçalho | Valor |
|---|---|
| `Access-Control-Allow-Origin` | `*` |
| `Access-Control-Allow-Methods` | `GET, POST, OPTIONS, PUT, DELETE` |
| `Access-Control-Allow-Headers` | `X-Cluster-Token, Content-Type, Authorization` |

Requisições `OPTIONS` (preflight) são interrompidas no próprio filtro com status **204 No Content**.

### Consideração de produção

A política atual permite qualquer origem (`*`). Para produção, recomenda-se substituir ou envolver o `CorsFilter` por um filtro custom que valide a origem da requisição (`Origin`) contra uma lista de origens confiáveis, em vez de liberar `*` irrestrito.

---

## 6. Gestão de segredos em produção

### Fontes de configuração (`EnvLoader`)

Segredos e configurações de cluster são resolvidos por `EnvLoader`:

- **Caminho:** `java/src/hexacloud/core/config/EnvLoader.java`
- Ordem de resolução: variável de ambiente `CLUSTER_<NOME>_<PROPRIEDADE>` → arquivo `hexacloud.properties` → defaults.

Exemplos de variáveis de ambiente:

```bash
CLUSTER_PRODUCAO_SECRET=SECRETO_FORTE_AQUI
CLUSTER_PRODUCAO_ALLOWEDIPS=10.0.0.5,10.0.0.6
CLUSTER_PRODUCAO_RATELIMITREQUESTS=200
CLUSTER_PRODUCAO_RATELIMITDURATIONSECONDS=60
```

O caminho do arquivo de propriedades pode ser sobrescrito via `HEXACLOUD_CONFIG_FILE` (env) ou `hexacloud.config.file` (system property).

### Regras de segredos

1. **Não persista segredos em texto plano.** Arquivos de estado em `.state/<cluster>-state.properties` excluem intencionalmente valores sensíveis (segredos e cabeçalhos de ping com token). Segundos são mantidos apenas em memória/runtime.
2. **Não hardcode segredos.** O exemplo em `java/src/hexacloud/application/Main.java` usa `watashi_secretKey` apenas para desenvolvimento/local.
3. **Forneça segredos via variáveis de ambiente ou um secret manager** (Vault, AWS Secrets Manager, etc.) no momento da inicialização do contêiner/pod.
4. **Rotação:** altere a variável de ambiente e reinicie o processo, ou atualize em tempo de execução com `cluster.setSecret(...)` (disponível também via rota administrativa `/v1/...`). Para certificados TLS, use `SslContextPort.reload()` (ver seção 7).

Autenticação delegada também é suportada via `ExternalAuthFilter` (padrão `auth_request`):

```java
gateway.authService("http://auth-service:9000/verify")
```

Caminho: `java/src/hexacloud/core/server/filter/builtin/ExternalAuthFilter.java`.

---

## 7. TLS/SSL

### SPI de contexto SSL

O GateBridge abstrai a terminação TLS através da interface `SslContextPort`:

- **Caminho:** `java/src/hexacloud/core/ports/SslContextPort.java`
- Métodos: `getSslContext()`, `getSslPort()`, `isSslEnabled()`, `reload()` (recarrega keystores/certificados em memória sem derrubar conexões ativas).

### Como configurar

1. Implemente `SslContextPort`, construindo um `SSLContext` a partir de um `KeyStore` (certificado + chave privada) e, opcionalmente, um `TrustStore`:

```java
public class MeuSslContextPort implements SslContextPort {
    private final SSLContext context;
    public MeuSslContextPort(KeyStore keyStore, char[] keyPassword, int sslPort) {
        // inicializa KeyManagerFactory + SSLContext
        this.context = SSLContext.getInstance("TLSv1.3");
        // ...
    }
    public SSLContext getSslContext() { return context; }
    public int getSslPort() { return 8443; }
    public boolean isSslEnabled() { return true; }
    public void reload() { /* recarrega keystores */ }
}
```

2. Registre no builder do gateway:

```java
GatewayFactory.createGateway("gateway-1")
    .createCluster("producao")
    .sslContext(new MeuSslContextPort(keyStore, senha, 8443))
    .enableHttp(true)
    .listen(8443);
```

3. O contexto SSL é aplicado pelos transportes:
   - `HttpTransport` — `com.sun.net.httpserver.HttpsServer` com `HttpsConfigurator(sslContext)`
   - `UndertowHttpTransport` — `builder.addHttpsListener(sslPort, "0.0.0.0", sslContext)`

Caminhos: `java/src/hexacloud/infra/gateway/LocalGatewayAdapter.java` (`.sslContext(...)`), `java/src/hexacloud/core/server/ServerManager.java` (`setSslContext`), `java/test/hexacloud/infra/gateway/SslIntegrationIT.java` (exemplo de uso em teste).

### Recomendações

- Termine TLS no gateway ou em um reverse proxy na frente dele; nunca exponha HTTP puro em redes não confiáveis.
- Use certificados válidos (CA reconhecida ou interna confiável) e versões modernas de TLS (1.2+ / 1.3).
- Para rotação de certificados sem downtime, implemente `SslContextPort.reload()` e acione-o após atualizar os keystores.

---

## 8. Telnet — superfície de ataque

### O que é

O GateBridge pode expor um transporte Telnet (socket TCP de texto claro) para execução de comandos de rota:

- **Caminho:** `java/src/hexacloud/infra/server/TelnetTransport.java`
- Controle: `ServerManager.enableTelnet(boolean)` / `GatewayBuilderPort.enableTelnet(boolean)`
- **Desabilitado por padrão** (`telnetEnabled = false`). Nota: o TUI e o exemplo `Main.java` habilitam Telnet (`enableTelnet(true)`) — destinado a desenvolvimento/local.

### Superfície de ataque

- Canal **sem criptografia** (não usa TLS): credenciais e comandos trafegam em texto claro.
- O token de autenticação, quando exigido, é enviado como primeiro token da linha.
- Executa handlers de rota registrados no `RouteRegistry`, incluindo operações sensíveis de cluster.

### Recomendação para produção

- **Desabilite Telnet em produção:** `.enableTelnet(false)`.
- Se for estritamente necessário, limite o bind a `localhost`, mantenha a whitelist de IP restrita (`allowedIps`) e assegure que o rate limiting esteja ativo.
- O Telnet ainda aplica restrição de IP, rate limiting e autenticação por token quando configurados.

---

## 9. Endpoints públicos

### Rota `/`

A rota raiz `"/"` é tratada de forma especial no roteamento (`TokenAuthFilter` normaliza caminhos iniciados em `/v1/` e mapeia `/v1` para `"/"`). Em `UndertowHttpTransport`, a rota `"/"` recebe `content-type: application/json` por convenção.

### Rotas marcadas como públicas

Qualquer rota anotada com `@RouteMapping(isPublic = true)` é adicionada ao conjunto `publicRoutes` do `RouteRegistry` e **bypassa a autenticação** no `TokenAuthFilter`:

```java
@RouteMapping(value = "/metrics", isPublic = true)
public void metrics(String args, PrintWriter out) { ... }
```

Caminho: `java/src/hexacloud/core/server/route/RouteRegistry.java` (método `registerController` e `isRoutePublic`).

### Risco de exposição

- Endpoints públicos são acessíveis **sem token** e devem expor apenas dados não sensíveis.
- Rotas administrativas internas sob `/v1/` (ex: `getNodes`, `register`, `telemetry`, `setAllowedIps`, `setRateLimit`, `createCluster`) são listadas como `isRouteAdmin` em `RouteRegistry.isRouteAdmin()`. Revisar quais delas são expostas como públicas.
- Em produção, audite o conjunto `publicRoutes` e evite marcar rotas de administração ou telemetria detalhada como públicas sem proteção adicional (IP whitelist ou reverse proxy).

---

## 10. Checklist de produção

- [ ] Token configurado via variável de ambiente `CLUSTER_<NOME>_SECRET` (não hardcoded)
- [ ] `requireToken(true)` ativo; rotas públicas auditadas e mínimas
- [ ] Whitelist de IP definida (`allowedIps`) quando o gateway não for exposto à internet aberta
- [ ] Rate limiting configurado (`rateLimit`) com limites adequados por IP
- [ ] Telnet desabilitado (`.enableTelnet(false)`)
- [ ] CORS revisado: evitar `Access-Control-Allow-Origin: *` irrestrito
- [ ] TLS/SSL configurado via `SslContextPort` ou reverse proxy na frente do gateway
- [ ] Certificados com rotação planejada (`SslContextPort.reload()`)
- [ ] Estado persistido em `.state/` sem segredos (verificado; segredos são runtime-only)
- [ ] Logs de acesso revisados para não gravar tokens ou headers de autorização

---

## Referências de código

| Tema | Caminho |
|---|---|
| Header do token | `java/src/hexacloud/core/utils/network/HttpHeader.java` |
| Filtro de autenticação | `java/src/hexacloud/core/server/filter/builtin/TokenAuthFilter.java` |
| Filtro de IP | `java/src/hexacloud/core/server/filter/builtin/IpRestrictionFilter.java` |
| Filtro de rate limit | `java/src/hexacloud/core/server/filter/builtin/RateLimitFilter.java` |
| Motor de rate limit | `java/src/hexacloud/core/utils/network/RateLimiter.java` |
| Gerenciador de segurança | `java/src/hexacloud/core/cluster/ClusterSecurityManager.java` |
| CORS | `java/src/hexacloud/core/server/filter/builtin/CorsFilter.java` |
| Registro de rotas públicas | `java/src/hexacloud/core/server/route/RouteRegistry.java` |
| Segredos / env | `java/src/hexacloud/core/config/EnvLoader.java` |
| SPI TLS | `java/src/hexacloud/core/ports/SslContextPort.java` |
| Telnet | `java/src/hexacloud/infra/server/TelnetTransport.java` |
| Exemplo (dev) | `java/src/hexacloud/application/Main.java` |
