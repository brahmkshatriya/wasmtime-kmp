#!/usr/bin/env bash
set -euo pipefail

upper_ascii() {
    printf '%s' "$1" | tr '[:lower:]' '[:upper:]'
}

NATIVE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$NATIVE_DIR/../../.." && pwd)"
VERSION="${WASMTIME_VERSION:-51.0.0}"
DEPS="$NATIVE_DIR/.deps"

CORE_BRIDGE_SOURCES=(
    wasmtime_kmp_sha256.c
    wasmtime_kmp_cache.c
    wasmtime_kmp_epoch.c
    wasmtime_kmp_http.c
    wasmtime_kmp_host_imports.c
    wasmtime_kmp_runtime.c
    wasmtime_kmp_calls.c
    wasi_lite.c
)

JNI_BRIDGE_SOURCES=(
    wasmtime_kmp_jni_support.c
    wasmtime_kmp_jni.c
)

download_wasmtime() (
    set -e
    local triplet="$1"
    local headers_only="${2:-0}"
    local target="$DEPS/wasmtime-v${VERSION}-${triplet}-c-api"
    local archive="$DEPS/wasmtime-v${VERSION}-${triplet}-c-api.tar.xz"
    local url="https://github.com/bytecodealliance/wasmtime/releases/download/v${VERSION}/wasmtime-v${VERSION}-${triplet}-c-api.tar.xz"

    local need_lib=1
    if [[ "$headers_only" == "1" ]]; then
        need_lib=0
    elif [[ "${WASMTIME_USE_FULL:-0}" != "1" ]] && current_slim_archive "$triplet" >/dev/null 2>&1; then
        need_lib=0
    fi

    if [[ ! -f "$target/include/wasmtime.h" || ( "$need_lib" == "1" && ! -f "$target/lib/libwasmtime.a" ) ]]; then
        mkdir -p "$DEPS"
        local staging
        staging="$(mktemp -d "$DEPS/.wasmtime-c-api.XXXXXXXX")"
        trap 'rm -rf "$staging"' EXIT
        if [[ ! -f "$archive" ]]; then
            curl -fL --retry 3 --retry-delay 1 -o "$staging/${archive##*/}" "$url"
            mv -n "$staging/${archive##*/}" "$DEPS/"
        fi
        mkdir "$staging/${target##*/}"
        tar -xJf "$archive" -C "$staging/${target##*/}" --strip-components=1
        rm -rf "$target"
        mv "$staging/${target##*/}" "$target"
    fi
    if [[ ! -f "$target/include/wasmtime.h" || ( "$need_lib" == "1" && ! -f "$target/lib/libwasmtime.a" ) ]]; then
        echo "Incomplete Wasmtime $VERSION C API for $triplet: $target" >&2
        exit 1
    fi
    printf '%s\n' "$target"
)

current_slim_archive() {
    local directory="$DEPS/slim/$1/lib"
    [[ -f "$directory/libwasmtime.a" && -f "$directory/build.stamp" ]] &&
        [[ "$(cat "$directory/build.stamp")" == "wasmtime=${VERSION};"* ]] || return 1
    printf '%s\n' "$directory/libwasmtime.a"
}

select_wasmtime_archive() {
    local triplet="$1"
    local dep="$2"
    local slim
    if [[ "${WASMTIME_USE_FULL:-0}" != "1" ]] && slim="$(current_slim_archive "$triplet")"; then
        echo "Using slim Wasmtime archive: $slim" >&2
        printf '%s\n' "$slim"
    else
        echo "Using official full Wasmtime archive: $dep/lib/libwasmtime.a" >&2
        printf '%s\n' "$dep/lib/libwasmtime.a"
    fi
}

