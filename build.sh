#!/bin/sh
# AiCompanion/build.sh —— 一键构建与打包（本地多版本 APK）。
#
# 用法（在本目录跑，Git Bash / MSYS2 / Linux / macOS 均可）：
#   sh build.sh                  默认：三种 APK 全打（全插件 / 无 LLM / 无 ONNX）
#   sh build.sh --partial        只打精简包（不带 language-boost，默认不打）
#   sh build.sh --all-plugin     只打全插件包
#   sh build.sh --no-llm         只打全插件 · 无本机大模型包（不带 llama.cpp 原生库）
#   sh build.sh --no-onnx        只打全插件 · 无 onnx 包（不含 onnx 语音与 llama.cpp 原生库）
#   sh build.sh --gate           构建前先跑 CI 门禁（tools/ci_gate.py）
#   sh build.sh --skip-android   只构建 CLI（跳过插件与 Gradle）
#   sh build.sh --skip-cli       只构建 Android APK（跳过 Rust CLI）
#   sh build.sh --online         cargo 不加 --offline（需要联网拉 crate 时用）
#   sh build.sh --help
#
# APK 口径（产物落在 dist/）：
#   Hanbao-<version>-all-plugin.apk              全插件包（默认，9 个内置插件）
#   Hanbao-<version>-all-plugin-no-llm.apk       全插件包 · 无本机大模型（默认，去掉 llama.cpp / ggml / OpenMP 原生库）
#   Hanbao-<version>-all-plugin-no-onnx.apk      全插件包 · 无 onnx（默认，再去掉 sherpa-onnx / onnxruntime，也不带本机大模型）
#   Hanbao-<version>.apk                         精简包（仅 --partial，8 个内置插件，不含语言增强包）
# 两类裁剪包代码照编，对应功能卡片在运行时按原生库是否可加载自动隐藏并降级。
#
# 语音识别优先本地 SenseVoice（模型按需下载到应用私有目录），未下载时回退角色耳朵选定的在线服务商；权重不打包进 APK。
#
# 阶段（开始前先检测 JDK / Python / cargo / node，自动纠正指向 bin 的 JAVA_HOME）：
#   1. 插件：用 luac54 把 plugins/ 入口编译成 Lua 5.4 字节码，落到 app/src/main/assets/plugins/；
#      精简包打 8 个内置插件（不含 language-boost），全插件包再额外带上语言增强包。
#   2. Android：按口径分别 ./gradlew :app:assembleRelease，复制到 dist/。
#   3. CLI：python tools/build_cli.py --release（先生成管理台 JS/CSS，再 cargo build --release）。
#   4. 汇总到 dist/，并生成 SHA256SUMS.txt 与整包 zip（含本次产出的全部 APK）。
#
# 可选工具：node >= 22.13（或全局 tsc，构建管理台 JS）；luac54 缺失时自动尝试从 android-lua 构建。

set -eu

root=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd) || exit 2
cd "$root" || exit 2

# 启用仓库自带的提交钩子（.githooks/commit-msg）；非 git 目录里静默跳过。
git config core.hooksPath .githooks 2>/dev/null || true

run_gate=0
skip_android=0
skip_cli=0
online=0
all_plugin=0
partial_only=0
no_llm=0
no_onnx=0
while [ "$#" -gt 0 ]; do
    case "$1" in
    --gate) run_gate=1 ;;
    --all-plugin) all_plugin=1 ;;
    --partial) partial_only=1 ;;
    --no-llm) no_llm=1 ;;
    --no-onnx) no_onnx=1 ;;
    --skip-android) skip_android=1 ;;
    --skip-cli) skip_cli=1 ;;
    --online) online=1 ;;
    -h | --help)
        awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"
        exit 0
        ;;
    *)
        echo "未知参数：$1（用 --help 看用法）" >&2
        exit 2
        ;;
    esac
    shift
done

have() { command -v "$1" >/dev/null 2>&1; }

# ---- 平台与架构（产物名统一拼写：win64 / linux / macos + amd64 / arm64） ----
case "$(uname -s 2>/dev/null)" in
MINGW* | MSYS* | CYGWIN* | Windows_NT) os=win64 ;;
Darwin) os=macos ;;
Linux) os=linux ;;
*) os=$(uname -s 2>/dev/null | tr 'A-Z' 'a-z') ;;
esac
case "$(uname -m 2>/dev/null)" in
x86_64 | amd64 | AMD64) arch=amd64 ;;
aarch64 | arm64 | ARM64) arch=arm64 ;;
i?86) arch=x86 ;;
*) arch=$(uname -m 2>/dev/null) ;;
esac
[ -n "${os:-}" ] || os=unknown
[ -n "${arch:-}" ] || arch=unknown
exe=''
[ "$os" = win64 ] && exe='.exe'

