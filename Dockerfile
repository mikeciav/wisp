FROM eclipse-temurin:25-jdk AS build
WORKDIR /build
COPY mvnw ./
COPY .mvn .mvn
COPY pom.xml ./
RUN ./mvnw -B -q dependency:go-offline
COPY src src
RUN ./mvnw -B -q package -DskipTests

FROM eclipse-temurin:25-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends git util-linux curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*
# Native installer drops a symlink into ~/.local/bin; copy the real binary somewhere on PATH.
ARG CLAUDE_VERSION=2.1.341
RUN curl -fsSL https://claude.ai/install.sh | bash -s ${CLAUDE_VERSION} \
    && cp "$(readlink -f /root/.local/bin/claude)" /usr/local/bin/claude \
    && chmod 755 /usr/local/bin/claude \
    && claude --version
RUN useradd --create-home --shell /usr/sbin/nologin agent
COPY --from=build /build/target/wisp-*.jar /app/wisp.jar
# Wisp runs as root (it needs setpriv); the agent runs as the unprivileged user "agent".
ENTRYPOINT ["java","-XX:+UseSerialGC","-XX:MaxRAMPercentage=60","-jar","/app/wisp.jar"]
