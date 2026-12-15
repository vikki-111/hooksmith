# Shared multi-stage build for both services. One Dockerfile, an ARG selects the module.
#
# Build:
#   docker build --platform linux/arm64 --build-arg MODULE=api -t hooksmith-api .
#   docker build --platform linux/arm64 --build-arg MODULE=worker -t hooksmith-worker .
#
# The runtime stage is a plain JRE with an explicit heap cap so the box's memory budget is
# visible in the image rather than in a deploy script. Alpine keeps the image small enough to
# pull over a home connection and leaves busybox wget available for healthchecks.

# The build stage runs on the host platform, not the target platform. A JAR is
# architecture-independent, and running Maven under QEMU emulation is several times slower.
# Only the runtime stage needs to be arm64.
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src

# Dependencies first: this layer is reused whenever only source changes.
COPY pom.xml .
COPY core/pom.xml core/
COPY api/pom.xml api/
COPY worker/pom.xml worker/
# Poms first, then sources. That way a source-only change reuses the resolved dependency layer
# instead of re-downloading everything. On a cold cache this step dominates the build.
COPY pom.xml .
COPY core/pom.xml core/
COPY api/pom.xml api/
COPY worker/pom.xml worker/
RUN mvn -q -B -pl core,api,worker -am dependency:go-offline -DskipTests || true

COPY core/src core/src
COPY api/src api/src
COPY worker/src worker/src

RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre-alpine

ARG MODULE
ARG JVM_HEAP=512m
ENV MODULE=${MODULE} \
    JVM_HEAP=${JVM_HEAP} \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC"

RUN addgroup -S hooksmith && adduser -S -G hooksmith hooksmith
WORKDIR /app

COPY --from=build /src/${MODULE}/target/${MODULE}-0.1.0-SNAPSHOT.jar /app/app.jar

USER hooksmith
ENTRYPOINT ["sh", "-c", "exec java -Xmx${JVM_HEAP} -jar /app/app.jar"]
