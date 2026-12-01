#!/bin/sh
# Builds rmapi-kt and rmapi-kt-testing for JitPack and publishes them to the local Maven
# repository it serves them from, as com.github.hafacc.rmapi-kt:rmapi-kt and :rmapi-kt-testing
# at the version $VERSION, the tag.
#
# The library is the Android AAR with the Rust core built for each ABI, so this installs
# what that takes: stable Rust with the Android targets, and where the machine lacks them,
# cargo-ndk, the SDK's command-line tools (checked against their sha256) and the NDK version
# gradle.properties pins. jitpack.yml runs it, and hafacc/rmapi's kt-build.yml runs it the
# same way.
set -eu

: "${VERSION:?set VERSION to the tag being built}"
cd "$(dirname "$0")/.."

property() {
    sed -n "s/^$1=//p" gradle.properties
}

if ! command -v rustup > /dev/null; then
    curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal
fi
PATH="$HOME/.cargo/bin:$PATH"
# a preinstalled toolchain can be older than the crates' rust-version, which tracks stable
rustup toolchain install stable --profile minimal
rustup default stable
rustup target add aarch64-linux-android x86_64-linux-android

if ! command -v cargo-ndk > /dev/null; then
    cargo install cargo-ndk --locked --version "$(property rmapi.cargoNdkVersion)"
fi

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android-sdk}}"
sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$sdkmanager" ]; then
    tools="commandlinetools-linux-$(property rmapi.cmdlineToolsBuild)_latest.zip"
    mkdir -p "$sdk/cmdline-tools"
    curl -sSfo "/tmp/$tools" "https://dl.google.com/android/repository/$tools"
    echo "$(property rmapi.cmdlineToolsSha256)  /tmp/$tools" | sha256sum -c -
    unzip -q "/tmp/$tools" -d "$sdk/cmdline-tools"
    rm -rf "$sdk/cmdline-tools/latest"
    mv "$sdk/cmdline-tools/cmdline-tools" "$sdk/cmdline-tools/latest"
fi
yes | "$sdkmanager" --sdk_root="$sdk" --licenses > /dev/null || true
"$sdkmanager" --sdk_root="$sdk" "ndk;$(property rmapi.ndkVersion)" > /dev/null
echo "sdk.dir=$sdk" > local.properties

./gradlew --no-daemon :lib:publishToMavenLocal :testing:publishToMavenLocal -PjitpackVersion="$VERSION"
