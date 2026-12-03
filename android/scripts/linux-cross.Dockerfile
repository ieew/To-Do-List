# Toolchain only: build from stdin with --platform linux/amd64; no source or secrets in layers.
FROM eclipse-temurin:21-jdk-noble
SHELL ["/bin/bash", "-o", "pipefail", "-c"]

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl git unzip \
    && rm -rf /var/lib/apt/lists/*

ENV ANDROID_HOME=/opt/android-sdk
ENV PATH="/opt/gradle-9.7.1/bin:${PATH}"
RUN curl --fail --silent --show-error --location --retry 3 \
        https://services.gradle.org/distributions/gradle-9.7.1-bin.zip -o /tmp/gradle.zip \
    && echo 'acd53f1edaf02f1a8ff99879f8a34b302661a057d9b063ae9e35b552f804d20a  /tmp/gradle.zip' | sha256sum -c - \
    && unzip -q /tmp/gradle.zip -d /opt \
    && rm /tmp/gradle.zip

RUN curl --fail --silent --show-error --location --retry 3 \
        https://dl.google.com/android/repository/commandlinetools-linux-16111833_latest.zip -o /tmp/cmdline-tools.zip \
    && echo '0877a1d048fe4a24efe2eff536ca4223f7adeb58648bb81909d33c446918cfa8  /tmp/cmdline-tools.zip' | sha256sum -c - \
    && mkdir -p "$ANDROID_HOME/cmdline-tools" \
    && unzip -q /tmp/cmdline-tools.zip -d /tmp/android-cli \
    && mv /tmp/android-cli/cmdline-tools "$ANDROID_HOME/cmdline-tools/23.0" \
    && rm /tmp/cmdline-tools.zip \
    && sdkmanager="$ANDROID_HOME/cmdline-tools/23.0/bin/sdkmanager" \
    && (set +o pipefail; yes | "$sdkmanager" --sdk_root="$ANDROID_HOME" --licenses >/dev/null) \
    && "$sdkmanager" --sdk_root="$ANDROID_HOME" --install 'platforms;android-37.0' 'build-tools;37.0.0' \
    && test -f "$ANDROID_HOME/platforms/android-37.0/android.jar" \
    && test -x "$ANDROID_HOME/build-tools/37.0.0/aapt2" \
    && test -x "$ANDROID_HOME/build-tools/37.0.0/zipalign" \
    && test -x "$ANDROID_HOME/build-tools/37.0.0/apksigner"

# The Docker wrapper mounts /source read-only, copies Git source into a writable
# temporary directory, and runs bash android/build-linux.sh with /output mounted.
WORKDIR /tmp
CMD ["bash"]
