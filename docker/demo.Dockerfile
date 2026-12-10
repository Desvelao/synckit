# The demo app server: shows how an app image is built on synckit-base.
ARG BASE_IMAGE=synckit-base:latest
FROM eclipse-temurin:17-jdk-jammy AS build
WORKDIR /repo
COPY . .
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon -Psynckit.android=false :examples:demo-server:installDist -x test

FROM ${BASE_IMAGE}
COPY --from=build --chown=app /repo/examples/demo-server/build/install/demo-server /opt/app
ENV APP_NAME=demo-server