find_linux_arm64_tool() {
    local tool="$1"
    local override_var="WASMTIME_LINUX_ARM64_$(upper_ascii "$tool")"
    local override="${!override_var:-}"
    if [[ -n "$override" ]]; then
        [[ -x "$override" ]] || { echo "$override_var is not executable: $override" >&2; exit 1; }
        printf '%s\n' "$override"
        return
    fi
    case "$(uname -m)" in
        aarch64|arm64)
            command -v "$tool" >/dev/null 2>&1 || { echo "Native ARM64 tool not found: $tool" >&2; exit 1; }
            command -v "$tool"
            return
            ;;
    esac
    local path_tool="aarch64-unknown-linux-gnu-$tool"
    if command -v "$path_tool" >/dev/null 2>&1; then
        command -v "$path_tool"
        return
    fi
    local candidate
    for candidate in "$HOME"/.konan/dependencies/aarch64-unknown-linux-gnu-gcc-*/bin/"$path_tool"; do
        if [[ -x "$candidate" ]]; then
            printf '%s\n' "$candidate"
            return
        fi
    done
    echo "Linux ARM64 cross tool not found: $path_tool (set $override_var)" >&2
    exit 1
}

find_konan_dependency() {
    local pattern="$1"
    local konan_dir="${KONAN_DATA_DIR:-$HOME/.konan}"
    if is_windows_host && command -v cygpath >/dev/null 2>&1; then
        konan_dir="$(cygpath -u "$konan_dir")"
    fi
    local candidate
    for candidate in "$konan_dir"/dependencies/$pattern; do
        if [[ -d "$candidate" ]]; then printf '%s\n' "$candidate"; return; fi
    done
    echo "Kotlin/Native dependency not found: $pattern (under $konan_dir/dependencies)" >&2
    exit 1
}

is_windows_host() {
    case "$(uname -s)" in
        MINGW*|MSYS*|CYGWIN*) return 0 ;;
        *) return 1 ;;
    esac
}

find_windows_native_tool() {
    local tool="$1"
    local override_var="WASMTIME_WINDOWS_$(upper_ascii "$tool")"
    local override="${!override_var:-}"
    if [[ -n "$override" ]]; then
        [[ -x "$override" ]] || { echo "$override_var is not executable: $override" >&2; exit 1; }
        printf '%s\n' "$override"
        return
    fi
    if is_windows_host; then
        command -v "$tool" >/dev/null 2>&1 || { echo "Windows native tool not found: $tool" >&2; exit 1; }
        printf '%s\n' "$tool"
        return
    fi
    local bin="${WASMTIME_WINDOWS_TOOLCHAIN_BIN:-C:/msys64/mingw64/bin}"
    local candidate="$bin/$tool.exe"
    if [[ -x "$candidate" ]]; then
        printf '%s\n' "$candidate"
        return
    fi
    command -v "$tool" >/dev/null 2>&1 || { echo "Windows native tool not found: $tool" >&2; exit 1; }
    command -v "$tool"
}


find_python() {
    local candidate
    for candidate in python3 python; do
        if command -v "$candidate" >/dev/null 2>&1 && "$candidate" -c 'import sys' >/dev/null 2>&1; then
            command -v "$candidate"
            return
        fi
    done
    echo "Python 3 is required to pack the embedded wasmtime-kmp-worker payload" >&2
    exit 1
}

wait_pids() {
    local status=0
    local pid
    for pid in "$@"; do
        wait "$pid" || status=1
    done
    return "$status"
}

build_linux() {
    local triplet="$1"
    local konan_dir="$2"
    local cc="$3"
    local ar="$4"
    local dep
    dep="$(download_wasmtime "$triplet")"
    local archive
    archive="$(select_wasmtime_archive "$triplet" "$dep")"
    local out="$ROOT/lib/build/native/$konan_dir"
    mkdir -p "$out"

    local objects=()
    local pids=()
    local src obj
    for src in "${CORE_BRIDGE_SOURCES[@]}"; do
        obj="$out/${src%.c}.o"
        "$cc" -std=c11 -O2 -fPIC \
            -I"$dep/include" -I"$NATIVE_DIR" \
            -c "$NATIVE_DIR/$src" \
            -o "$obj" &
        pids+=($!)
        objects+=("$obj")
    done
    wait_pids "${pids[@]}"
    rm -f "$out/libwasmtime_kmp_bridge.a"
    "$ar" rcs "$out/libwasmtime_kmp_bridge.a" "${objects[@]}"
    cp "$archive" "$out/libwasmtime.a"
}

