#!/usr/bin/env bash
# Build CPython 3.12 extensions against the Android runtime used in the probe.
set -euo pipefail
work=${HERMES_CROSS_DIR:?Set HERMES_CROSS_DIR to the directory containing the source distributions and target-python}
ndk=${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}
target=aarch64-linux-android
toolchain="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin"
cc="$toolchain/${target}26-clang"
python_target="$work/target-python"
lib="$python_target/jniLibs/arm64-v8a"
out="$work/android-deps"
export PYO3_CONFIG_FILE="$work/pyo3-config-$1.txt"
cat > "$PYO3_CONFIG_FILE" <<CONFIG
implementation=CPython
version=3.12
shared=true
abi3=false
lib_name=python3.12
lib_dir=$lib
pointer_width=64
CONFIG
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$cc"
export CC_aarch64_linux_android="$cc" AR_aarch64_linux_android="$toolchain/llvm-ar"
# Panic strings, C __FILE__ and debug records can include the build machine's login.
# Map paths at compile time, including Cargo's registry and the canonical macOS temp path.
remap_c=()
remap_rust=()
for prefix in "$HOME" "${CARGO_HOME:-$HOME/.cargo}" "$ndk" "$work" "$(cd "$work" && pwd -P)"; do
    remap_c+=("-ffile-prefix-map=$prefix=/build")
    remap_rust+=("--remap-path-prefix=$prefix=/build")
done
export CARGO_ENCODED_RUSTFLAGS
CARGO_ENCODED_RUSTFLAGS=$(printf '%s\037' -L "native=$lib" -C link-arg=-Wl,-z,max-page-size=16384 "${remap_rust[@]}")
CARGO_ENCODED_RUSTFLAGS=${CARGO_ENCODED_RUSTFLAGS%$'\037'}
export CARGO_PROFILE_RELEASE_LTO=false CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16
build_rust() {
    local src=$1 manifest=$2 binary=$3 dest=$4
    (cd "$work/$src" && cargo build --manifest-path "$manifest" --target "$target" --lib --release --locked)
    install -m 444 "$work/$src/target/$target/release/$binary" "$out/$dest"
}
case "$1" in
    pydantic_core)
        mkdir -p "$out/pydantic_core"
        build_rust pydantic_core-2.46.4 Cargo.toml lib_pydantic_core.so pydantic_core/_pydantic_core.so
        ;;
    jiter)
        mkdir -p "$out/jiter"
        build_rust jiter-0.19.0 crates/jiter-python/Cargo.toml libjiter_python.so jiter/jiter.so
        ;;
    psutil)
        mkdir -p "$out/psutil"
        cd "$work/psutil-7.2.2"
        "$cc" "${remap_c[@]}" -shared -O2 -fPIC -DPSUTIL_LINUX=1 -DPSUTIL_POSIX=1 -DPSUTIL_SIZEOF_PID_T=4 -DPSUTIL_VERSION=722 \
            -I"$python_target/include/python3.12" psutil/_psutil_linux.c psutil/arch/{all,posix,linux}/*.c \
            -L"$lib" -lpython3.12 -lm -ldl -Wl,-z,max-page-size=16384 -o "$out/psutil/_psutil_linux.so"
        ;;
    cffi)
        mkdir -p "$work/build-libffi" "$out"
        cd "$work/build-libffi"
        CFLAGS="-O2 -g0 ${remap_c[*]}" CC="$cc" AR="$toolchain/llvm-ar" RANLIB="$toolchain/llvm-ranlib" \
            "$work/libffi-3.4.8/configure" --host="$target" --prefix="$work/ffi-android" --disable-shared --with-pic --disable-docs
        make -j4 install
        "$cc" "${remap_c[@]}" -shared -fPIC -O2 -DUSE__THREAD -DHAVE_SYNC_SYNCHRONIZE -DFFI_BUILDING=1 \
            -I"$python_target/include/python3.12" -I"$work/ffi-android/include" \
            "$work/cffi-2.1.1/src/c/_cffi_backend.c" "$work/ffi-android/lib/libffi.a" \
            -L"$lib" -lpython3.12 -ldl -lm -Wl,-z,max-page-size=16384 -o "$out/_cffi_backend.so"
        ;;
    cryptography)
        mkdir -p "$out/cryptography/hazmat/bindings"
        export OPENSSL_LIB_DIR="$lib" OPENSSL_INCLUDE_DIR="$python_target/include"
        export OPENSSL_LIBS="ssl_python:crypto_python" OPENSSL_STATIC=0
        mkdir -p "$python_target/lib/python3.12"
        export PYO3_CROSS_LIB_DIR="$python_target/lib/python3.12"
        export CFLAGS_aarch64_linux_android="-I$python_target/include/python3.12 ${remap_c[*]}"
        build_rust cryptography-50.0.0 src/rust/Cargo.toml libcryptography_rust.so cryptography/hazmat/bindings/_rust.so
        ;;
    *) exit 2 ;;
esac
