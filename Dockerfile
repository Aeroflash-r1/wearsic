# syntax=docker/dockerfile:1
# Wearsic server engine — one-command deployment on any Linux box, NAS or Pi:
#   docker compose up -d --build
# or plain: docker build -t wearsic-server . && docker run -p 8080:8080 -v wearsic-data:/data wearsic-server
# Build context MUST be the repo root (the Gradle build spans app + server).
#
# Base images are pinned by digest (refresh deliberately with
# `docker buildx imagetools inspect eclipse-temurin:21-jdk` — a floating
# :21 tag silently moving under a security-sensitive engine is exactly
# what pinning prevents; repin to pick up new JDK patch releases).

FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src
COPY . .
RUN ./gradlew :wearsic-server:installDist --no-daemon -x test

FROM eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
# ffmpeg: server-side transcoding of non-AAC songs + EBU R128 loudnorm
# analysis. curl: the HEALTHCHECK probe. gosu: privilege drop in the
# entrypoint (engine runs as the unprivileged `wearsic` user, not root).
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg curl gosu \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 10001 --create-home --home-dir /home/wearsic wearsic

COPY --from=build --chown=wearsic:wearsic /src/wearsic-server/build/install/wearsic-server /opt/wearsic
# The operator CLI travels with the engine (same layout the Termux
# installer produces); WEARSIC_DIR points it at the install root.
COPY --from=build --chown=wearsic:wearsic /src/wearsic-server/wearsic /opt/wearsic/wearsic
RUN chmod +x /opt/wearsic/wearsic && ln -s /opt/wearsic/wearsic /usr/local/bin/wearsic \
    && mkdir -p /data && chown wearsic:wearsic /data
COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint
RUN chmod +x /usr/local/bin/docker-entrypoint

ENV PORT=8080 \
    WEARSIC_DB_PATH=/data/wearsic.db \
    WEARSIC_STATE_DIR=/data/state \
    WEARSIC_DIR=/opt/wearsic \
    WEARSIC_AUTO_UPDATE=0

VOLUME ["/data"]
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD curl -sf http://127.0.0.1:8080/health >/dev/null || exit 1

ENTRYPOINT ["/usr/local/bin/docker-entrypoint"]
CMD ["/opt/wearsic/bin/wearsic-server"]