build_linux_x64() {
    build_linux x86_64-linux linuxX64 "$(command -v cc)" "$(command -v ar)"
}

build_linux_arm64() {
    build_linux aarch64-linux linuxArm64 \
        "$(find_linux_arm64_tool gcc)" "$(find_linux_arm64_tool ar)"
}

build_windows_x64() {
    local headers
    headers="$(download_wasmtime x86_64-linux 1)"
    local archive
    archive="$(current_slim_archive x86_64-windows-gnu)" || {
        echo "Windows compact Wasmtime $VERSION archive is missing; run build-slim-wasmtime.sh windows-x64" >&2
        exit 1
    }
    local out="$ROOT/lib/build/native/mingwX64"
    mkdir -p "$out"

    local cc ar
    local flags=(-std=c11 -O2 -D_WIN32_WINNT=0x0601 -I"$headers/include" -I"$NATIVE_DIR")
    local mingw="$(find_konan_dependency 'msys2-mingw-w64-x86_64-*')"
    if is_windows_host; then
        # Always compile against Kotlin/Native's bundled MinGW sysroot so the C bridge
        # matches the exact CRT/winpthreads ABI Kotlin/Native links against (avoiding
        # newer MSYS2 time64 symbols such as clock_gettime64, nanosleep64, stat64i32).
        export PATH="$mingw/bin:$PATH"
        cc="${WASMTIME_WINDOWS_GCC:-$mingw/bin/gcc.exe}"
        ar="${WASMTIME_WINDOWS_AR:-$mingw/bin/ar.exe}"
        [[ -x "$cc" ]] || { echo "Kotlin/Native MinGW gcc not found: $cc" >&2; exit 1; }
        [[ -x "$ar" ]] || { echo "Kotlin/Native MinGW ar not found: $ar" >&2; exit 1; }
    else
        local llvm="$(find_konan_dependency 'llvm-*-x86_64-linux-essentials-*')"
        cc="$llvm/bin/clang"
        ar="$llvm/bin/llvm-ar"
        flags=(
            --target=x86_64-w64-windows-gnu --sysroot="$mingw"
            -isystem "$mingw/x86_64-w64-mingw32/include"
            "${flags[@]}"
        )
    fi

    local objects=()
    local pids=()
    local src obj
    for src in "${CORE_BRIDGE_SOURCES[@]}" windows_compat.c; do
        obj="$out/${src%.c}.o"
        "$cc" "${flags[@]}" -c "$NATIVE_DIR/$src" -o "$obj" &
        pids+=($!)
        objects+=("$obj")
    done
    wait_pids "${pids[@]}"
    rm -f "$out/libwasmtime_kmp_bridge.a"
    "$ar" rcs "$out/libwasmtime_kmp_bridge.a" "${objects[@]}"
    cp "$archive" "$out/libwasmtime.a"
}

