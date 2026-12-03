# 工具链镜像；共用构建脚本在运行时传入源码与构建命令。
# docker build -t todo-ime-build:local - < ime-plugin/scripts/linux-cross.Dockerfile
# 可用 --user "$(id -u):$(id -g)" 匹配宿主非 root 用户，/output 必须可写。
FROM debian:bookworm-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl openjdk-17-jdk-headless python3 \
    && rm -rf /var/lib/apt/lists/*

RUN mkdir -p /opt/android /output \
    && curl -fsSLo /tmp/platform.zip https://dl.google.com/android/repository/platform-35_r02.zip \
    && python3 -c 'import shutil, zipfile; z=zipfile.ZipFile("/tmp/platform.zip"); name, = (n for n in z.namelist() if n.endswith("/android.jar")); src=z.open(name); dst=open("/opt/android/android.jar", "wb"); shutil.copyfileobj(src, dst)' \
    && rm /tmp/platform.zip \
    && curl -fsSLo /opt/android/r8.jar https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.7.18/r8-8.7.18.jar \
    && chown 1000:1000 /output

ENV AJAR=/opt/android/android.jar \
    R8=/opt/android/r8.jar \
    TODO_IME_OUTPUT=/output

USER 1000:1000
