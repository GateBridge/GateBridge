# DevOps Gateway - Ping Health-Check Contracts

This document defines the health-check connection contracts and validation rules supported by the DevOps Gateway for all service node protocols: **HTTP**, **WEBSOCKET**, **TCP**, **UDP**, **GRPC**, and **NONE**.

---

## 1. Supported Ping Protocols

The Gateway allows operators to configure a specific health-check protocol per Service Node. The active protocol is displayed in the node details screen and can be cycled in runtime.

### Summary of Protocol Contracts

| Protocol | Health-Check Validation | Latency (RTT) | Telemetry Collection |
|---|---|---|---|
| **`HTTP`** | HTTP GET returns status code `2xx` | Time until response headers read | Parsed from response JSON body |
| **`WEBSOCKET`**| Successful WS handshake & connection | Time until socket handshake opens | Parsed from first incoming Text message |
| **`TCP`** | Successful TCP three-way socket connection | Time to establish TCP handshake | Not supported |
| **`UDP`** | Request datagram sent and a reply datagram received before the timeout | Time until the reply datagram arrives | Not supported |
| **`GRPC`** | Standard `grpc.health.v1.Health/Check` returns `SERVING` | Time until the gRPC health response arrives | Not supported |
| **`NONE`** | No active health-check performed | Not monitored (0 ms) | Disabled / Push-Only |

---

## 2. Active Monitoring (Pull-Based Specifications)

### 2.1. HTTP Contract

- **Method:** `GET`
- **Path:** Customizable (default: `/`).
- **Headers:** Optional custom authorization header (e.g. `X-Cluster-Token: token_secret`).
- **ONLINE criteria:** HTTP response status code is `200` to `299`.
- **Telemetry Payload Schema (JSON):**
  - `status` (String, Optional): `"UP"`
  - `language` (String, Optional): `"NodeJS"`, `"Python"`, etc.
  - `cpu` (Number, Optional): CPU load percentage (e.g., `5.2`).
  - `ram` (Number, Optional): RAM usage in MB (e.g., `42.1`).

### 2.2. WEBSOCKET (WS) Contract

- **Connection:** Standard WebSocket handshake over `ws://` or `wss://` (an `http(s)://` node URL is converted to `ws(s)://`).
- **Flow:**
  1. Gateway establishes the connection and measures handshake latency.
  2. On a successful handshake the node is immediately marked `ONLINE`; the gateway sends a text frame containing `"ping"`.
  3. A text reply is optional telemetry: if the node sends a JSON text frame before the socket closes, `language`, `cpu` and `ram` are parsed with the HTTP schema.
  4. The connection is closed cleanly (the gateway closes it after 500 ms if the node stays silent).
- **ONLINE criteria:** WebSocket handshake completes successfully; health is not blocked on telemetry.

### 2.3. TCP Contract

- **Connection:** Raw socket connection to the node's host IP and port.
- **ONLINE criteria:** Connection succeeds within the configured socket timeout.

### 2.4. UDP Contract

- **Connection:** UDP datagram request/response.
- **Flow:**
  1. Gateway sends the node's `pingPath` text (or `"ping"` when `pingPath` is empty or `"/"`) as a datagram to the node host and port.
  2. Gateway waits for one reply datagram up to the configured request timeout (`ClusterConfig.HTTP_REQUEST_TIMEOUT`).
  3. Reply latency is stored as `latencyMs`.
- **ONLINE criteria:** A reply datagram arrives before the timeout. A silent or unreachable service is marked `OFFLINE`.

### 2.5. GRPC Contract

- **Connection:** Real gRPC call to the standard `grpc.health.v1.Health/Check` service (`grpc-netty-shaded` transport, `grpc-services` health stub).
- **Request:** The service name is the node's `pingPath` with its leading `/` removed; an empty path or `"/"` checks overall server health.
- **TLS:** Plaintext by default; nodes registered with an `https://` or `grpcs://` URL use transport security.
- **Status mapping:**
  - `SERVING` → `ONLINE`, latency measured until the response.
  - Any other health status → `UNSTABLE`.
  - Connection error, deadline exceeded or unknown service → `OFFLINE`.

### 2.6. NONE Contract

- **Behavior:** The gateway skips scheduling any health checks.
- **ONLINE criteria:** Stays registered in the status assigned during registration (or updated via passive push-based telemetry).

---

## 3. Telemetry Schema (For HTTP and WebSocket Pull)

When a node uses `HTTP` or `WEBSOCKET` and is `ONLINE`, the Gateway parses the response body or text frame as JSON. All fields are optional:

```json
{
  "status": "UP",
  "language": "Go",
  "cpu": 2.1,
  "ram": 18.6,
  "message": "Dynamic telemetry update"
}
```
If `language` is omitted, the DevOps Panel falls back to displaying the transport protocol (`HTTP` or `WebSocket`).

