# syntax=docker/dockerfile:1
# Wearsic server engine — one-command deployment on any Linux box, NAS or Pi:
#   docker compose up -d --build
# or plain: docker build -t wearsic-server . && docker run -p 8080:8080 -v wearsic-data:/data wearsic-server
# Build context MUST be the repo root (the Gradle build spans app + server).

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN ./gradlew :wearsic-server:installDist --no-daemon -x test

FROM eclipse-temurin:21-jre
# ffmpeg: server-side transcoding of non-AAC songs + EBU R128 loudnorm
# analysis. curl: the HEALTHCHECK probe.
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg curl \
    && rm -rf /var/lib/apt/lists/*

COPY --from=build /src/wearsic-server/build/install/wearsic-server /opt/wearsic
# The operator CLI travels with the engine (same layout the Termux
# installer produces); WEARSIC_DIR points it at the install root.
COPY --from=build /src/wearsic-server/wearsic /opt/wearsic/wearsic
RUN chmod +x /opt/wearsic/wearsic && ln -s /opt/wearsic/wearsic /usr/local/bin/wearsic

ENV PORT=8080 \
    WEARSIC_DB_PATH=/data/wearsic.db \
    WEARSIC_STATE_DIR=/data/state \
    WEARSIC_DIR=/opt/wearsic

VOLUME ["/data"]
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD curl -sf http://127.0.0.1:8080/health >/dev/null || exit 1

ENTRYPOINT ["/opt/wearsic/bin/wearsic-server"]
