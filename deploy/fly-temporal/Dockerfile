FROM debian:bookworm-slim
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*
RUN curl -sSf https://temporal.download/cli.sh | sh -s -- --version 1.10.2
ENV PATH="/root/.temporalio/bin:${PATH}"
RUN mkdir -p /data
EXPOSE 7233 8233
# Fly's private network is IPv6, so bind ::
ENTRYPOINT ["temporal","server","start-dev","--ip","::","--db-filename","/data/temporal.db","--ui-port","8233", \
  "--search-attribute","WispRepo=Keyword","--search-attribute","WispIssue=Int","--search-attribute","WispPhase=Keyword"]
