FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS build
WORKDIR /build
COPY mvnw ./
COPY .mvn .mvn
COPY pom.xml ./
RUN ./mvnw -B -q dependency:go-offline
COPY src src
RUN ./mvnw -B -q package -DskipTests

FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
RUN apt-get update \
    && apt-get install -y --no-install-recommends git util-linux procps tini curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*
# Pinned Claude Code binary, downloaded directly (not via install.sh) and checked against hard-coded hashes.
# The hashes are the checksums from https://downloads.claude.ai/claude-code-releases/2.1.341/manifest.json.
# Fly runs linux-x64; the arm64 hash only exists so the image also builds on an Apple Silicon laptop.
ARG CLAUDE_VERSION=2.1.341
ARG CLAUDE_SHA256_X64=7ed575937424744e244f16560d71438c1f4e77f3d1487b24d153d2750eb4baaa
ARG CLAUDE_SHA256_ARM64=b406fb810df10643416b6699bcab0c64a4bb6c7a766b5c09a591ae0f7d3f6b91
RUN case "$(dpkg --print-architecture)" in \
      amd64) platform=linux-x64;   sha256="${CLAUDE_SHA256_X64}" ;; \
      arm64) platform=linux-arm64; sha256="${CLAUDE_SHA256_ARM64}" ;; \
      *) echo "unsupported architecture" >&2; exit 1 ;; \
    esac \
    && curl -fsSL -o /usr/local/bin/claude \
      "https://downloads.claude.ai/claude-code-releases/${CLAUDE_VERSION}/${platform}/claude" \
    && echo "${sha256}  /usr/local/bin/claude" | sha256sum -c - \
    && chmod 755 /usr/local/bin/claude
RUN claude --version | grep -q '^2\.1\.341 '
# The CLI must never update itself. The agent runner also passes this in the agent's scrubbed env.
ENV DISABLE_AUTOUPDATER=1
RUN useradd --create-home --shell /usr/sbin/nologin agent
COPY --from=build /build/target/wisp-*.jar /app/wisp.jar
COPY deploy/entrypoint.sh /app/entrypoint.sh
# Wisp runs as root (it needs setpriv); the agent runs as the unprivileged user "agent".
# tini runs as PID 1 in plain Docker; -s makes it a subreaper, so orphans still get reaped when it is not PID 1 (Fly).
ENTRYPOINT ["/usr/bin/tini","-s","--","/app/entrypoint.sh"]
