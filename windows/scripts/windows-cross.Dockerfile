# 可选工具链镜像：手动构建，或向 build-docker.sh 传入 --build-image。
ARG RUST_BASE_IMAGE=rust:1-bookworm
ARG NODE_BASE_IMAGE=node:24-bookworm
FROM ${NODE_BASE_IMAGE} AS node

# Bookworm 的 NSIS 3.08 没有 Tauri 打包所需的 Win/RestartManager.nsh；
# 用同一基础镜像编译新版 Linux makensis，避免依赖更新的 glibc。
FROM ${RUST_BASE_IMAGE} AS nsis
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl scons g++ zlib1g-dev \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /tmp/nsis
RUN curl -fsSL --retry 3 https://deb.debian.org/debian/pool/main/n/nsis/nsis_3.13.orig.tar.xz -o source.tar.xz \
    && curl -fsSL --retry 3 https://deb.debian.org/debian/pool/main/n/nsis/nsis-common_3.13-1_all.deb -o common.deb \
    && printf '%s\n' \
       '830556b24178635f9f85a35d81ba356acd9e569d9e5bc3660e06f9e66f895636  source.tar.xz' \
       '5d66cf54a09214dd7874a038a94af42894066d1fb136d662619528b0c7ed1c8c  common.deb' | sha256sum -c - \
    && tar -xJf source.tar.xz --strip-components=1 \
    && dpkg-deb -x common.deb /tmp/nsis-data \
    && scons -j"$(nproc)" SKIPSTUBS=all SKIPPLUGINS=all SKIPUTILS=all SKIPMISC=all \
       NSIS_CONFIG_CONST_DATA_PATH=no makensis

FROM ${RUST_BASE_IMAGE}
# Tauri CLI 2.12.4 即使只打包 Windows，也会在 Linux 中探测托盘库。
RUN apt-get update \
    && apt-get install -y --no-install-recommends clang lld llvm ninja-build ca-certificates \
       pkg-config libayatana-appindicator3-dev zlib1g \
    && rm -rf /var/lib/apt/lists/*
COPY --from=nsis /tmp/nsis/build/urelease/makensis/makensis /usr/bin/makensis
COPY --from=nsis /tmp/nsis-data/usr/share/nsis/ /usr/share/nsis/
RUN for dir in Stubs Include Plugins Contrib; do ln -s "/usr/share/nsis/$dir" "/usr/$dir"; done \
    && makensis -VERSION \
    && test -f /usr/share/nsis/Include/Win/RestartManager.nsh
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/local/lib/node_modules/npm
RUN ln -sf ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm \
    && rustup target add x86_64-pc-windows-msvc \
    && cargo install --locked --version 0.23.1 cargo-xwin
