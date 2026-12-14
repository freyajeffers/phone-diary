# The development container: the prerequisites tools/bootstrap-dev.sh checks, already met.
#
# Why a Dockerfile rather than a devcontainer "feature" for the SDK: every Android feature
# in the wild installs a different platform set, and this project needs exactly one —
# compileSdk 37 with compileSdkMinor 2, build-tools 37.0.0, JDK 17 (AGP and detekt both
# fail on newer JDKs). Pinning them here means the container and tools/bootstrap-dev.sh
# cannot disagree about what "ready" means, and the SDK download is checksummed instead
# of being whatever the network returns.
#
# Multi-arch on purpose: the maintainer's machine is linux/arm64 (the aarch64 OCI host and
# the test handset's ADB bridge), CI is linux/amd64, and the emulator-less Robolectric
# visual gate renders natively on both. `devcontainers/java:1-17` publishes both.
FROM mcr.microsoft.com/devcontainers/java:1-17-bookworm

# Pinned from Google's repository2-3.xml (cmdline-tools 24.0 = build 17093898). The
# checksum is the one that file publishes for the Linux archive, so a replaced download
# fails the build instead of silently installing a different SDK.
ARG ANDROID_CMDLINE_TOOLS_BUILD=17093898
ARG ANDROID_CMDLINE_TOOLS_SHA1=004febf4fc1c08a429c3a8bb9811ce5b48c69652

ENV ANDROID_HOME=/usr/local/android-sdk \
    ANDROID_SDK_ROOT=/usr/local/android-sdk \
    ANDROID_PLATFORM=android-37.2 \
    ANDROID_BUILD_TOOLS=37.0.0

SHELL ["/bin/bash", "-o", "pipefail", "-c"]

RUN apt-get update \
 && apt-get install -y --no-install-recommends unzip \
 && rm -rf /var/lib/apt/lists/*

# The SDK lives outside $HOME so the SDK layer is not invalidated when the devcontainer
# user is created, and so `gradle` can read it whatever user the container runs as.
RUN mkdir -p "${ANDROID_HOME}/cmdline-tools" \
 && curl -fsSL -o /tmp/cmdline-tools.zip \
      "https://dl.google.com/android/repository/commandlinetools-linux-${ANDROID_CMDLINE_TOOLS_BUILD}_latest.zip" \
 && echo "${ANDROID_CMDLINE_TOOLS_SHA1}  /tmp/cmdline-tools.zip" | sha1sum -c - \
 && unzip -q /tmp/cmdline-tools.zip -d "${ANDROID_HOME}/cmdline-tools" \
 && mv "${ANDROID_HOME}/cmdline-tools/cmdline-tools" "${ANDROID_HOME}/cmdline-tools/latest" \
 && rm /tmp/cmdline-tools.zip

# Licences are accepted non-interactively because this image is a build environment, not a
# distribution of the SDK: the licence text is in ${ANDROID_HOME}/licenses afterwards.
RUN yes | "${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager" --licenses >/dev/null \
 && "${ANDROID_HOME}/cmdline-tools/latest/bin/sdkmanager" --install \
      "platforms;${ANDROID_PLATFORM}" "build-tools;${ANDROID_BUILD_TOOLS}" >/dev/null \
 && rm -rf "${ANDROID_HOME}/.temp" "${HOME}/.android/cache"

ENV PATH="${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${PATH}"

# Gradle's own cache is a volume (devcontainer.json), not a layer: 13 GB of dependencies
# rebuilt on every image change is how a devcontainer becomes something nobody rebuilds.
ENV GRADLE_USER_HOME=/home/vscode/.gradle
