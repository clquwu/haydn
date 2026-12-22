# Reproducible multi-stage build for haydn-node (services/haydn-relay)
# Build from repository root:
#   docker build -f services/haydn-node/Dockerfile -t haydn-node:latest .

FROM rust:1.86-bookworm AS builder

ENV CARGO_NET_GIT_FETCH_WITH_CLI=true \
    SOURCE_DATE_EPOCH=1704067200 \
    RUSTFLAGS="--remap-path-prefix=/build=/haydn -C debuginfo=0 -C strip=symbols"

WORKDIR /build
COPY Cargo.toml Cargo.lock ./
COPY core ./core
COPY services/haydn-relay ./services/haydn-relay

RUN cargo build --release --locked --bin haydn-relay \
    && sha256sum target/release/haydn-relay > /build/haydn-relay.sha256

FROM debian:bookworm-slim AS runtime

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --home-dir /nonexistent --shell /usr/sbin/nologin haydn \
    && mkdir -p /var/lib/haydn-node \
    && chown 10001:10001 /var/lib/haydn-node

COPY --from=builder /build/target/release/haydn-relay /usr/local/bin/haydn-relay
COPY --from=builder /build/haydn-relay.sha256 /usr/local/share/haydn-relay.sha256

USER 10001:10001
VOLUME ["/var/lib/haydn-node"]
EXPOSE 8787

ENTRYPOINT ["/usr/local/bin/haydn-relay"]
CMD ["--listen", "0.0.0.0:8787", "--data-dir", "/var/lib/haydn-node"]
