#!/usr/bin/env bash
# 交叉编译 llama.cpp 与憨包 JNI 桥（libhanbao_llm.so），装进 app 的 jniLibs。
#
# 前置：
#   本机 NDK 27.2.12479018（路径与 app/build.gradle.kts 的 ndkVersion 一致）
#   系统 cmake（>= 3.22）+ ninja
#   llama.cpp 源码检出到任意目录（不入库，体积太大）：
#     git clone --depth 1 https://github.com/ggml-org/llama.cpp.git llama.cpp
#
# 用法：
#   bash android-llm/build.sh [llama.cpp 目录]
#   或先 export LLAMA_SRC=<llama.cpp 目录>
#
# 产出（app/src/main/jniLibs/<abi>/）：
#   libhanbao_llm.so   JNI 封装
#   libllama*.so       llama / common 运行时
#   libggml*.so        ggml 基础库与各指令集 CPU 变体（运行时按目录动态加载）
#   libomp.so          OpenMP 运行时（arm64 开了 GGML_OPENMP，取自 NDK clang 运行时目录）
#
# 拷完会做一次依赖自检：非系统库的 NEEDED 必须都能在同目录找到，缺库直接报错，
# 避免打出的 APK 到真机才因 dlopen 失败闪退。
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
JNI_LIBS="$ROOT/app/src/main/jniLibs"

LLAMA_SRC="${1:-${LLAMA_SRC:-$HERE/llama.cpp}}"
if [ ! -f "$LLAMA_SRC/CMakeLists.txt" ]; then
    echo "找不到 llama.cpp 源码：$LLAMA_SRC" >&2
    echo "用法：bash android-llm/build.sh [llama.cpp 目录]" >&2
    exit 1
fi
LLAMA_SRC="$(cd "$LLAMA_SRC" && pwd)"

NDK_VERSION="27.2.12479018"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
    if [ -z "$SDK" ] && [ -f "$ROOT/local.properties" ]; then
        SDK="$(grep '^sdk.dir=' "$ROOT/local.properties" | cut -d= -f2- | sed 's|\\\\|\\|g; s|\\:|:|g')"
    fi
    if [ -n "$SDK" ] && command -v cygpath >/dev/null 2>&1; then
        SDK="$(cygpath -u "$SDK")"
    fi
    export ANDROID_NDK_HOME="$SDK/ndk/$NDK_VERSION"
fi
if [ ! -d "$ANDROID_NDK_HOME" ]; then
    echo "找不到 NDK：$ANDROID_NDK_HOME" >&2
    exit 1
fi

CMAKE_BIN="${CMAKE_BIN:-cmake}"
NINJA_BIN="${NINJA_BIN:-$(command -v ninja || true)}"
JOBS="${JOBS:-$(nproc)}"

# NDK 自带的 llvm-strip：Release 产物默认带完整符号表（单库能差十倍体积），拷完统一去符号
STRIP_BIN="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -maxdepth 3 -name 'llvm-strip*' -type f 2>/dev/null | head -1 || true)"
# 依赖自检与 libomp 探测都用 llvm-readelf
READELF_BIN="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -maxdepth 3 -name 'llvm-readelf*' -type f 2>/dev/null | head -1 || true)"

