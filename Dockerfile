# ==============================================================================
# Open Data Agent — Multi-Stage Production Dockerfile
# Pre-built GHCR image: ghcr.io/leoyangge/open-data-agent:latest
# Local build:          docker build -t open-data-agent:0.6.1 .
# Full stack (pull):    docker compose --profile full up -d
# Full stack (build):   docker compose --profile full up -d --build
# ==============================================================================

# Stage 1: Build executable JAR on native build host (avoids slow QEMU JDK emulation)
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /workspace

# Cache dependencies first
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

# Copy application sources (local secrets are excluded via .dockerignore / pom.xml)
COPY src ./src
RUN mvn -B package -DskipTests && \
    cp target/open-data-agent-*.jar target/app.jar

# Stage 2: Minimal non-root JRE runtime
FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

LABEL org.opencontainers.image.source="https://github.com/leoyangge/open-data-agent" \
      org.opencontainers.image.description="Open Data Agent: PostgreSQL-native Semantic NL2DSL2SQL Data Agent & Dual-Mode MCP Server" \
      org.opencontainers.image.licenses="Apache-2.0"

# Create dedicated non-root user and writable traces directory
RUN addgroup -S oda && adduser -S oda -G oda && \
    mkdir -p /app/traces /app/config && \
    chown -R oda:oda /app

COPY --from=builder --chown=oda:oda /workspace/target/app.jar /app/app.jar

USER oda

ENV SERVER_PORT=8080 \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
    CMD wget -qO- "http://127.0.0.1:${SERVER_PORT}/actuator/health" | grep -q '"status":"UP"' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
