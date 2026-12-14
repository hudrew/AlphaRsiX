# Multi-stage Dockerfile: Temurin 25 JDK (compile + unit tests) -> Temurin 25 JRE (lightweight runtime)

FROM maven:3.9-eclipse-temurin-25 AS builder
WORKDIR /build

ENV TZ=UTC

COPY alpharsix/pom.xml alpharsix/lombok.config alpharsix/
COPY alpharsix/common/pom.xml alpharsix/common/pom.xml
COPY alpharsix/engine/pom.xml alpharsix/engine/pom.xml
COPY alpharsix/indicator/pom.xml alpharsix/indicator/pom.xml
COPY alpharsix/extensions/pom.xml alpharsix/extensions/pom.xml
COPY alpharsix/backtest/pom.xml alpharsix/backtest/pom.xml
COPY alpharsix/server/pom.xml alpharsix/server/pom.xml

COPY alpharsix/common/src alpharsix/common/src
COPY alpharsix/engine/src alpharsix/engine/src
COPY alpharsix/indicator/src alpharsix/indicator/src
COPY alpharsix/extensions/src alpharsix/extensions/src
COPY alpharsix/backtest/src alpharsix/backtest/src
COPY alpharsix/server/src alpharsix/server/src

COPY alpharsix/test-fixtures/config/ /build/demo-config/

WORKDIR /build/alpharsix

# Compile, run full JUnit 6 (JUnit Jupiter) test suite + JaCoCo coverage (including 8-TF Prefix Invariance Test), and package
ARG HTTP_PROXY=""
ARG HTTPS_PROXY=""
RUN --mount=type=cache,target=/root/.m2 --mount=type=secret,id=maven_settings \
    MVN_SETTINGS_ARG=""; \
    PROXY_URL="${HTTPS_PROXY:-$HTTP_PROXY}"; \
    if [ -n "$PROXY_URL" ]; then \
      PROXY_HOST=$(printf '%s' "$PROXY_URL" | sed -E 's|^https?://||; s|/.*||; s|:.*||'); \
      PROXY_PORT=$(printf '%s' "$PROXY_URL" | sed -E 's|^https?://||; s|/.*||; s|^[^:]+:||'); \
      if [ -n "$PROXY_HOST" ] && [ -n "$PROXY_PORT" ] && [ "$PROXY_HOST" != "$PROXY_PORT" ]; then \
        printf '<settings><proxies><proxy><id>https-proxy</id><active>true</active><protocol>https</protocol><host>%s</host><port>%s</port></proxy><proxy><id>http-proxy</id><active>true</active><protocol>http</protocol><host>%s</host><port>%s</port></proxy></proxies></settings>\n' \
          "$PROXY_HOST" "$PROXY_PORT" "$PROXY_HOST" "$PROXY_PORT" > /tmp/settings-proxy.xml; \
        MVN_SETTINGS_ARG="-s /tmp/settings-proxy.xml"; \
      fi; \
    fi; \
    if [ -f /run/secrets/maven_settings ]; then \
      MVN_SETTINGS_ARG="-s /run/secrets/maven_settings"; \
    fi; \
    mvn -B -ntp -U -Daether.connector.basic.threads=2 -Daether.connector.http.retryHandler.count=5 -Daether.transport.http.connectionMaxTtl=60 $MVN_SETTINGS_ARG clean verify

FROM eclipse-temurin:25-jre AS runtime
WORKDIR /app

ENV TZ=UTC
ENV JAVA_OPTS="-Xms512m -Xmx1g -XX:+UseG1GC -Dfile.encoding=UTF-8 -Duser.timezone=UTC"

RUN groupadd -r quant && useradd -r -g quant quant \
    && mkdir -p /app/config /app/sql /data/ticks /data/output /data/warmup \
    && chown -R quant:quant /app /data

COPY --from=builder /build/alpharsix/backtest/target/alpharsix-backtest-1.0.0-shaded.jar /app/alpharsix-lab.jar
COPY --from=builder /build/alpharsix/server/target/alpharsix-server-1.0.0.jar /app/alpharsix-server.jar
COPY --from=builder /build/demo-config /app/config
COPY --from=builder /build/alpharsix/server/src/main/resources/db/schema.sql /app/sql/schema.sql

USER quant

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/alpharsix-lab.jar \"$@\"", "--"]
