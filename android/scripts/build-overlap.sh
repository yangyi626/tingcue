#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
set -eu
cd "$(dirname "$0")/../.."
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
ndk=${ANDROID_NDK_HOME:-"$sdk/ndk/27.3.13750724"}
case "$(uname -s)" in
    Darwin) host=darwin-x86_64 ;;
    Linux) host=linux-x86_64 ;;
    *) echo 'Use a macOS or Linux Android NDK build host' >&2; exit 1 ;;
esac
cc="$ndk/toolchains/llvm/prebuilt/$host/bin/aarch64-linux-android26-clang"
if ! test -x "$cc"; then
    echo 'Set ANDROID_NDK_HOME to the NDK root or install NDK 27.3.13750724 under ANDROID_HOME.' >&2
    exit 1
fi
overlap=backend/.runtime/overlap
scratch=$(mktemp -d "$overlap/build.XXXXXX")
trap 'rm -f "$scratch/libonnxruntime.so" "$scratch/libtingcue_overlap.so"; rmdir "$scratch"' EXIT
unzip -p android/app/libs/sherpa-onnx-2.0.3.aar jni/arm64-v8a/libonnxruntime.so > "$scratch/libonnxruntime.so"
"$cc" -O2 -std=c11 -Wall -Wextra -Werror -fvisibility=hidden -shared -fPIC \
    -Wl,-z,max-page-size=16384,-z,defs,-soname,libtingcue_overlap.so \
    -I"$overlap" android/app/src/main/cpp/overlap.c -L"$scratch" -lonnxruntime \
    -o "$scratch/libtingcue_overlap.so"
mv "$scratch/libtingcue_overlap.so" "$overlap/jni/arm64-v8a/libtingcue_overlap.so"
