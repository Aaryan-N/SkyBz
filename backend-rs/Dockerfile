# The SkyBz backend. Built by docker-compose.yml with the repository root as context (build.rs reads
# gradle.properties for the version).
FROM rust:1-slim-bookworm AS build
WORKDIR /src
COPY gradle.properties ./
COPY backend-rs/Cargo.toml backend-rs/Cargo.lock backend-rs/build.rs ./backend-rs/
# Dependencies first, so code changes don't rebuild them.
RUN mkdir -p backend-rs/src && echo "fn main() {}" > backend-rs/src/main.rs \
    && cd backend-rs && cargo build --release --locked && rm -rf src target/release/deps/skybz_backend*
COPY backend-rs/src ./backend-rs/src
COPY backend-rs/resources ./backend-rs/resources
COPY backend-rs/dashboard ./backend-rs/dashboard
RUN cd backend-rs && touch src/main.rs && cargo build --release --locked

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 skybz
COPY --from=build /src/backend-rs/target/release/skybz-backend /usr/local/bin/skybz-backend
USER skybz
WORKDIR /app
EXPOSE 8090
HEALTHCHECK --interval=15s --timeout=3s --start-period=20s CMD curl -fsS http://127.0.0.1:8090/health || exit 1
CMD ["skybz-backend"]
