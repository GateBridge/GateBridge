# syntax=docker/dockerfile:1
#
# GateBridge production image (not the bench image).
# Builds GateBridge from source and runs gatebridge-core-1.4.9-release.jar
# on eclipse-temurin:21-jre-noble.
#
# Build from the repository root:
#   docker build -f docker/Dockerfile -t gatebridge:1.4.9-release .
#
# Run:
#   docker run --rm -p 4001:4001 -p 3001:3001 \
#     -e GB_ROLE=gateway -e GB_UPSTREAMS=upstream:3001 \
#     gatebridge:1.4.9-release

# 1. Build GateBridge (fat jar with runtime dependencies)
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY java ./java
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -DskipTests package

# 2. Runtime
FROM eclipse-temurin:21-jre-noble

# Usuário não-root para execução em produção
RUN groupadd -r gatebridge && useradd -r -g gatebridge -d /app -s /sbin/nologin gatebridge

WORKDIR /app
COPY --from=build /src/target/gatebridge-core-1.4.9-release.jar /app/gatebridge-core-1.4.9-release.jar

# Porta do gateway (4001) e da upstream (3001)
EXPOSE 4001 3001

ENV JAVA_OPTS="-Xms512m -Xmx1g -XX:+UseG1GC -XX:+AlwaysPreTouch -XX:+ExitOnOutOfMemoryError"
ENV GB_BASE_PORT="4001"
ENV GB_ROLE="gateway"
ENV GB_UPSTREAMS=""

USER gatebridge

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/gatebridge-core-1.4.9-release.jar"]
