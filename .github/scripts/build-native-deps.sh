#!/usr/bin/env bash
# Prepares the native dependencies of the OCR core in third_party/ (cached by CI):
#   third_party/zxing-cpp/                          zxing-cpp source (built with the app)
#   third_party/mnn/android-arm64-v8a/{include,lib}  MNN static library for the phone
#   third_party/mnn/host/{include,lib}               MNN for the host test tools (with --host)
#
#   .github/scripts/build-native-deps.sh [--android] [--host]     (default: --android)
#
# MNN is linked statically into libocrcore.so: CPU only, ARMv8.2 fp16 kernels on, everything not
# needed for two CNNs off (no converter, tools, KleidiAI downloads, SME2 - the Snapdragon 8 Gen 2
# has none). The NDK is the one app/build.gradle.kts names (ndkVersion), installed with sdkmanager if missing.
set -euo pipefail
cd "$(dirname "$0")/../.."

MNN_TAG=3.6.1
ZXING_TAG=v3.2.0
OUT=third_party

want_android=0
want_host=0
for a in "$@"; do
  case "$a" in
    --android) want_android=1 ;;
    --host) want_host=1 ;;
    *) echo "unknown option $a" >&2; exit 2 ;;
  esac
done
[ $# -eq 0 ] && want_android=1

mkdir -p "$OUT"
clone() { # url tag dir
  [ -d "$3/.git" ] && return 0
  git clone --quiet --depth 1 --branch "$2" "$1" "$3"
}
clone https://github.com/zxing-cpp/zxing-cpp "$ZXING_TAG" "$OUT/zxing-cpp"

GEN=()
command -v ninja >/dev/null && GEN=(-G Ninja)
JOBS=$(nproc 2>/dev/null || echo 4)

COMMON=(
  -DCMAKE_BUILD_TYPE=Release
  -DMNN_BUILD_SHARED_LIBS=OFF -DMNN_SEP_BUILD=OFF
  -DMNN_BUILD_TOOLS=OFF -DMNN_BUILD_CONVERTER=OFF -DMNN_BUILD_TEST=OFF -DMNN_BUILD_BENCHMARK=OFF -DMNN_BUILD_DEMO=OFF
  -DMNN_BUILD_PROTOBUFFER=OFF -DMNN_KLEIDIAI=OFF -DMNN_SME2=OFF
  -DMNN_OPENCL=OFF -DMNN_VULKAN=OFF -DMNN_LOW_MEMORY=OFF
)

build_mnn() { # name, stamp, extra cmake args...
  local name=$1 stamp=$2; shift 2
  local dest="$OUT/mnn/$name"
  if [ -f "$dest/lib/libMNN.a" ] && [ "$(cat "$dest/.tag" 2>/dev/null)" = "$stamp" ]; then
    echo "MNN $MNN_TAG ($name): cached"
    return 0
  fi
  clone https://github.com/alibaba/MNN "$MNN_TAG" "$OUT/mnn-src"
  local b="$OUT/mnn-build-$name"
  rm -rf "$b" "$dest"
  cmake -S "$OUT/mnn-src" -B "$b" "${GEN[@]}" "${COMMON[@]}" "$@" >"$b.log" 2>&1 || { tail -50 "$b.log"; exit 1; }
  cmake --build "$b" --target MNN -j"$JOBS" >>"$b.log" 2>&1 || { tail -80 "$b.log"; exit 1; }
  mkdir -p "$dest/lib"
  cp -r "$OUT/mnn-src/include" "$dest/"
  cp "$b/libMNN.a" "$dest/lib/"
  echo "$stamp" > "$dest/.tag"
  rm -rf "$b" "$b.log"
  ls -l "$dest/lib"
}

if [ $want_android -eq 1 ]; then
  # the NDK the app is built with (android.ndkVersion): MNN must come from the same one
  NDK_VER=$(sed -n 's/^ *ndkVersion *= *"\([0-9.]*\)".*/\1/p' app/build.gradle.kts | head -1)
  [ -n "$NDK_VER" ] || { echo "::error title=NDK::no ndkVersion in app/build.gradle.kts" >&2; exit 1; }
  SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  NDK="$SDK/ndk/$NDK_VER"
  if [ ! -f "$NDK/build/cmake/android.toolchain.cmake" ] && [ -n "$SDK" ]; then
    SDKMANAGER=$(command -v sdkmanager || ls "$SDK"/cmdline-tools/*/bin/sdkmanager 2>/dev/null | head -1)
    # (yes dies of SIGPIPE when sdkmanager is done: not a failure)
    if [ -n "$SDKMANAGER" ]; then { yes 2>/dev/null || true; } | "$SDKMANAGER" --install "ndk;$NDK_VER" | tail -5; fi
  fi
  [ -f "$NDK/build/cmake/android.toolchain.cmake" ] || { echo "::error title=NDK::no Android NDK found" >&2; exit 1; }
  NDK_REV=$(grep -m1 Pkg.Revision "$NDK/source.properties" | cut -d= -f2 | tr -d ' ')
  echo "NDK: $NDK ($NDK_REV)"
  # rebuilt when MNN or the NDK changes
  build_mnn android-arm64-v8a "$MNN_TAG/ndk-$NDK_REV" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 -DANDROID_STL=c++_static \
    -DMNN_ARM82=ON -DMNN_USE_LOGCAT=ON
  # Gradle builds the app's native code with the same NDK
fi
if [ $want_host -eq 1 ]; then
  build_mnn host "$MNN_TAG/$(c++ -dumpfullversion 2>/dev/null || echo cc)" -DMNN_USE_LOGCAT=OFF -DMNN_AVX512=OFF
fi