build_apple() {
    local archive_triplet="$1"
    local konan_dir="$2"
    local sdk="$3"
    local arch="$4"
    local force_pulley="${5:-0}"
    [[ "$(uname -s)" == "Darwin" ]] || { echo "$konan_dir native bridge requires macOS/Xcode" >&2; exit 1; }
    local headers_triplet="$archive_triplet"
    local headers_only=0
    if [[ "$archive_triplet" == aarch64-ios* ]]; then
        headers_triplet="aarch64-macos"
        headers_only=1
    fi
    local dep
    dep="$(download_wasmtime "$headers_triplet" "$headers_only")"
    local archive
    if [[ "${WASMTIME_USE_FULL:-0}" == "1" && "$archive_triplet" != aarch64-ios* ]]; then
        archive="$dep/lib/libwasmtime.a"
    else
        archive="$(current_slim_archive "$archive_triplet")" || {
            echo "Wasmtime $VERSION archive missing for $archive_triplet" >&2
            exit 1
        }
    fi
    local out="$ROOT/lib/build/native/$konan_dir"
    mkdir -p "$out"
    local sdk_path="$(xcrun --sdk "$sdk" --show-sdk-path)"
    local cc="$(xcrun --sdk "$sdk" -f clang)"
    local ar="$(xcrun -f ar)"
    local flags=(-std=c11 -O2 -fPIC -D_DARWIN_C_SOURCE -arch "$arch" -isysroot "$sdk_path" -I"$dep/include" -I"$NATIVE_DIR")
    if [[ "$sdk" == "iphonesimulator" ]]; then
        flags+=(-mios-simulator-version-min="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}")
    elif [[ "$sdk" == "iphoneos" ]]; then
        flags+=(-mios-version-min="${IPHONEOS_DEPLOYMENT_TARGET:-15.0}")
    fi
    [[ "$force_pulley" == "1" ]] && flags+=(-DWASMTIME_KMP_FORCE_PULLEY)
    local objects=()
    local pids=()
    local src obj
    for src in "${CORE_BRIDGE_SOURCES[@]}"; do
        obj="$out/${src%.c}.o"
        "$cc" "${flags[@]}" -c "$NATIVE_DIR/$src" -o "$obj" &
        pids+=($!)
        objects+=("$obj")
    done
    wait_pids "${pids[@]}"
    rm -f "$out/libwasmtime_kmp_bridge.a"
    "$ar" rcs "$out/libwasmtime_kmp_bridge.a" "${objects[@]}"
    cp "$archive" "$out/libwasmtime.a"
}

build_macos_x64() { build_apple x86_64-macos macosX64 macosx x86_64 0; }
build_macos_arm64() { build_apple aarch64-macos macosArm64 macosx arm64 0; }
build_ios_arm64() { build_apple aarch64-ios iosArm64 iphoneos arm64 1; }
build_ios_simulator_arm64() { build_apple aarch64-ios-sim iosSimulatorArm64 iphonesimulator arm64 1; }

build_android_abi() {
    local triplet="$1"
    local abi="$2"
    local compiler="$3"
    local dep
    dep="$(download_wasmtime "$triplet")"
    local archive
    archive="$(select_wasmtime_archive "$triplet" "$dep")"
    local ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/29.0.14206865}"
    local toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
    local cc="$toolchain/$compiler"
    local out="$ROOT/lib/build/generated/jniLibs/$abi"

    if [[ ! -x "$cc" ]]; then
        echo "Android NDK compiler not found: $cc" >&2
        exit 1
    fi

    mkdir -p "$out"
    local jni_sources=()
    local src
    for src in "${CORE_BRIDGE_SOURCES[@]}" "${JNI_BRIDGE_SOURCES[@]}"; do
        jni_sources+=("$NATIVE_DIR/$src")
    done
    "$cc" -std=c11 -Os -fPIC -shared -fvisibility=hidden \
        -ffunction-sections -fdata-sections \
        -fno-unwind-tables -fno-asynchronous-unwind-tables \
        -I"$dep/include" -I"$NATIVE_DIR" \
        "${jni_sources[@]}" "$archive" \
        -Wl,--exclude-libs,ALL -Wl,--version-script="$NATIVE_DIR/wasmtime_kmp_jni.map" \
        -Wl,-T,"$NATIVE_DIR/wasmtime_kmp_no_eh.lds" -Wl,--no-eh-frame-hdr \
        -Wl,--gc-sections -Wl,--icf=all -Wl,-z,max-page-size=16384 \
        -ldl -lm -llog \
        -o "$out/libwasmtime_kmp.so"
}

