FROM debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e
SHELL ["/bin/bash", "-o", "pipefail", "-c"]
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*
# Temporal CLI from the GitHub release, checked against hashes from the release's checksums.txt.
# Fly runs amd64; the arm64 hash only exists so the image also builds on an Apple Silicon laptop.
ARG TEMPORAL_VERSION=1.10.2
ARG TEMPORAL_SHA256_AMD64=83393382bc386e64e6b18fd62e2f145662e38a130b075c9c71c4ff65eacf7894
ARG TEMPORAL_SHA256_ARM64=f56b84b9df7c2cccd066e6e6bced63692b15783b7876b456410cc3d7974fbcc3
RUN case "$(dpkg --print-architecture)" in \
      amd64) arch=amd64; sha256="${TEMPORAL_SHA256_AMD64}" ;; \
      arm64) arch=arm64; sha256="${TEMPORAL_SHA256_ARM64}" ;; \
      *) echo "unsupported architecture" >&2; exit 1 ;; \
    esac \
    && curl -fsSL -o /tmp/temporal.tar.gz \
      "https://github.com/temporalio/cli/releases/download/v${TEMPORAL_VERSION}/temporal_cli_${TEMPORAL_VERSION}_linux_${arch}.tar.gz" \
    && echo "${sha256}  /tmp/temporal.tar.gz" | sha256sum -c - \
    && tar -xzf /tmp/temporal.tar.gz -C /usr/local/bin temporal \
    && rm /tmp/temporal.tar.gz
RUN temporal --version | grep -q '1\.10\.2'
RUN mkdir -p /data
EXPOSE 7233 8233
# Fly's private network is IPv6, so bind ::
ENTRYPOINT ["temporal","server","start-dev","--ip","::","--db-filename","/data/temporal.db","--ui-port","8233", \
  "--search-attribute","WispRepo=Keyword","--search-attribute","WispIssue=Int","--search-attribute","WispPhase=Keyword"]
