# syntax=docker/dockerfile:1.7
# The app as a container image: docker build -t payment-polling-temporal .
# (or docker compose --profile app up -d --build; README, "Running in a container")

# --- build: compile and package with the Maven wrapper, tests are CI's job ---------------------------------------
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /src
COPY mvnw pom.xml ./
COPY .mvn .mvn
# Dependencies first, in their own layer: a code change doesn't download them again.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -q dependency:go-offline
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -q -DskipTests package \
 && java -Djarmode=tools -jar target/payment-polling-temporal-*.jar extract --layers --launcher --destination /extracted

# --- run: JRE only, no build tools, no shell needed by the app -----------------------------------------------------
FROM eclipse-temurin:21-jre-alpine
# The base image lags Alpine's security fixes (openssl, busybox, ...): take them at build time. gnupg (and the sqlite
# it pulls in) and fonts are not needed to run a headless server: fewer packages, fewer findings.
RUN apk upgrade --no-cache && apk del --no-cache gnupg fontconfig ttf-dejavu \
 && addgroup -S -g 10001 app \
 && adduser -S -u 10001 -G app -H -s /sbin/nologin app
WORKDIR /app
# Spring Boot's layers, least to most often changed, so a rebuild after a code change only replaces the last one.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER 10001:10001
EXPOSE 8080
# Heap from the container's memory limit, not the host's; an out-of-memory JVM exits (and is restarted) rather than
# limping on. /tmp is the only place written to, so the root filesystem can be read-only (compose: read_only + tmpfs).
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Djava.io.tmpdir=/tmp"
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8080/actuator/health || exit 1
# exec form: the JVM is PID 1 and gets SIGTERM itself, so server.shutdown=graceful applies on docker stop
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