for abi in arm64-v8a x86_64; do
    build_dir="$HERE/build-$abi"
    echo "==> building $abi"
    rm -rf "$build_dir"
    "$CMAKE_BIN" -S "$HERE" -B "$build_dir" -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$abi" \
        -DANDROID_PLATFORM=android-26 \
        -DCMAKE_BUILD_TYPE=Release \
        -DLLAMA_SRC="$LLAMA_SRC" \
        ${NINJA_BIN:+-DCMAKE_MAKE_PROGRAM="$NINJA_BIN"}
    "$CMAKE_BIN" --build "$build_dir" --target hanbao_llm -j "$JOBS"

    mkdir -p "$JNI_LIBS/$abi"
    # 先清旧的原生库，避免换了 llama.cpp 版本后留下上一版的变体文件
    rm -f "$JNI_LIBS/$abi"/libhanbao_llm.so "$JNI_LIBS/$abi"/libllama*.so "$JNI_LIBS/$abi"/libggml*.so "$JNI_LIBS/$abi"/libomp.so
    find "$build_dir" -maxdepth 2 -name '*.so' -type f -exec cp {} "$JNI_LIBS/$abi/" \;
    if [ -n "$STRIP_BIN" ]; then
        for f in "$JNI_LIBS/$abi"/libhanbao_llm.so "$JNI_LIBS/$abi"/libllama*.so "$JNI_LIBS/$abi"/libggml*.so; do
            [ -f "$f" ] && "$STRIP_BIN" --strip-unneeded "$f"
        done
    fi
    # OpenMP 运行时：arm64 开了 GGML_OPENMP，libggml-base.so 与 CPU 变体都依赖 libomp.so，
    # 但链接的是 NDK clang 运行时目录里的那份，不在 build 目录里，得从 NDK 单独拷过来
    if [ -n "$READELF_BIN" ] && [ -n "$(ls "$JNI_LIBS/$abi"/libggml*.so 2>/dev/null)" ] \
        && "$READELF_BIN" -d "$JNI_LIBS/$abi"/libggml*.so 2>/dev/null | grep -q 'libomp\.so'; then
        case "$abi" in
            arm64-v8a) omp_triple=aarch64 ;;
            x86_64) omp_triple=x86_64 ;;
            *) omp_triple='' ;;
        esac
        omp_src="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path "*/lib/clang/*/lib/linux/$omp_triple/libomp.so" -type f 2>/dev/null | head -1 || true)"
        if [ -z "$omp_src" ]; then
            echo "找不到 $abi 的 libomp.so（需要 NDK 里的 OpenMP 运行时）" >&2
            exit 1
        fi
        cp "$omp_src" "$JNI_LIBS/$abi/libomp.so"
        [ -n "$STRIP_BIN" ] && "$STRIP_BIN" --strip-unneeded "$JNI_LIBS/$abi/libomp.so"
    fi
    # x86_64 只在模拟器与 CI 打包验证用，只留基线、AVX2 与较新的通用变体，省仓库体积
    if [ "$abi" = "x86_64" ]; then
        for f in "$JNI_LIBS/$abi"/libggml-cpu-*.so; do
            case "$(basename "$f")" in
                libggml-cpu-x64.so|libggml-cpu-haswell.so|libggml-cpu-alderlake.so) ;;
                *) rm -f "$f" ;;
            esac
        done
    fi
    # 依赖自检：除 Android 系统库外，所有 NEEDED 必须能在本目录找到
    if [ -n "$READELF_BIN" ]; then
        missing=''
        for f in "$JNI_LIBS/$abi"/*.so; do
            [ -f "$f" ] || continue
            while IFS= read -r dep; do
                [ -z "$dep" ] && continue
                case "$dep" in
                    libc.so | libm.so | libdl.so | liblog.so | libandroid.so | libz.so | libnativewindow.so | libc++_shared.so) continue ;;
                esac
                [ -f "$JNI_LIBS/$abi/$dep" ] || missing="$missing $dep(被 $(basename "$f") 依赖)"
            done <<EOF
$("$READELF_BIN" -d "$f" 2>/dev/null | sed -n 's/.*(NEEDED).*Shared library: \[\(.*\)\]/\1/p')
EOF
        done
        if [ -n "$missing" ]; then
            echo "缺少依赖库：$missing" >&2
            exit 1
        fi
    fi
    echo "    -> $JNI_LIBS/$abi/"
    ls -1 "$JNI_LIBS/$abi" | grep -E '^lib(hanbao|llama|ggml|omp)' | sed 's/^/       /'
done

echo "==> done"
