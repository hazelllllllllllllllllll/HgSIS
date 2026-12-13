# syntax=docker/dockerfile:1
#
# Hydrogen SIS, Linux OCI image.
#
#   docker build -t hydrogen-sis .
#   docker run -p 8080:8080 -v /srv/hydrogen/config:/etc/hydrogen hydrogen-sis
#
# Configuration: a mounted folder at /etc/hydrogen is read as extra Spring config (application.yml /
# application.properties there), and environment variables, which win over it, work too (HYDROGEN_ROLES, SERVER_PORT,
# HYDROGEN_SETUP_ENABLED, HYDROGEN_SETUP_TOKEN_FILE, HYDROGEN_TENANCY_MODE, ...). Put database passwords in
# the mounted config or an orchestrator secret, never in the image. /var/lib/hydrogen holds local state
# (setup token and lock, file storage); mount a volume there to keep it across container replacements.

# ---- build ----------------------------------------------------------------------------------------
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src

# Wrapper and build scripts first, so the Gradle distribution and dependency layers are cached until the
# build files change.
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY hydrogen-core/build.gradle.kts hydrogen-core/
COPY hydrogen-db/build.gradle.kts hydrogen-db/
COPY hydrogen-domain/build.gradle.kts hydrogen-domain/
COPY hydrogen-worker/build.gradle.kts hydrogen-worker/
COPY hydrogen-web/build.gradle.kts hydrogen-web/
COPY hydrogen-app/build.gradle.kts hydrogen-app/
COPY hydrogen-installer/build.gradle.kts hydrogen-installer/
RUN chmod +x gradlew && ./gradlew --no-daemon --version

COPY . .
RUN ./gradlew :hydrogen-app:bootJar --no-daemon -x test \
 && cp hydrogen-app/build/libs/hydrogen-app-*.jar /hydrogen-app.jar

# ---- runtime --------------------------------------------------------------------------------------
FROM eclipse-temurin:25-jre

# curl is the HEALTHCHECK probe; the base image does not ship it.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl ca-certificates \
 && rm -rf /var/lib/apt/lists/* \
 && groupadd --system --gid 10001 hydrogen \
 && useradd --system --uid 10001 --gid hydrogen --home-dir /var/lib/hydrogen --shell /usr/sbin/nologin hydrogen \
 && mkdir -p /app /etc/hydrogen /var/lib/hydrogen \
 && chown -R hydrogen:hydrogen /etc/hydrogen /var/lib/hydrogen \
 && chmod 700 /etc/hydrogen /var/lib/hydrogen

COPY --from=build --chown=root:root /hydrogen-app.jar /app/hydrogen-app.jar

USER hydrogen
WORKDIR /var/lib/hydrogen

# HYDROGEN_ROLES and SERVER_PORT are deliberately not set here: an environment variable beats the mounted
# application.yml, so setting them in the image would stop hydrogen.roles / server.port in /etc/hydrogen
# from working. The jar's own defaults are roles=all, port 8080. HYDROGEN_SETUP_TOKEN_FILE below does beat a
# token-file in the YAML; it only matters when setup is switched on.
ENV HYDROGEN_SETUP_TOKEN_FILE=/var/lib/hydrogen/setup-token.txt \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8"

VOLUME ["/etc/hydrogen", "/var/lib/hydrogen"]
EXPOSE 8080

# /healthz skips district routing, so no Host header is needed. It follows SERVER_PORT. It is plain HTTP:
# a deployment that makes Hydrogen itself serve TLS (server.ssl) should override this check.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD curl -fsS -o /dev/null "http://127.0.0.1:${SERVER_PORT:-8080}/healthz" || exit 1

ENTRYPOINT ["java", "-jar", "/app/hydrogen-app.jar", "--spring.config.additional-location=optional:file:/etc/hydrogen/"]