build_jvm_linux() {
    local triplet="$1"
    local out_name="$2"
    local cc="$3"
    local strip_tool="$4"
    shift 4
    local linker_flags=("$@")
    local dep
    dep="$(download_wasmtime "$triplet")"
    local archive
    archive="$(select_wasmtime_archive "$triplet" "$dep")"
    local out="$ROOT/lib/build/native/$out_name"
    local java_home="${JAVA_HOME:-}"

    if [[ -z "$java_home" ]]; then
        java_home="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
    fi
    if [[ ! -f "$java_home/include/jni.h" ]]; then
        echo "JNI headers not found under JAVA_HOME=$java_home" >&2
        exit 1
    fi

    mkdir -p "$out"
    local jni_sources=()
    local src
    for src in "${CORE_BRIDGE_SOURCES[@]}" "${JNI_BRIDGE_SOURCES[@]}"; do
        jni_sources+=("$NATIVE_DIR/$src")
    done
    "$cc" -std=c11 -Os -fPIC -shared -fvisibility=hidden \
        -ffunction-sections -fdata-sections \
        -fno-unwind-tables -fno-asynchronous-unwind-tables -DWASMTIME_KMP_JNI \
        -I"$dep/include" -I"$NATIVE_DIR" \
        -I"$java_home/include" -I"$java_home/include/linux" \
        "${jni_sources[@]}" "$archive" \
        -Wl,--exclude-libs,ALL -Wl,--version-script="$NATIVE_DIR/wasmtime_kmp_jni.map" \
        -Wl,-T,"$NATIVE_DIR/wasmtime_kmp_no_eh.lds" -Wl,--no-eh-frame-hdr \
        "${linker_flags[@]}" \
        -lpthread -ldl -lm \
        -o "$out/libwasmtime_kmp.so"

    if [[ "${WASMTIME_KEEP_SYMBOLS:-0}" != "1" && -x "$strip_tool" ]]; then
        "$strip_tool" --strip-unneeded "$out/libwasmtime_kmp.so"
    fi
}

build_jvm_linux_x64() {
    local cc="$(command -v cc)"
    local strip_tool="$(command -v strip || true)"
    local linker_flags=("-Wl,--gc-sections")
    if command -v clang >/dev/null 2>&1 && command -v ld.lld >/dev/null 2>&1; then
        cc="$(command -v clang)"
        linker_flags+=("-fuse-ld=lld" "-Wl,--icf=all")
    fi
    build_jvm_linux x86_64-linux jvmLinuxX64 "$cc" "$strip_tool" "${linker_flags[@]}"
}

build_jvm_linux_arm64() {
    build_jvm_linux aarch64-linux jvmLinuxArm64 \
        "$(find_linux_arm64_tool gcc)" "$(find_linux_arm64_tool strip)" \
        "-Wl,--gc-sections"
}

pack_and_archive_worker_host() {
    local worker_bin="$1"
    local ext="$2"
    local worker_out="$3"
    local cc="$4"
    local ar="$5"
    shift 5
    local host_cflags=("$@")

    local py
    py="$(find_python)"
    local payload_c="$worker_out/wasmtime_kmp_worker_payload.c"
    "$py" "$ROOT/scripts/pack-worker-payload.py" "$worker_bin" "$payload_c" --ext "$ext"

    local host_obj="$worker_out/wasmtime_kmp_worker_host.o"
    local payload_obj="$worker_out/wasmtime_kmp_worker_payload.o"
    "$cc" "${host_cflags[@]}" -Wall -Wextra -Werror -I"$NATIVE_DIR" \
        -c "$NATIVE_DIR/wasmtime_kmp_worker_host.c" -o "$host_obj" &
    local p1=$!
    "$cc" "${host_cflags[@]}" -c "$payload_c" -o "$payload_obj" &
    local p2=$!
    wait_pids "$p1" "$p2"

    rm -f "$worker_out/libwasmtime_kmp_worker_host.a"
    "$ar" rcs "$worker_out/libwasmtime_kmp_worker_host.a" "$host_obj" "$payload_obj"
}

