# Build, CI and Release Workflow

GateBridge builds from a single Java 21 source tree (`java/src`) plus the optional
`java/src-tui` source root and a Java 17 compatibility overlay (`java/src-java17`).
Java 8 support was removed: the minimum supported runtime is **Java 17**, and the
default build targets **Java 21** (virtual threads, `ThreadManager` virtual-thread
pool/scheduler).

## 1. Local build profiles

| Profile | Release | Sources | Notes |
|---|---|---|---|
| `java21` (default) | 21 | `java/src` + `java/src-tui` | Virtual threads and the default build. |
| `java17` | 17 | `target/generated-sources/overlay` (base + `java/src-java17`) + `java/src-tui` | Compatibility overlay for Java 17 runtimes. |

Common commands:

```bash
mvn -B clean verify            # Java 21 build + unit tests + ITs + coverage/checkstyle (+ OWASP, advisory)
mvn -B clean verify -Pjava17   # Java 17 overlay build + tests
./scripts/test_all_profiles.sh # full Java 21 + Java 17 package check
./scripts/test_all_profiles.sh --fast
```

`mvn package` produces:

- `target/gatebridge-core-1.4.9-release.jar` — embeddable library JAR (excludes
  `hexacloud/application/**` and `hexacloud/infra/benchmark/**`).
- `target/gatebridge-core-1.4.9-release-edge.jar` — shaded executable JAR with
  `Main-Class: hexacloud.cli.EdgeMain` (runtime dependencies bundled; `tui4j` and
  benchmark/demo classes excluded).

`source-overlay-plugin` merges `java/src` with `java/src-java17` during
`generate-sources` for the `java17` profile. Only the Java 17 overlay remains.

## 1.1 Quality gates

- **Checkstyle** runs in `verify` with `failOnViolation=true`; violations fail the build.
- **JaCoCo** enforces 50% line / 40% instruction coverage.
- **OWASP dependency-check** runs in `verify` with `failBuildOnCVSS=0` but
  `failOnError=false`: when the NVD feed is reachable, any reported vulnerability fails the
  build; when the feed cannot be downloaded (offline/CI rate limits or 403 without an API
  key), the plugin logs an error and the build continues. Run a dependency scan with
  network/NVD API-key access when making a release.
- **Edge smoke test**: `./scripts/smoke_edge.sh` starts the packaged
  `-edge.jar` against a local upstream and checks `/health`, `/ready`, proxying, admin
  auth, `/metrics` and `--health`/`--ready`.

## 2. GitHub Actions workflows

The repository has three workflows in `.github/workflows/`:

### `ci.yml` — Continuous Integration

Triggers on pushes to `master`/`dev` and pull requests. Jobs:

- **detect-jdk** — reads `java.version` from `pom.xml` (currently 21).
- **validate-and-test** — sets up the detected JDK, runs `mvn -B clean verify`, then
  `./scripts/smoke_edge.sh`.
- **verify-compatibility-overlays** — builds the `java17` profile:
  `mvn -B clean package -Pjava17 -DskipTests`.
- **validate-and-test-native-jdk** — runs `mvn -B clean verify -Pjava17` on a real
  JDK 17, then `./scripts/smoke_edge.sh`.

### `release.yml` — Release & Deployment

Runs on `v*` tags (or manual dispatch from `master`). Validates the release tag and
`pom.xml` version, runs `mvn -B clean verify` on JDK 21, requests a JitPack build, and
creates the GitHub Release.

### `bench-image.yml` — Benchmark Image

Publishes the benchmark image built from `Dockerfile.bench` to Docker Hub on
`bench-*` tags or manual dispatch. It is not a production image workflow.

### JitPack (`jitpack.yml`)

JitPack builds Java 21 by default (`mvn install -Pjava21 -DskipTests`) and uses the
`java17` profile for versions whose tag contains `jdk17`.

## 3. Release checklist

1. Update the version in `pom.xml` if needed.
2. Run `mvn -B clean verify` on JDK 21 and `mvn -B clean verify -Pjava17` on JDK 17.
3. Run `./scripts/test_all_profiles.sh --fast`.
4. Smoke-test the executable artifact:
   `java -jar target/gatebridge-core-1.4.9-release-edge.jar --help`.
5. Tag the release (`vX.Y.Z`) and push the tag so `release.yml` runs.

## 4. Native/terminal notes

The TUI is optional (`java/src-tui`, `tui4j` dependency) and is not part of the
headless edge daemon. `BenchMain` and the in-JVM benchmark runner are excluded from the
library and edge JARs; use the container harness in `scripts/bench_docker.sh` for
benchmarks (see `docs/benchmarks/README.md`).