dist="$root/dist"
mkdir -p "$dist"
# 只清理本脚本管理的旧产物，避免误删用户放在 dist/ 里的其它文件。
rm -f "$dist"/Hanbao-*.apk "$dist"/Hanbao-*-bundle-*.zip "$dist"/Companion-*.apk "$dist"/Companion-*-bundle-*.zip "$dist"/AiCompanion-*.apk "$dist"/AiCompanion-*-bundle-*.zip "$dist"/hanbao-cli-* "$dist"/SHA256SUMS.txt

# ---- Python：Windows 商店的 python3 可能只是占位存根，需实际执行一次 ----
py=''
for candidate in python3 python py; do
    if have "$candidate" && "$candidate" -c 'pass' >/dev/null 2>&1; then
        py=$candidate
        break
    fi
done
if [ -z "$py" ]; then
    echo "未找到可用 Python：装 Python 3 后重试" >&2
    exit 2
fi

# ---- 从 app/build.gradle.kts 读取版本 ----
version=$("$py" - "$root/app/build.gradle.kts" <<'PY'
import re, sys
text = open(sys.argv[1], encoding='utf-8').read()
m = re.search(r'versionName\s*=\s*"([^"]+)"', text)
if not m:
    raise SystemExit('app/build.gradle.kts 缺少 versionName')
print(m.group(1))
PY
)

# ---- 本次要构建的 APK 口径 ----
# 三种全插件口径各自独立：命令行点了哪个就只打哪个，一个都不点就三种全打
# （精简包不带 language-boost，只有显式 --partial 才构建）。
build_partial=0
build_all=1
build_no_llm=1
build_no_onnx=1
if [ "$all_plugin" -eq 1 ] || [ "$partial_only" -eq 1 ] || [ "$no_llm" -eq 1 ] || [ "$no_onnx" -eq 1 ]; then
    build_partial=0
    build_all=0
    build_no_llm=0
    build_no_onnx=0
    if [ "$partial_only" -eq 1 ]; then build_partial=1; fi
    if [ "$all_plugin" -eq 1 ]; then build_all=1; fi
    if [ "$no_llm" -eq 1 ]; then build_no_llm=1; fi
    if [ "$no_onnx" -eq 1 ]; then build_no_onnx=1; fi
fi
# 整包 zip 与 SHA256 清单的后缀：只打一种裁开口径时带上对应后缀，打多种用通用名
bundle_suffix=''
variant_count=$((build_partial + build_all + build_no_llm + build_no_onnx))
if [ "$variant_count" -eq 1 ]; then
    if [ "$build_all" -eq 1 ]; then bundle_suffix='-all-plugin'; fi
    if [ "$build_no_llm" -eq 1 ]; then bundle_suffix='-all-plugin-no-llm'; fi
    if [ "$build_no_onnx" -eq 1 ]; then bundle_suffix='-all-plugin-no-onnx'; fi
fi

