# GateBridge Documentation

## Overview

GateBridge is a lightweight Java gateway and reverse proxy framework (Java 17/21) for cluster routing, health checking, L4/L7 proxying and optional terminal-based telemetry monitoring. The executable headless artifact is `target/gatebridge-core-<version>-edge.jar` (`hexacloud.cli.EdgeMain`).

For internals, concurrency, request lifecycles and contributor standards, see the **[Core Architecture Guide](architecture.md)**. Measured performance is in **[Benchmarks](benchmarks/README.md)**.

## Documentation links

- [Core Architecture Guide](architecture.md) — architecture covering system design, hexagonal ports-and-adapters, virtual threads, request/connection lifecycles, TUI and Java 17/21 builds.
- [Deployment Guide](deployment.md) — executable edge JAR, Docker/Compose, systemd, Kubernetes, probes, `GB_*` env vars and admin token.
- [Gateway Usage](gateway.md) — how to configure a gateway, register servers, and start the local control plane.
- [Terminal UI](terminal-ui.md) — how `TerminalUI` works, its screens, and how to run the monitor.
- [Concurrency & Threads](thread-manager.md) — how `ThreadManager` uses virtual threads on Java 21 and bounded platform pools on the Java 17 overlay.
- [Framework Extensibility](framework-extensibility.md) — how to programmatically configure security, rates, and register route controllers.
- [Custom Events](events.md) — how to define and dispatch custom events, how to register event listener controllers, and built-in event behavior.
- [Examples](examples.md) — practical bootstrap and event wiring patterns for GateBridge.
- [Logging System](logging.md) — how to integrate logging adapters (like Log4j2), log levels, and TUI redirection.
- [Security Guide](security.md) — authentication, rate limiting, IP restriction, CORS, secrets, TLS/SSL, Telnet surface, management auth and public endpoints.
- [Benchmarks](benchmarks/README.md) — methodology and published runs; see the [2026-12-24 competitive comparison](benchmarks/2026-12-24-competitive-comparison.md) (latest: GateBridge vs Spring Cloud Gateway vs nginx), [2026-12-24 optimized-proxy](benchmarks/2026-12-24-optimized-proxy.md) and [2026-12-23 pooled-client](benchmarks/2026-12-23-pooled-client.md) reports, plus the [2026-12-22 reference](benchmarks/2026-12-22-1gb-balanced.md) and [diagnosis](benchmarks/2026-12-22-diagnosis.md).
- [Build, CI & Release](build-workflow.md) — Java 17/21 profiles, overlay, `ci.yml`, JitPack and release flow.
- [Monitoring](operations/monitoring.md) — `/health`, `/ready`, `/metrics`, `/v1/*` and admin token.
- [Scope & Technical Debt Audit](scope-audit.md) — closed scope (existing feature set), what is genuinely broken/incoherent, technical debt and cleanup order.
