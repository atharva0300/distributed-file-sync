# ── Build stage ──────────────────────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

COPY pom.xml /build/pom.xml
COPY file-sync-core/pom.xml /build/file-sync-core/pom.xml
COPY file-sync-service/pom.xml /build/file-sync-service/pom.xml
COPY sync-worker-service/pom.xml /build/sync-worker-service/pom.xml
RUN mvn -q -pl sync-worker-service -am dependency:go-offline

COPY file-sync-core/src /build/file-sync-core/src
COPY sync-worker-service/src /build/sync-worker-service/src
RUN mvn -q -pl sync-worker-service -am package -DskipTests

# ── Runtime stage ────────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /build/sync-worker-service/target/sync-worker-service-*.jar /app/app.jar
EXPOSE 8081
ENTRYPOINT ["java", "-XX:+UseG1GC", "-Xmx256m", "-jar", "/app/app.jar"]
