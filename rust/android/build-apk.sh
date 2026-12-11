#!/bin/sh
# Builds the Rust Android app.
#   ./build-apk.sh            phone (arm64) release APK
#   ./build-apk.sh x86_64     emulator APK
# Needs: rustup targets, cargo-apk, ANDROID_HOME (SDK) and an NDK under $ANDROID_HOME/ndk.
# Release builds are signed with ~/.android/debug.keystore (made by Android Studio or keytool)
# unless CARGO_APK_RELEASE_KEYSTORE is already set.
set -eu
cd "$(dirname "$0")"
ARCH="${1:-arm64}"
case "$ARCH" in
  arm64|aarch64) TARGET=aarch64-linux-android; ABI=arm64-v8a; TRIPLE=aarch64-linux-android ;;
  x86_64)        TARGET=x86_64-linux-android;  ABI=x86_64;    TRIPLE=x86_64-linux-android ;;
  *) echo "Usage: $0 [arm64|x86_64]"; exit 2 ;;
esac
: "${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}"
if [ -z "${ANDROID_NDK_ROOT:-}" ]; then
  ANDROID_NDK_ROOT=$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1)
  export ANDROID_NDK_ROOT
fi
[ -d "$ANDROID_NDK_ROOT" ] || { echo "No NDK found; install one with the SDK Manager"; exit 1; }
LIBCXX="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$TRIPLE/libc++_shared.so"
mkdir -p "runtime_libs/$ABI"
cp "$LIBCXX" "runtime_libs/$ABI/"
if [ -z "${CARGO_APK_RELEASE_KEYSTORE:-}" ]; then
  export CARGO_APK_RELEASE_KEYSTORE="$HOME/.android/debug.keystore" CARGO_APK_RELEASE_KEYSTORE_PASSWORD=android
fi
cargo apk build --release --target "$TARGET"
echo "APK: $(cd .. && pwd)/target/release/apk/MelbourneTrainPlannerRust.apk"
