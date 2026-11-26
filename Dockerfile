FROM ubuntu:24.04

ENV DEBIAN_FRONTEND=noninteractive \
    TZ=Asia/Manila

# tzdata: local timestamps | coreutils: stty | util-linux: flock
RUN apt-get update \
 && apt-get install -y --no-install-recommends tzdata coreutils util-linux \
 && rm -rf /var/lib/apt/lists/*

COPY ingest.sh /usr/local/bin/ingest.sh
# Strip Windows CRLF line endings (in case the repo was cloned on Windows)
RUN sed -i 's/\r$//' /usr/local/bin/ingest.sh \
 && chmod 755 /usr/local/bin/ingest.sh

VOLUME ["/shared"]
CMD ["/usr/local/bin/ingest.sh"]
