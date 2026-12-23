#!/bin/sh
# Puts the GPU engine for Turbo (ONNX Runtime's WebGPU plugin, built by webgpu-ep-android.yml) where Gradle
# packs it into the APK. An APK without it works, but Turbo can't use the GPU there.
#   sh android/webgpu_ep.sh [arm64-v8a|x86_64]
set -e
ABI="${1:-arm64-v8a}"
case "$ABI" in
  arm64-v8a) SHA=08d158bfbe910660290a6015078de44f436f359556ba6d8da8fe938314740275 ;;
  x86_64) SHA=d7990ff245fe934900e549702946ee658a2681c06b560bb747b3ccf812c10a66 ;;
  *) echo "unknown ABI $ABI"; exit 1 ;;
esac
DIR="$(dirname "$0")/app/src/main/jniLibs/$ABI"
mkdir -p "$DIR"
OUT="$DIR/libonnxruntime_providers_webgpu.so"
curl -fsSL -o "$OUT" "https://github.com/israel0548502744-blip/clayra/releases/download/webgpu-ep-android-1.29.0/libonnxruntime_providers_webgpu_$ABI.so"
echo "$SHA  $OUT" | sha256sum -c -
