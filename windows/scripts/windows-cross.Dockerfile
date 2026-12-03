# 可选工具链镜像：手动构建，或向 build-docker.sh 传入 --build-image。
ARG RUST_BASE_IMAGE=rust:1-bookworm
ARG NODE_BASE_IMAGE=node:24-bookworm
FROM ${NODE_BASE_IMAGE} AS node
FROM ${RUST_BASE_IMAGE}
RUN apt-get update \
    && apt-get install -y --no-install-recommends clang lld llvm nsis ninja-build ca-certificates \
    && rm -rf /var/lib/apt/lists/*
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/npm
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
    && rustup target add x86_64-pc-windows-msvc \
    && cargo install --locked --version 0.22.0 cargo-xwin