build_worker_linux() {
    local konan_dir="$1"
    local bridge_fn="$2"
    local cc="$3"
    local ar="$4"

    local lib_out="$ROOT/lib/build/native/$konan_dir"
    if [[ ! -f "$lib_out/libwasmtime_kmp_bridge.a" || ! -f "$lib_out/libwasmtime.a" ]]; then
        "$bridge_fn"
    fi
    local worker_out="$ROOT/lib/worker/build/native/$konan_dir"
    mkdir -p "$worker_out"
    local worker_bin="$worker_out/wasmtime-kmp-worker"
    "$cc" -std=c11 -O2 -Wall -Wextra -Werror -s \
        -ffunction-sections -fdata-sections -Wl,--gc-sections \
        -I"$NATIVE_DIR" \
        "$NATIVE_DIR/wasmtime_kmp_worker.c" \
        "$lib_out/libwasmtime_kmp_bridge.a" \
        "$lib_out/libwasmtime.a" \
        -lpthread -ldl -lm \
        -o "$worker_bin"
    pack_and_archive_worker_host "$worker_bin" "" "$worker_out" "$cc" "$ar" -std=c11 -O2 -fPIC
}

build_worker_linux_x64() {
    build_worker_linux linuxX64 build_linux_x64 "$(command -v cc)" "$(command -v ar)"
}

build_worker_linux_arm64() {
    build_worker_linux linuxArm64 build_linux_arm64 \
        "$(find_linux_arm64_tool gcc)" "$(find_linux_arm64_tool ar)"
}

build_worker_macos_arm64() {
    [[ "$(uname -s)" == "Darwin" ]] || { echo "macosArm64 worker requires macOS/Xcode" >&2; exit 1; }
    local lib_out="$ROOT/lib/build/native/macosArm64"
    if [[ ! -f "$lib_out/libwasmtime_kmp_bridge.a" || ! -f "$lib_out/libwasmtime.a" ]]; then
        build_macos_arm64
    fi
    local worker_out="$ROOT/lib/worker/build/native/macosArm64"
    mkdir -p "$worker_out"
    local sdk_path="$(xcrun --sdk macosx --show-sdk-path)"
    local cc="$(xcrun --sdk macosx -f clang)"
    local ar="$(xcrun -f ar)"
    local strip_tool="$(xcrun -f strip)"
    local worker_bin="$worker_out/wasmtime-kmp-worker"
    "$cc" -std=c11 -O2 -Wall -Wextra -Werror -D_DARWIN_C_SOURCE \
        -arch arm64 -isysroot "$sdk_path" \
        -Wl,-dead_strip \
        -I"$NATIVE_DIR" \
        "$NATIVE_DIR/wasmtime_kmp_worker.c" \
        "$lib_out/libwasmtime_kmp_bridge.a" \
        "$lib_out/libwasmtime.a" \
        -framework CoreFoundation \
        -o "$worker_bin"
    "$strip_tool" -x "$worker_bin"
    pack_and_archive_worker_host "$worker_bin" "" "$worker_out" "$cc" "$ar" \
        -std=c11 -O2 -fPIC -D_DARWIN_C_SOURCE -arch arm64 -isysroot "$sdk_path"
}

