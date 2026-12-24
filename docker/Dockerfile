# syntax=docker/dockerfile:1
#
# GateBridge production image (not the bench image).
# Builds the executable edge artifact (target/gatebridge-core-<version>-edge.jar)
# from source and runs it on eclipse-temurin:21-jre-noble.
#
# Build from the repository root:
#   docker build -f docker/Dockerfile -t gatebridge:1.4.9-release .
#
# Run:
#   docker run --rm -p 4001:4001 \
#     -e GB_UPSTREAMS=upstream:80 \
#     gatebridge:1.4.9-release
#
# GB_BASE_PORT is the base transport port; HTTP listens on GB_BASE_PORT + 1
# (default 4000 -> HTTP 4001).

# 1. Build GateBridge (library jar + executable edge jar with runtime dependencies)
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY java ./java
RUN mvn -B -q -DskipTests package

# 2. Runtime
FROM eclipse-temurin:21-jre-noble

# Non-root user for production execution
RUN groupadd -r gatebridge && useradd -r -g gatebridge -d /app -s /sbin/nologin gatebridge

WORKDIR /app
COPY --from=build /src/target/gatebridge-core-1.4.9-release-edge.jar /app/gatebridge-core-1.4.9-release-edge.jar

# Gateway HTTP port (GB_BASE_PORT + 1)
EXPOSE 4001

ENV JAVA_OPTS="-Xms256m -Xmx512m -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError"
ENV GB_BASE_PORT="4000"
ENV GB_PROFILE="BALANCED_1GB"
ENV GB_UPSTREAMS=""

USER gatebridge

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/gatebridge-core-1.4.9-release-edge.jar"]
