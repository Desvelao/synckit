# synckit-base: the runtime image every app server builds on. An app image only adds its installDist
# output under /opt/app (with bin/<name>) and sets APP_NAME:
#   FROM synckit-base
#   COPY --chown=app build/install/pricetracker-server /opt/app
#   ENV APP_NAME=pricetracker-server
FROM eclipse-temurin:17-jre-jammy
RUN useradd --system --uid 10001 --create-home app \
 && mkdir -p /data/blobs /opt/app && chown -R app /data /opt/app
ENV PORT=8080 \
    BLOB_DIR=/data/blobs \
    JAVA_OPTS="-XX:MaxRAMPercentage=75"
COPY docker/entrypoint.sh /usr/local/bin/synckit-entrypoint
USER app
WORKDIR /opt/app
VOLUME /data/blobs
EXPOSE 8080
# No curl in the JRE image: bash's /dev/tcp is enough to probe /api/health.
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 CMD \
  bash -c 'exec 3<>/dev/tcp/127.0.0.1/${PORT} && printf "GET /api/health HTTP/1.0\r\nHost: localhost\r\n\r\n" >&3 && head -1 <&3 | grep -q " 200 "'
ENTRYPOINT ["synckit-entrypoint"]