build_worker_windows_x64() {
    local lib_out="$ROOT/lib/build/native/mingwX64"
    if [[ ! -f "$lib_out/libwasmtime_kmp_bridge.a" || ! -f "$lib_out/libwasmtime.a" ]]; then
        build_windows_x64
    fi
    local worker_out="$ROOT/lib/worker/build/native/mingwX64"
    mkdir -p "$worker_out"

    local cc ar
    local host_cflags=(-std=c11 -O2 -D_WIN32_WINNT=0x0601)
    local mingw="$(find_konan_dependency 'msys2-mingw-w64-x86_64-*')"
    if is_windows_host; then
        export PATH="$mingw/bin:$PATH"
        cc="${WASMTIME_WINDOWS_GCC:-$mingw/bin/gcc.exe}"
        ar="${WASMTIME_WINDOWS_AR:-$mingw/bin/ar.exe}"
        [[ -x "$cc" ]] || { echo "Kotlin/Native MinGW gcc not found: $cc" >&2; exit 1; }
        [[ -x "$ar" ]] || { echo "Kotlin/Native MinGW ar not found: $ar" >&2; exit 1; }
    else
        local llvm="$(find_konan_dependency 'llvm-*-x86_64-linux-essentials-*')"
        cc="$llvm/bin/clang"
        ar="$llvm/bin/llvm-ar"
        host_cflags=(
            --target=x86_64-w64-windows-gnu --sysroot="$mingw"
            -isystem "$mingw/x86_64-w64-mingw32/include"
            "${host_cflags[@]}"
        )
    fi

    local worker_bin="$worker_out/wasmtime-kmp-worker.exe"
    "$cc" "${host_cflags[@]}" -Wall -Wextra -Werror -s \
        -ffunction-sections -fdata-sections -Wl,--gc-sections \
        -I"$NATIVE_DIR" \
        "$NATIVE_DIR/wasmtime_kmp_worker.c" \
        "$lib_out/libwasmtime_kmp_bridge.a" \
        "$lib_out/libwasmtime.a" \
        -static-libgcc -Wl,-Bstatic -lpthread -Wl,-Bdynamic \
        -lws2_32 -lbcrypt -luserenv -lntdll -ladvapi32 -lshell32 -lole32 \
        -o "$worker_bin"
    pack_and_archive_worker_host "$worker_bin" ".exe" "$worker_out" "$cc" "$ar" "${host_cflags[@]}"
}

case "${1:-}" in
    linux-x64)
        build_linux_x64
        ;;
    linux-arm64)
        build_linux_arm64
        ;;
    windows-x64)
        build_windows_x64
        ;;
    macos-x64)
        build_macos_x64
        ;;
    macos-arm64)
        build_macos_arm64
        ;;
    ios-arm64)
        build_ios_arm64
        ;;
    ios-simulator-arm64)
        build_ios_simulator_arm64
        ;;
    android-arm64)
        build_android_abi aarch64-android arm64-v8a aarch64-linux-android24-clang
        ;;
    android-x86_64)
        build_android_abi x86_64-android x86_64 x86_64-linux-android24-clang
        ;;
    android-all)
        "$0" android-arm64
        "$0" android-x86_64
        ;;
    jvm-linux-x64)
        build_jvm_linux_x64
        ;;
    jvm-linux-arm64)
        build_jvm_linux_arm64
        ;;
    jvm-linux-all)
        build_jvm_linux_x64
        build_jvm_linux_arm64
        ;;
    worker-linux-x64)
        build_worker_linux_x64
        ;;
    worker-linux-arm64)
        build_worker_linux_arm64
        ;;
    worker-macos-arm64)
        build_worker_macos_arm64
        ;;
    worker-windows-x64)
        build_worker_windows_x64
        ;;
    *)
        echo "usage: $0 {linux-x64|linux-arm64|windows-x64|macos-x64|macos-arm64|ios-arm64|ios-simulator-arm64|android-arm64|android-x86_64|android-all|jvm-linux-x64|jvm-linux-arm64|jvm-linux-all|worker-linux-x64|worker-linux-arm64|worker-macos-arm64|worker-windows-x64}" >&2
        exit 2
        ;;
esac
