# Comparison image: Spring Cloud Gateway 2023.0.3 on Spring Boot 3.3.5.
# Build from the repository root:
#   docker build -f docker/scg-bench/Dockerfile -t scg-bench:local docker/scg-bench
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre-noble
WORKDIR /app
COPY --from=build /src/target/scg-bench-1.0.jar /app.jar
ENTRYPOINT ["java", "-jar", "/app.jar"]
