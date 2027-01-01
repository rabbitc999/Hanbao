#!/usr/bin/env python3
"""CI 门禁：本地与 GitHub Actions（.github/workflows/ci.yml）共用的发布前检查。

任何一步失败都直接退出非零，`tools/release.py` 默认会先跑一遍本脚本，
所以发版前过一遍 CI 门禁不是靠自觉，而是脚本硬挡住。

检查项（按快慢排序，失败即停）：
1. 密钥与签名文件扫描：追踪文件里不能出现真实 `sk-...`，也不能混进 `.jks` / `.keystore`。
2. 版本与文档一致：`versionName` 与 README / AGENTS / 开发指南一致，单测项数与旧仓库链接一致。
3. 文案口径：注释与展示文案禁方括号引号、禁上游提交号、插件文档禁算法名。
4. 提交信息规范：提交标题禁止中文冒号与英文冒号，提交信息禁止直角引号。
5. CLI 单测：`cargo test`（275 项）。
6. Lua 引擎 JNI 冒烟：Windows 上编 host 库并跑 `android-lua/host-test/run.sh`（61 项）。
7. 插件测试：公共工具库单测 + 9 个内置插件冒烟 + 棋类/RPS/地铁/位置天气。
8. 插件 release 编译：用 `luac54` 按全插件（--all-plugin）与默认插件两种口径各编译一次，
   校验 0x54 版本字节。
9. App 单测与 ABI 校验：`./gradlew :app:testDebugUnitTest`（854 项，与 JUnit XML 实际条数核对），
   再验证默认 APK 只含 arm64-v8a，并用 `-PincludeX86=true` 验证 x86_64 仍能打包。

用法：
    python tools/ci_gate.py            # 本地默认走 --offline，复用已有缓存
    python tools/ci_gate.py --online   # 需要联网拉依赖时用（CI 里用这个）
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
IS_WIN = os.name == "nt"

# Windows 控制台 / CI runner 的 Python 默认不是 UTF-8（常见 cp1252 / cp936）：
# 第一步打印中文步骤标题就会 UnicodeEncodeError，这里把自身与子进程都固定在 UTF-8。
os.environ.setdefault("PYTHONUTF8", "1")
os.environ.setdefault("PYTHONIOENCODING", "utf-8")
for _stream in (sys.stdout, sys.stderr):
    if hasattr(_stream, "reconfigure"):
        _stream.reconfigure(encoding="utf-8", errors="replace")

JAVA_EXE = "java.exe" if IS_WIN else "java"
GRADLE = ROOT / ("gradlew.bat" if IS_WIN else "gradlew")

# 文档与门禁共用的 App 单测项数；跑完单测后还会与 JUnit XML 实际条数核对。
APP_TEST_COUNT = 854

# 真实密钥最小长度门槛：占位符（sk-test / sk-mock / sk-xxx 等）远短于它。
KEY_RE = re.compile(r"sk-[A-Za-z0-9_-]{20,}")
KEY_ALLOW_WORDS = ("test", "mock", "xxx", "example", "fake", "dummy", "invalid")
BINARY_EXT = {
    ".png",
    ".jpg",
    ".jpeg",
    ".webp",
    ".gif",
    ".ico",
    ".bmp",
    ".so",
    ".dll",
    ".exe",
    ".dylib",
    ".jar",
    ".aar",
    ".apk",
    ".zip",
    ".gz",
    ".db",
    ".bak",
    ".ttf",
    ".woff",
    ".woff2",
    ".class",
}
SECRET_EXT = {".jks", ".keystore", ".p12"}
SECRET_NAMES = {"keystore.properties", "local.properties"}
MAX_SCAN_BYTES = 2 * 1024 * 1024


def step(title: str) -> None:
    """打印步骤标题（立即刷新，CI 日志里不会错位）。"""
    print(f"\n==> {title}", flush=True)


def run(
    cmd: list[object], *, env: dict[str, str] | None = None, cwd: Path = ROOT
) -> int:
    """打印并执行一条命令，返回退出码。"""
    text = [str(x) for x in cmd]
    print("+ " + " ".join(text), flush=True)
    return subprocess.run(text, cwd=str(cwd), env=env).returncode


def fail(message: str) -> None:
    """以 ERROR 前缀抛错退出。"""
    raise SystemExit(f"ERROR: {message}")


def cargo_env() -> dict[str, str]:
    """cargo 子进程环境：Windows 沙箱里系统临时目录可能不可写，指到工作区。"""
    env = os.environ.copy()
    if IS_WIN:
        tmp = ROOT / ".tmp-build" / "cargo-tmp"
        tmp.mkdir(parents=True, exist_ok=True)
        env["TMP"] = str(tmp)
        env["TEMP"] = str(tmp)
    return env


def has_java(home: Path) -> bool:
    """判断给定目录是否为含 java 可执行文件的 JDK 根目录。"""
    return (home / "bin" / JAVA_EXE).is_file()


def resolve_java_home() -> Path:
    """返回 JDK 根目录；支持修正指到 bin 的 JAVA_HOME。"""
    raw = os.environ.get("JAVA_HOME", "").strip()
    candidates: list[Path] = []
    if raw:
        p = Path(raw)
        if has_java(p):
            candidates.append(p)
        elif p.name.lower() == "bin" and has_java(p.parent):
            candidates.append(p.parent)
    on_path = shutil.which(JAVA_EXE)
    if on_path:
        candidates.append(Path(on_path).resolve().parent.parent)
    if IS_WIN:
        for base in (
            Path("C:/Program Files/Android/Android Studio/jbr"),
            Path("C:/Program Files/Java"),
            Path("C:/Program Files/Eclipse Adoptium"),
        ):
            if has_java(base):
                candidates.append(base)
            elif base.is_dir():
                candidates.extend(sorted(base.glob("jdk-*")))
    for c in candidates:
        if has_java(c):
            return c
    fail("找不到可用 JDK：设置 JAVA_HOME 为 JDK 根目录（不是 bin）")
    raise AssertionError("unreachable")


def java_env(java_home: Path) -> dict[str, str]:
    """带 JAVA_HOME 的子进程环境。"""
    env = os.environ.copy()
    env["JAVA_HOME"] = str(java_home)
    return env


# ---------- 1. 密钥与签名文件扫描 ----------


def check_secrets() -> None:
    """扫描全部追踪文件，拦下真实密钥与签名材料。"""
    step("密钥与签名文件扫描")
    raw = subprocess.run(
        ["git", "-C", str(ROOT), "ls-files", "-z"],
        capture_output=True,
        check=True,
    ).stdout
    files = [p for p in raw.decode("utf-8").split("\0") if p]
    if not files:
        fail("git ls-files 返回空，不在仓库里？")
    violations: list[str] = []
    for rel in files:
        path = ROOT / rel
        name = path.name.lower()
        ext = path.suffix.lower()
        if ext in SECRET_EXT or name in SECRET_NAMES:
            violations.append(f"{rel}: 签名/本机配置文件不应入库")
            continue
        if ext in BINARY_EXT or not path.is_file():
            continue
        try:
            if path.stat().st_size > MAX_SCAN_BYTES:
                continue
            text = path.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        for m in KEY_RE.finditer(text):
            token = m.group(0).lower()
            if any(w in token for w in KEY_ALLOW_WORDS):
                continue
            violations.append(f"{rel}: 发现疑似真实 API Key（已隐藏具体值）")
    if violations:
        fail("密钥门禁未通过：\n  - " + "\n  - ".join(violations))
    print(f"扫描 {len(files)} 个追踪文件，未发现真实密钥或签名材料", flush=True)


# ---------- 2. 版本口径一致 ----------


def check_versions() -> None:
    """核对 versionName、单测项数、仓库链接等跨文件口径，避免补丁式文档漂移。"""
    step("版本与文档一致性")
    build = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    m = re.search(r'versionName\s*=\s*"([^"]+)"', build)
    if not m:
        fail("app/build.gradle.kts 里没找到 versionName")
    version = m.group(1)
    expected = [
        ("README.md", f"当前版本 **{version}**"),
        ("AGENTS.md", f"版本 **{version}**"),
        ("doc/02-开发指南.md", f"| 版本 | {version}（"),
        ("README.md", f"单测 App {APP_TEST_COUNT} 项"),
        ("AGENTS.md", f"App 单测 {APP_TEST_COUNT} 项"),
        ("doc/02-开发指南.md", f"当前 {APP_TEST_COUNT} 项单测"),
        ("tools/ci_gate.py", f"{APP_TEST_COUNT} 项"),
    ]
    missing: list[str] = []
    for rel, needle in expected:
        p = ROOT / rel
        if not p.is_file() or needle not in p.read_text(encoding="utf-8"):
            missing.append(rel)
    if missing:
        fail(
            f"版本 / 单测口径不一致：versionName={version}、App 单测={APP_TEST_COUNT}，"
            f"以下文件未同步：{', '.join(missing)}"
        )
    updater = (
        ROOT / "app/src/main/java/com/rabbitc/hanbao/core/update/UpdateChecker.kt"
    )
    if 'const val REPO = "rabbitc999/Hanbao"' not in updater.read_text(
        encoding="utf-8"
    ):
        fail("UpdateChecker.REPO 不是 rabbitc999/Hanbao，更新检查会 404")
    raw = subprocess.run(
        ["git", "-C", str(ROOT), "ls-files", "-z"],
        capture_output=True,
        check=True,
    ).stdout
    stale = []
    for rel in raw.decode("utf-8").split("\0"):
        if not rel:
            continue
        p = ROOT / rel
        if (
            p.suffix.lower() in BINARY_EXT
            or not p.is_file()
            or p.stat().st_size > MAX_SCAN_BYTES
        ):
            continue
        if rel == "tools/ci_gate.py":
            # 门禁脚本本身写有旧仓库名用于拦截，跳过自身
            continue
        if "rabbitc999/AiCompanion" in p.read_text(encoding="utf-8", errors="ignore"):
            stale.append(rel)
    if stale:
        fail("追踪文件仍指向旧仓库 rabbitc999/AiCompanion：" + ", ".join(stale))
    print(
        f"版本口径一致：{version}，App 单测口径 {APP_TEST_COUNT} 项，仓库链接一致",
        flush=True,
    )


# ---------- 2.5 文案口径门禁 ----------

# 提示词模板里作为 AI 指令引号使用；解析器与对应单测按字面量处理用户输入引号。
QUOTE_SKIP = {
    "app/src/main/java/com/rabbitc/hanbao/core/intent/IntentAppraisal.kt",
    "app/src/test/java/com/rabbitc/hanbao/core/intent/IntentAppraisalTest.kt",
    "cli/src/intent.rs",
    "cli/src/assembler.rs",
    "cli/src/template.rs",
    "app/src/test/java/com/rabbitc/hanbao/core/summary/SingleChatSummarizerTest.kt",
}
# 给人读的文档与插件展示文案：不出现算法名与上游提交号。
HUMAN_DOC_RE = re.compile(
    r"^(?:AGENTS\.md|README\.md|doc/[^/]+\.md|plugins/[^/]+/(?:README\.md|SKILL(?:\.[A-Za-z0-9_-]+)?\.md|string\.lua|manifest\.toml))$"
)
ALGO_RE = re.compile(
    r"(?i)TXC|NNUE|KataGo|PUCT|alpha-beta|negamax|强化学习|Dijkstra|棋型分档|5 格窗口"
)
COMMIT_RE = re.compile(r"(?i)(?:上游\s*HEAD|HEAD\s+commit|commit\s+[`]?[0-9a-f]{7})")


def check_copy_rules() -> None:
    """禁止方括号文案、上游提交号，以及插件文档里的算法名。"""
    step("文案与注释口径")
    raw = subprocess.run(
        ["git", "-C", str(ROOT), "ls-files", "-z"],
        capture_output=True,
        check=True,
    ).stdout
    violations: list[str] = []
    for rel in raw.decode("utf-8").split("\0"):
        if not rel or rel == "tools/ci_gate.py":
            continue
        if "/prompts/" in rel or rel.startswith("prompts/") or rel.startswith("prompt/"):
            continue
        if rel.startswith("app/src/test/java/com/rabbitc/hanbao/core/prompt/"):
            continue
        path = ROOT / rel
        if (
            path.suffix.lower() in BINARY_EXT
            or not path.is_file()
            or path.stat().st_size > MAX_SCAN_BYTES
        ):
            continue
        text = path.read_text(encoding="utf-8", errors="ignore")
        if rel not in QUOTE_SKIP and ("\u300c" in text or "\u300d" in text):
            violations.append(f"{rel}: 注释 / 展示文案禁止出现方括号引号")
        if COMMIT_RE.search(text):
            violations.append(f"{rel}: 禁止显示上游提交号或提交说明")
        if HUMAN_DOC_RE.match(rel.replace(chr(92), "/")) and ALGO_RE.search(text):
            violations.append(f"{rel}: 给人读的插件文档禁止出现算法名")
    if violations:
        fail("文案门禁未通过：\n  - " + "\n  - ".join(violations))
    print("文案口径一致：无方括号文案 / 上游提交号 / 插件文档算法名", flush=True)

    # 提示词模板唯一真相源是仓库根 prompt/；先同步，再校验两端副本与源逐字节一致。
    step("提示词模板同步（prompt/ -> Android / CLI）")
    if run([sys.executable, "tools/sync_prompts.py"]) != 0:
        fail("提示词模板同步失败")
    if run([sys.executable, "tools/sync_prompts.py", "--check", "--quiet"]) != 0:
        fail("两端提示词副本与 prompt/ 不一致")


# ---------- 2.6 提交信息规范 ----------

# 提交标题里中文冒号与英文冒号都禁止使用，整条提交信息里直角引号一律禁止。
COMMIT_TITLE_COLON_RE = re.compile(r"[:：]")
COMMIT_CORNER_QUOTE_RE = re.compile(r"[「」『』]")


def check_commit_messages() -> None:
    """拦截标题带冒号或信息里带直角引号的提交。"""
    step("提交信息规范")
    raw = subprocess.run(
        ["git", "-C", str(ROOT), "log", "--format=%h%x09%B%x1e", "HEAD"],
        capture_output=True,
        check=True,
    ).stdout
    text = raw.decode("utf-8", errors="replace")
    commits = [line.split("\t", 1) for line in text.split("\x1e") if line.strip()]
    violations: list[str] = []
    for item in commits:
        if len(item) != 2:
            continue
        short_hash, message = item
        subject = message.splitlines()[0].strip() if message.strip() else ""
        if COMMIT_TITLE_COLON_RE.search(subject):
            violations.append(f"{short_hash} {subject}")
        elif COMMIT_CORNER_QUOTE_RE.search(message):
            violations.append(f"{short_hash} {subject}")
    if violations:
        fail(
            "提交标题禁止使用冒号且提交信息禁止直角引号，改成一句自然中文并去掉直角引号：\n  - "
            + "\n  - ".join(violations)
        )
    print(f"检查 {len(commits)} 个提交，标题无冒号且信息无直角引号", flush=True)


# ---------- 3~7 编译与测试 ----------


def offline_flag(online: bool) -> list[str]:
    """未显式 --online 且不在 CI 里时加 --offline，本地复用缓存更快。"""
    return [] if online or os.environ.get("CI") else ["--offline"]


def check_cli_tests(online: bool) -> None:
    """CLI（Rust）全量单测。"""
    step("CLI 单测（cargo test）")
    cmd: list[object] = [
        "cargo",
        "test",
        "--manifest-path",
        str(ROOT / "cli" / "Cargo.toml"),
    ]
    cmd += offline_flag(online)
    rc = run(cmd, env=cargo_env())
    if rc != 0:
        fail("CLI 单测失败")


def ensure_bin(bin_name: str, online: bool) -> Path:
    """确保 android-lua 的辅助二进制（lua54 / luac54）存在，缺失时用 cargo 构建。"""
    target = (
        ROOT
        / "android-lua"
        / "target"
        / "release"
        / (bin_name + (".exe" if IS_WIN else ""))
    )
    if target.is_file():
        return target
    cmd: list[object] = [
        "cargo",
        "build",
        "--release",
        "--bin",
        bin_name,
        "--manifest-path",
        str(ROOT / "android-lua" / "Cargo.toml"),
    ]
    cmd += offline_flag(online)
    rc = run(cmd, env=cargo_env())
    if rc != 0 or not target.is_file():
        fail(f"构建 {bin_name} 失败")
    return target


def check_lua_host_tests(java_home: Path, online: bool) -> None:
    """Lua 引擎 host JNI 冒烟：Windows 上编 host 库并跑 host-test/run.sh。"""
    step("Lua 引擎 JNI 冒烟（host-test）")
    build: list[object] = [
        "cargo",
        "build",
        "--release",
        "--manifest-path",
        str(ROOT / "android-lua" / "Cargo.toml"),
    ]
    build += offline_flag(online)
    rc = run(build, env=cargo_env())
    if rc != 0:
        fail("android-lua host 库构建失败")
    if not IS_WIN:
        print("非 Windows：JNI host-test 依赖 lua_hal_jni.dll，本步跳过", flush=True)
        return
    bash = shutil.which("bash")
    if not bash:
        for cand in (
            Path("C:/Program Files/Git/bin/bash.exe"),
            Path("C:/Program Files/Git/usr/bin/bash.exe"),
        ):
            if cand.is_file():
                bash = str(cand)
                break
    if not bash:
        fail("找不到 bash，无法运行 android-lua/host-test/run.sh（装 Git for Windows）")
    env = java_env(java_home)
    # host-test/run.sh 直接调 javac / java：把 JDK bin 放进 PATH，别依赖系统 PATH 恰好在
    env["PATH"] = str(java_home / "bin") + os.pathsep + env.get("PATH", "")
    rc = run([bash, str(ROOT / "android-lua" / "host-test" / "run.sh")], env=env)
    if rc != 0:
        fail("Lua 引擎 JNI 冒烟失败")


def check_plugin_tests(java_home: Path, online: bool) -> None:
    """Lua 插件技术栈测试：工具库、9 插件冒烟、calculator 计算验证、棋类 / RPS / 地铁 / 位置天气。"""
    step("Lua 插件测试（tools/test_lua_stack.py plugins）")
    ensure_bin("lua54", online)
    env = cargo_env()
    env["JAVA_HOME"] = str(java_home)
    rc = run([sys.executable, "tools/test_lua_stack.py", "plugins"], env=env)
    if rc != 0:
        fail("Lua 插件测试失败")
    rc = run([sys.executable, "tools/calculator_test.py"], env=env)
    if rc != 0:
        fail("calculator 计算验证测试失败")


def check_plugin_compile(online: bool) -> None:
    """按 release 模式分别编译全插件与默认插件入口，校验字节码版本字节。

    先跑 --all-plugin 覆盖全插件包口径（含 language-boost），再跑精简包口径把工作区 assets 还原成 8 个插件。
    """
    step("插件 release 字节码编译")
    ensure_bin("luac54", online)
    for extra, label in ((["--all-plugin"], "--all-plugin"), ([], "默认插件")):
        rc = run(
            [sys.executable, "tools/build_plugins.py", "release"] + extra,
            env=cargo_env(),
        )
        if rc != 0:
            fail(f"插件 release 字节码编译失败（{label}）")


def check_app_tests(java_home: Path, online: bool) -> None:
    """App 全量单元测试，并校验发布 ABI 与 x86_64 可打包性。"""
    step("App 单测与 ABI 校验（:app:testDebugUnitTest）")
    cmd: list[object]
    if IS_WIN:
        cmd = [
            "cmd",
            "/c",
            str(GRADLE),
            ":app:testDebugUnitTest",
            "--console=plain",
            "--no-daemon",
        ]
    else:
        cmd = [str(GRADLE), ":app:testDebugUnitTest", "--console=plain", "--no-daemon"]
    cmd += offline_flag(online)
    rc = run(cmd, env=java_env(java_home))
    if rc != 0:
        fail("App 单测失败")
    results = ROOT / "app" / "build" / "test-results" / "testDebugUnitTest"
    total = 0
    for xml in results.glob("TEST-*.xml"):
        m = re.search(
            r'tests="(\d+)"', xml.read_text(encoding="utf-8", errors="ignore")
        )
        if m:
            total += int(m.group(1))
    if total != APP_TEST_COUNT:
        fail(
            f"App 单测实际 {total} 项，与文档 / 门禁口径 {APP_TEST_COUNT} 项不一致；"
            "同步 README.md、AGENTS.md、doc/02-开发指南.md 与 tools/ci_gate.py 后再提交"
        )
    print(f"App 单测条数核对通过：{total} 项", flush=True)

    # 发布包只装 arm64-v8a，避免把 x86_64 的 so 一起打进去让体积膨胀；
    # CI 额外用 -PincludeX86=true 编一次，确保模拟器 ABI 与两套 jniLibs 没有退化。
    gradle = ["cmd", "/c", str(GRADLE)] if IS_WIN else [str(GRADLE)]
    apk = ROOT / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"

    def apk_abis() -> set[str]:
        """从 APK 压缩包中收集实际包含的原生库 ABI 名称。"""
        with zipfile.ZipFile(apk) as z:
            return {
                name.split("/")[1]
                for name in z.namelist()
                if name.startswith("lib/") and len(name.split("/")) > 2
            }

    env = java_env(java_home)
    rc = run(
        gradle
        + [":app:assembleDebug", "--console=plain", "--no-daemon"]
        + offline_flag(online),
        env=env,
    )
    if rc != 0:
        fail("默认 arm64-v8a APK 打包失败")
    default_abis = apk_abis()
    if default_abis != {"arm64-v8a"}:
        fail(f"默认 APK 应只含 arm64-v8a，实际 {sorted(default_abis)}")

    rc = run(
        gradle
        + [":app:assembleDebug", "-PincludeX86=true", "--console=plain", "--no-daemon"]
        + offline_flag(online),
        env=env,
    )
    if rc != 0:
        fail("x86_64 ABI 构建验证失败")
    x86_abis = apk_abis()
    if not {"arm64-v8a", "x86_64"}.issubset(x86_abis):
        fail(f"x86_64 ABI 验证未打进模拟器库，实际 {sorted(x86_abis)}")
    # x86_64 只是构建链验证，不作为发布或安装产物，验证完立即清理，避免留下一份没人用的大包。
    apk.unlink(missing_ok=True)
    print(
        "ABI 校验通过：默认仅 arm64-v8a，-PincludeX86=true 含 arm64-v8a 与 x86_64；"
        "x86 验证 APK 已删除",
        flush=True,
    )


def ensure_git_hooks() -> None:
    """启用仓库自带的提交钩子（.githooks/commit-msg）；无 git 或非 git 目录时静默跳过。"""
    if not (ROOT / ".git").exists():
        return
    try:
        subprocess.run(
            ["git", "config", "core.hooksPath", ".githooks"],
            cwd=ROOT,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
    except OSError:
        pass


def main() -> int:
    """依次执行全部门禁检查，全部通过返回 0。"""
    parser = argparse.ArgumentParser(description="AiCompanion CI 门禁（发布前必过）")
    parser.add_argument(
        "--online", action="store_true", help="不传 --offline，允许联网拉依赖"
    )
    args = parser.parse_args()

    ensure_git_hooks()
    java_home = resolve_java_home()
    print(f"JAVA_HOME = {java_home}", flush=True)

    steps = [
        ("secrets", lambda: check_secrets()),
        ("versions", lambda: check_versions()),
        ("copy", lambda: check_copy_rules()),
        ("commits", lambda: check_commit_messages()),
        ("cli", lambda: check_cli_tests(args.online)),
        ("lua-host", lambda: check_lua_host_tests(java_home, args.online)),
        ("plugins", lambda: check_plugin_tests(java_home, args.online)),
        ("plugin-compile", lambda: check_plugin_compile(args.online)),
        ("app", lambda: check_app_tests(java_home, args.online)),
    ]
    for _, fn in steps:
        fn()
    step("CI 门禁通过")
    print(f"共 {len(steps)} 项检查全部通过", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
