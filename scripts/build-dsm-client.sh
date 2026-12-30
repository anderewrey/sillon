#!/usr/bin/env bash
# Builds dsm-client for Android and puts its pieces under .dsm-client/ (git-ignored, survives gradle clean), where Gradle
# picks them up: jniLibs/<abi>/libdsm_ffi.so, kotlin/ (generated bindings + Android glue)
# and Cargo.lock (for the version of the certificate verifier's Android component).
#
# Usage: scripts/build-dsm-client.sh <path to a dsm-client checkout> [abi ...]
# Needs: rustup with the Android targets, cargo-ndk, an Android NDK (ANDROID_NDK_HOME).
set -euo pipefail

src="$(cd "${1:?path to dsm-client checkout}" && pwd)"
shift
if [ $# -eq 0 ]; then set -- arm64-v8a; fi  # add x86_64 for an emulator
abis=("$@")

here="$(cd "$(dirname "$0")/.." && pwd)"
out="$here/.dsm-client"
rm -rf "$out"
mkdir -p "$out/jniLibs" "$out/kotlin"

# 16 KB page alignment (Android 15+ devices with 16 KB pages refuse unaligned libraries).
export RUSTFLAGS="${RUSTFLAGS:-} -C link-arg=-Wl,-z,max-page-size=16384"

targets=()
for abi in "${abis[@]}"; do targets+=(-t "$abi"); done

(cd "$src" && cargo ndk --platform 26 "${targets[@]}" -o "$out/jniLibs" build -p dsm-ffi --release --features test-app)

first_lib="$(find "$out/jniLibs" -name libdsm_ffi.so | head -n 1)"
(cd "$src" && cargo run -q -p uniffi-bindgen -- generate \
    --library "$first_lib" --language kotlin --no-format --out-dir "$out/kotlin")
# Symbols were only needed to generate the bindings.
strip="$(echo "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-strip)"
find "$out/jniLibs" -name '*.so' -exec "$strip" --strip-unneeded {} +

cp -r "$src/bindings/kotlin/src/main/kotlin/." "$out/kotlin/"
cp "$src/Cargo.lock" "$out/Cargo.lock"
git -C "$src" rev-parse HEAD > "$out/COMMIT"

echo "dsm-client $(cat "$out/COMMIT") built for: ${abis[*]}"
find "$out/jniLibs" -name '*.so' -exec ls -l {} \;
