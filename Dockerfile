# syntax=docker/dockerfile:1

# Build stage — JVM bytecode is architecture-independent, so only the runtime stage is multi-arch.
# Pin -noble (Ubuntu 24.04): the unsuffixed tag drifted to 26.04, whose uutils coreutils breaks the launcher.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk-noble AS build

ARG SBT_VERSION=2.0.7
ADD https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}/sbt-${SBT_VERSION}.tgz /tmp/sbt.tgz
RUN tar -xzf /tmp/sbt.tgz -C /usr/local && ln -s /usr/local/sbt/bin/sbt /usr/local/bin/sbt

WORKDIR /build

# The engine artifact comes from GitHub Packages, so sbt needs a read:packages token — passed as a
# BuildKit secret so it never lands in an image layer.
ARG GITHUB_ACTOR=rabestro
COPY project/ project/
COPY build.sbt ./
RUN --mount=type=secret,id=github_token \
    GITHUB_TOKEN=$(cat /run/secrets/github_token) sbt update

COPY src/main/ src/main/
COPY LICENSE Dockerfile .dockerignore ./
RUN --mount=type=secret,id=github_token \
    GITHUB_TOKEN=$(cat /run/secrets/github_token) sbt stage && \
    mkdir -p /build/target/universal && \
    cp -a /build/target/out/jvm/*/*/universal/stage /build/target/universal/

RUN set -eu; \
    distribution=/build/target/distribution; \
    mkdir -p "$distribution"; \
    cp LICENSE "$distribution/LICENSE-reference-bot-MIT"; \
    tar -czf "$distribution/reference-bot-source.tar.gz" \
      LICENSE Dockerfile .dockerignore build.sbt project/build.properties project/plugins.sbt src/main; \
    set -- /build/target/universal/stage/lib/com.fortemate.dicechess-engine_3-*.jar; \
    test "$#" -eq 1; \
    engine_jar=$1; \
    engine_version=${engine_jar##*/com.fortemate.dicechess-engine_3-}; \
    engine_version=${engine_version%.jar}; \
    test -f "/build/target/universal/stage/lib/com.fortemate.dicechess-rules_3-$engine_version.jar"; \
    cd "$distribution"; \
    jar xf "$engine_jar" META-INF/LICENSE; \
    mv META-INF/LICENSE LICENSE-engine-and-rules-AGPL-3.0-only; \
    rmdir META-INF; \
    printf '%s\n' \
      'This image distributes the combined reference bot and Dice Chess engine under AGPL-3.0-only.' \
      'The original reference-bot source keeps its MIT license.' \
      'Reference bot source and build files: reference-bot-source.tar.gz (included here).' \
      "Dice Chess engine and rules $engine_version source and build files:" \
      "https://github.com/fortemate/dicechess-engine/archive/refs/tags/v$engine_version.tar.gz" \
      > SOURCE.txt

# Runtime stage. The bot is an outbound client (no listening port), so no EXPOSE/healthcheck.
FROM eclipse-temurin:25-jre-noble

LABEL org.opencontainers.image.licenses="AGPL-3.0-only"
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app app
WORKDIR /app
COPY --from=build --chown=app:app /build/target/universal/stage /app
COPY --from=build /build/target/distribution /app/distribution
USER app

ENV JAVA_OPTS="-Dcats.effect.warnOnNonMainThreadDetected=false --sun-misc-unsafe-memory-access=allow"

ENTRYPOINT ["/app/bin/dicechess-reference-bot"]