---

## 4. Passive Monitoring (Push-Based Telemetry)

Instead of the Gateway actively pinging the service node (Pull-based), a service node can choose to actively push its metrics to the Gateway. This is especially useful for nodes using a `PingProtocol` of `NONE`.

### 4.1. HTTP Push-Based Endpoint

- **Method:** `GET` or `POST`
- **URL Path:** `/v1/telemetry`
- **Listener:** token-protected management listener (`GB_ADMIN_PORT`, default `127.0.0.1:9090`); set `GB_ADMIN_TOKEN` on `EdgeMain` or `gatebridge.admin.token` for the embedded API.
- **Authentication:** `Authorization: Bearer <token>` or `X-Admin-Token: <token>`. `GET /metrics` is on the same listener.
- **Query Parameters:**
  - `host` (String, Required): The registered host of the node (e.g. `localhost` or `http://localhost`).
  - `port` (Number, Required): The registered port of the node (e.g. `3004`).
  - `cpu` (Number, Optional): CPU load percentage (e.g. `2.5`).
  - `ram` (Number, Optional): RAM usage in MB (e.g. `45.3`).
  - `language` or `lang` (String, Optional): Node runtime environment (e.g. `Go`, `NodeJS`).
  - `latency` (Number, Optional): Custom-measured response latency in ms.
  - `status` (String, Optional): `ONLINE`, `UNSTABLE`, or `OFFLINE`.
  - `event` (String, Optional): Custom microservice event name to dispatch through the GateBridge event bus.
  - `protocol` (String, Optional): Source/application protocol for the submitted event, such as `http`, `ws`, `grpc`, `tcp`, or `udp`. Defaults to the node's configured ping protocol.
  - `format` (String, Optional): Payload format for event consumers, such as `json`, `text`, `protobuf`, or `cloudevent`. Defaults to `text`.
  - Any additional `key=value` pairs are included as event attributes when `event` is present. Reserved fields (`host`, `port`, `event`, `protocol`, `format`, `token`) are not forwarded as event attributes.
  
- **Example Request URL:**
  ```
  http://127.0.0.1:9090/v1/telemetry?host=localhost&port=3004&cpu=2.5&ram=45.3&language=NodeJS&status=ONLINE
  ```
- **Example Request URL With Custom Event:**
  ```
  http://127.0.0.1:9090/v1/telemetry?host=localhost&port=3004&event=cache.warmed&protocol=grpc&format=json&detail=products
  ```
- **Example Request:**
  ```
  curl -H "Authorization: Bearer $GB_ADMIN_TOKEN" \
    "http://127.0.0.1:9090/v1/telemetry?host=localhost&port=3004&cpu=2.5&ram=45.3&status=ONLINE"
  ```
- **Example Response:**
  ```
  SUCCESS: Telemetry updated for localhost:3004
  ```

The previous `/clusters/<clusterName>/telemetry` data-port route was replaced by the
token-protected management endpoint. `gatebridge.admin.legacy.singleport=true` only exists
as an opt-in compatibility switch for legacy single-port setups.

### 4.2. Telnet Push-Based Command

- **Port:** Base gateway port (e.g. `3000`).
- **Syntax:**
  ```
  TELEMETRY <host> <port> [key=value] [key=value] ...
  ```
- **Example Command:**
  ```
  TELEMETRY localhost 3004 cpu=2.5 ram=45.3 language=NodeJS status=ONLINE
  ```
- **Example Command With Custom Event:**
  ```
  TELEMETRY localhost 3004 event=cache.warmed protocol=grpc format=json detail=products
  ```

---

## 5. Exposing Telemetry via JSON REST API

To retrieve the real-time telemetry metrics of all registered nodes in a cluster via an HTTP JSON endpoint, you can query:

- **Method:** `GET`
- **URL Path:** `/v1/get_nodes_json`
- **Listener:** token-protected management listener (`GB_ADMIN_PORT`, default `127.0.0.1:9090`).
- **Headers:** `Authorization: Bearer <token>` or `X-Admin-Token: <token>` (`GB_ADMIN_TOKEN`).
- **Example Request:**
  ```
  curl -H "Authorization: Bearer $GB_ADMIN_TOKEN" http://127.0.0.1:9090/v1/get_nodes_json
  ```
- **Example Response (`application/json`):**
  ```json
  [
    {
      "host": "http://localhost",
      "port": 3004,
      "status": "ONLINE",
      "isExternal": false,
      "pingProtocol": "HTTP",
      "pingPath": "/",
      "pingHeaderName": null,
      "pingHeaderValue": null,
      "latencyMs": 12,
      "cpuUsage": 5.3,
      "ramUsage": 42.1,
      "runtime": "NodeJS"
    }
  ]
  ```
