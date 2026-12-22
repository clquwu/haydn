FROM rust:1.86-bookworm AS builder
WORKDIR /src
COPY . .
RUN cargo build --release -p haydn-space-node

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates && rm -rf /var/lib/apt/lists/*
RUN useradd -r -u 10001 -m haydn
COPY --from=builder /src/target/release/haydn-space-node /usr/local/bin/haydn-space-node
RUN mkdir -p /var/lib/haydn-space && chown haydn:haydn /var/lib/haydn-space
USER haydn
VOLUME ["/var/lib/haydn-space"]
EXPOSE 8788
ENTRYPOINT ["/usr/local/bin/haydn-space-node"]
CMD ["--listen", "0.0.0.0:8788", "--public-origin", "https://space.example.com", "--operator", "community-hub", "--data-dir", "/var/lib/haydn-space"]