cleanup() {
    if [ "$skip_android" -eq 0 ]; then
        "$py" tools/build_plugins.py release >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT

echo "版本：$version  平台：$os-$arch  口径：partial=$build_partial all-plugin=$build_all no-llm=$build_no_llm no-onnx=$build_no_onnx"

# ---- JDK：自动纠正指到 bin 的 JAVA_HOME，否则 Gradle 报 invalid directory ----
java_exe=java
[ "$os" = win64 ] && java_exe=java.exe
if [ -n "${JAVA_HOME:-}" ]; then
    if [ -x "$JAVA_HOME/bin/$java_exe" ]; then
        :
    elif [ -x "$JAVA_HOME/../bin/$java_exe" ]; then
        JAVA_HOME=$(CDPATH= cd -- "$JAVA_HOME/.." && pwd)
    else
        echo "JAVA_HOME 无效：$JAVA_HOME（应指向 JDK 根目录，不是 bin）" >&2
        exit 2
    fi
elif have "$java_exe"; then
    java_bin=$(command -v "$java_exe")
    JAVA_HOME=$(CDPATH= cd -- "$(dirname "$java_bin")/.." && pwd)
elif [ "$os" = win64 ]; then
    for base in "/c/Program Files/Java" "/c/Program Files/Android/Android Studio/jbr" "/c/Program Files/Eclipse Adoptium"; do
        if [ -x "$base/bin/$java_exe" ]; then
            JAVA_HOME=$base
            break
        fi
        for jdk in "$base"/jdk-*; do
            if [ -x "$jdk/bin/$java_exe" ]; then
                JAVA_HOME=$jdk
                break 2
            fi
        done
    done
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/$java_exe" ]; then
    if [ "$skip_android" -eq 0 ]; then
        echo "未找到可用 JDK：设置 JAVA_HOME 为 JDK 根目录" >&2
        exit 2
    fi
else
    export JAVA_HOME
fi

# ---- 可选 CI 门禁 ----
if [ "$run_gate" -eq 1 ]; then
    echo "== 0/4 CI 门禁 =="
    if [ "$online" -eq 1 ]; then
        "$py" tools/ci_gate.py --online
    else
        "$py" tools/ci_gate.py
    fi
fi

# ---- 提示词同步：仓库根 prompt/ -> Android 与 CLI 两端 ----
echo "== 同步提示词 =="
"$py" tools/sync_prompts.py

# ---- 1/4 插件字节码（随 APK 打包） ----
if [ "$skip_android" -eq 0 ]; then
    echo "== 1/4 构建插件 =="
    luac="$root/android-lua/target/release/luac54$exe"
    if [ ! -f "$luac" ]; then
        echo "未找到 luac54，尝试从 android-lua 构建……"
        (cd android-lua && cargo build --release --bin luac54)
    fi
else
    echo "== 1/4 跳过插件（--skip-android）=="
fi

# ---- 2/4 Android release APK（按口径分别打包） ----
apk_out=''
if [ "$skip_android" -eq 0 ]; then
    echo "== 2/4 构建 Android release APK =="
    gradle=./gradlew
    [ -x "$gradle" ] || gradle=gradlew.bat
    apk_src="$root/app/build/outputs/apk/release/app-release.apk"

    build_apk() {
        label=$1
        out_name=$2
        scope=$3
        shift 3
        echo "-- 构建 $label --"
        # 额外参数透传给 Gradle（裁剪包用 -PexcludeLlm=true / -PexcludeOnnx=true）
        "$gradle" :app:assembleRelease --console=plain "$@"
        [ -f "$apk_src" ] || { echo "未找到 APK：$apk_src" >&2; exit 1; }
        cp "$apk_src" "$dist/$out_name"
        # 校验包内插件资产确为完整 release 形态，杜绝半截目录混进分发包
        "$py" tools/check_apk_plugins.py "$dist/$out_name" "$scope"
        echo "已产出：$dist/$out_name"
    }

    if [ "$build_partial" -eq 1 ]; then
        "$py" tools/build_plugins.py release
        build_apk "精简包" "Hanbao-$version.apk" --slim
    fi
    if [ "$build_all" -eq 1 ]; then
        "$py" tools/build_plugins.py release --all-plugin
        build_apk "全插件包" "Hanbao-$version-all-plugin.apk" --all-plugin
    fi
    if [ "$build_no_llm" -eq 1 ]; then
        "$py" tools/build_plugins.py release --all-plugin
        build_apk "全插件包（无本机大模型）" "Hanbao-$version-all-plugin-no-llm.apk" --all-plugin -PexcludeLlm=true
    fi
    if [ "$build_no_onnx" -eq 1 ]; then
        "$py" tools/build_plugins.py release --all-plugin
        build_apk "全插件包（无 onnx 与 LLM）" "Hanbao-$version-all-plugin-no-onnx.apk" --all-plugin -PexcludeOnnx=true
    fi
else
    echo "== 2/4 跳过 Android APK（--skip-android）=="
fi

# ---- 3/4 CLI release 二进制 ----
cli_out=''
if [ "$skip_cli" -eq 0 ]; then
    echo "== 3/4 构建 CLI release =="
    if [ "$online" -eq 1 ]; then
        "$py" tools/build_cli.py --release --online
    else
        "$py" tools/build_cli.py --release
    fi
    cli_src="$root/cli/target/release/hanbao-cli$exe"
    [ -f "$cli_src" ] || { echo "未找到 CLI：$cli_src" >&2; exit 1; }
    cli_out="$dist/hanbao-cli-$os-$arch$exe"
    cp "$cli_src" "$cli_out"
    echo "已产出：$cli_out"
else
    echo "== 3/4 跳过 CLI（--skip-cli）=="
fi

# ---- 4/4 打包与校验清单 ----
echo "== 4/4 打包 =="
"$py" - "$dist" "$version$bundle_suffix" "$os" "$arch" "$root" <<'PY'
import hashlib
import pathlib
import sys
import zipfile

dist, version, os_name, arch, root = sys.argv[1:]
dist = pathlib.Path(dist)
root = pathlib.Path(root)

bundle = dist / f"Hanbao-{version}-bundle-{os_name}-{arch}.zip"
loose = sorted(p for p in dist.iterdir() if p.is_file() and p.name != "SHA256SUMS.txt")
(dist / "SHA256SUMS.txt").write_text(
    "".join(f"{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.name}\n" for p in loose),
    encoding="utf-8",
)

def add(archive, source, name):
    """把文件按指定归档名写入 zip；路径不存在时跳过。"""
    source = pathlib.Path(source)
    if source.is_file():
        archive.write(source, name)

with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED) as archive:
    for p in loose:
        add(archive, p, p.name)
    add(archive, dist / "SHA256SUMS.txt", "SHA256SUMS.txt")
    for rel in ("README.md", "LEGAL.md", "LICENSE", "cli/config.example.toml"):
        add(archive, root / rel, rel)
print(f"已产出：{bundle}")
print(f"已产出：{dist / 'SHA256SUMS.txt'}")
PY

echo
echo "== 产物清单 =="
ls -lh "$dist"
