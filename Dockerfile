# syntax=docker/dockerfile:1.7
FROM eclipse-temurin:25-jdk AS build

WORKDIR /app

# The tests run osu-native, which needs it too.
RUN apt-get update && \
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends libicu78 && \
    rm -rf /var/lib/apt/lists/*

COPY gradlew gradlew.bat ./
COPY gradle/ gradle/
COPY build.gradle.kts settings.gradle.kts gradle.properties ./

RUN chmod +x gradlew

RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon dependencies || true

COPY src/ src/

RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon shadowJar

FROM eclipse-temurin:25-jre

WORKDIR /app

RUN apt-get update && \
    DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        netcat-openbsd \
        libicu78 \
    && rm -rf /var/lib/apt/lists/*

RUN mkdir -p logs data/replays

COPY --from=build /app/build/libs/lazer-jar-1.0.0-all.jar ./lazer.jar

ENV JAVA_OPTS="--enable-native-access=ALL-UNNAMED"
ENV JAVA_XMS=256m
ENV JAVA_XMX=1024m

ENTRYPOINT ["sh", "-c", "exec java -Xms${JAVA_XMS} -Xmx${JAVA_XMX} ${JAVA_OPTS} -jar lazer.jar"]
