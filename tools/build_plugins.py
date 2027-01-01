#!/usr/bin/env python3
"""把项目根 `plugins/`（源码真相源）构建到 `app/src/main/assets/plugins/`（随 APK 打包）。

主仓内置插件全部打包进 APK，不再区分精简包与全插件包；`--all-plugin` 仅为兼容旧命令保留。
其它仓库的插件（理科人设与工具箱、出行服务、棋类、石头剪刀布等）按 build-config.toml 的
`[[build.plugin_repos]]` 在构建期拉取合并。
`optional` / `cliOptional` 只影响 CLI 默认加载口径（过滤在独立仓库 HanbaoCli 的 `src/plugin/engine.rs` 独立实现）。

清单优先读 `manifest.toml`（与每插件的 `string.lua` 长文案配套），兼容第三方 `manifest.json`。

两种构建模式：

- debug（默认）：原样复制源码，manifest.entry 保持 main.lua。方便本地调试、看 Lua 行号。
- release：用 Lua 5.4 的 luac54 把每个插件的入口 main.lua 编译成 main.luac 字节码，
  并把 manifest.entry 改写为 main.luac；其余文件（模块 .lua、SKILL.md、README.md、
  icon.svg、data/）原样复制。

为什么 release 只编译入口、不编译 require 的模块：
  - 模块加载走 `host_read_asset() -> load(source)` 的文本通道（见 plugin_module_loader.lua），
    字节码是二进制，经 UTF-8 字符串传递会损坏，所以模块必须保持 .lua 源码；
  - 入口是各插件主逻辑所在，编译它已达到编译后运行的目的。

字节码与引擎版本严格绑定：Android 引擎是 android-lua/（Rust + mlua vendored Lua 5.4），
CLI 也是同一套 Lua 5.4，两端字节码格式统一。必须用 android-lua/target/release/luac54
（由 `cargo build --release --bin luac54` 构建，和 JNI 引擎共用 crate），字节码版本字节 0x54。

HTML 画布（替代旧 SVG 画布）：插件目录若有 `web/index.html`，manifest 必须声明
`[webview] entry = "web/index.html"` 与 `ui:webview` 权限。构建期把 `web/*.ts` 经
`tsc` 编成 `.js`，再把本地 `.js` / `.css` 内联进 `index.html`，只留单文件 HTML 进包；
外链脚本、外链样式、iframe / object / embed 与超过 512KB 的 HTML 一律拒绝，
与 Android `CanvasProtocol.htmlAllowed()` 和 CLI 同源校验保持一致。

用法：
    python tools/build_plugins.py            # 默认 debug，全部内置插件
    python tools/build_plugins.py debug
    python tools/build_plugins.py release
    python tools/build_plugins.py release --luac /path/to/luac54
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "plugins"
DST = ROOT / "app" / "src" / "main" / "assets" / "plugins"
# 构建暂存与切换备份都在 .tmp-build 下，与 DST 同盘，便于原子改名。
STAGE = ROOT / ".tmp-build" / "plugins-stage"
BACKUP = ROOT / ".tmp-build" / "plugins-prev"

# luac 候选路径：优先 android-lua/ 的 Lua 5.4 编译器，其次环境变量/PATH。
# 与 JNI 引擎共用 mlua crate，字节码版本字节必然是 0x54。
LUAC_CANDIDATES = [
    ROOT / "android-lua" / "target" / "release" / "luac54.exe",
    ROOT / "android-lua" / "target" / "release" / "luac54",
]

# Lua 5.4 字节码签名：ESC 'L' 'u' 'a' + 版本字节 0x54。
# 校验版本字节，防止误用别的 Lua 版本编出无法装载的字节码。
BYTECODE_MAGIC = b"\x1bLuaT"

# HTML 画布安全约束：与 Android CanvasProtocol / CLI canvas_protocol.rs 同源。
MAX_HTML_BYTES = 512 * 1024
WEBVIEW_PERMISSION = "ui:webview"
EXTERNAL_SCRIPT = re.compile(r"<script[^>]+src\s*=", re.IGNORECASE)
EXTERNAL_FRAME = re.compile(r"<(iframe|object|embed)\b", re.IGNORECASE)
EXTERNAL_LINK = re.compile(r"""<link[^>]+href\s*=\s*["']https?:""", re.IGNORECASE)
SCRIPT_TAG = re.compile(r"(?is)<script\b([^>]*)>(.*?)</script>")
LINK_TAG = re.compile(r"(?is)<link\b([^>]*)>")
ATTR_SRC = re.compile(r"""(?i)\bsrc\s*=\s*["']([^"']+)["']""")
ATTR_HREF = re.compile(r"""(?i)\bhref\s*=\s*["']([^"']+)["']""")

# 画布 JS → 宿主动作桥（构建期内联，所有画布插件共用同一份实现）：
# WebView 连续设置 location.href 会丢伪导航；这里把动作串行入队，收到宿主
# window.onState 回执（或 ACK 超时）后再发下一条，彻底消除“点一下没反应”。
CANVAS_BRIDGE_JS = r"""/* companion-canvas-bridge:v1 */
(function () {
  var queue = [];
  var pending = false;
  var timer = null;
  var handler = null;
  var lastKey = '';
  var lastAt = 0;
  var ACK_TIMEOUT_MS = 4000;
  var DEDUPE_MS = 300;
  function b64url(text) {
    var bytes = new TextEncoder().encode(text);
    var bin = '';
    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  }
  function flush() {
    if (pending || queue.length === 0) return;
    var args = queue.shift();
    pending = true;
    try {
      location.href = 'canvas://action?d=' + b64url(JSON.stringify(args));
    } catch (e) {
      pending = false;
    }
    clearTimeout(timer);
    timer = setTimeout(function () { pending = false; flush(); }, ACK_TIMEOUT_MS);
  }
  window.CompanionCanvas = {
    send: function (args) {
      if (!args || typeof args !== 'object') return;
      var now = Date.now();
      var key = JSON.stringify(args);
      if (key === lastKey && now - lastAt < DEDUPE_MS) return;
      lastKey = key;
      lastAt = now;
      queue.push(args);
      if (queue.length > 6) queue.shift();
      flush();
    },
    close: function () { location.href = 'canvas://close'; },
    onState: function (fn) { handler = fn; }
  };
  window.onState = function (next) {
    pending = false;
    clearTimeout(timer);
    try { if (handler) handler(next); } finally { flush(); }
  };
})();
"""


def find_luac(explicit: str | None) -> Path | None:
    """查找 luac54 编译器：显式路径 → LUAC 环境变量 → 候选路径 → PATH；找不到返回 None。"""
    if explicit:
        p = Path(explicit)
        return p if p.is_file() else None
    env = os.environ.get("LUAC")
    if env:
        p = Path(env)
        if p.is_file():
            return p
    for c in LUAC_CANDIDATES:
        if c.is_file():
            return c
    found = shutil.which("luac")
    return Path(found) if found else None


MANIFEST_NAMES = ("manifest.toml", "manifest.json")
# 不再区分精简包与全插件包：主仓内置插件全部打包，language-boost 也在包内。
# 这个集合保留为空集，只是为了让 ensure_source 的跳过分支与旧调用点不必改签名。
SLIM_EXCLUDED_PLUGINS: frozenset[str] = frozenset()


def find_manifest(plugin_dir: Path) -> Path | None:
    """按 TOML 优先、JSON 兼容的顺序找插件清单。"""
    return next(
        (plugin_dir / name for name in MANIFEST_NAMES if (plugin_dir / name).is_file()),
        None,
    )


def ensure_source(all_plugin: bool) -> tuple[list[Path], list[str]]:
    """校验插件源码目录，返回按名称排序的待打包插件与跳过的插件名。

    主仓内置插件全量打包，是否传 `--all-plugin` 都不再改变插件集合（参数仅为兼容旧命令保留）；
    manifest 读不出来时直接报错，避免坏清单被静默漏打进包。
    """
    if not SRC.is_dir():
        raise SystemExit(f"插件源码目录不存在: {SRC}")
    plugins = sorted(
        p for p in SRC.iterdir() if p.is_dir() and find_manifest(p) is not None
    )
    if not plugins:
        raise SystemExit(f"没有找到任何含 manifest.toml / manifest.json 的插件: {SRC}")
    selected: list[Path] = []
    skipped: list[str] = []
    for plugin in plugins:
        read_manifest(find_manifest(plugin))  # type: ignore[arg-type]
        if not all_plugin and plugin.name in SLIM_EXCLUDED_PLUGINS:
            skipped.append(plugin.name)
            continue
        selected.append(plugin)
    return selected, skipped


def remove_path(path: Path) -> None:
    """删除目录或文件；Windows 上偶发文件占用时重试几次，避免半清理状态。"""
    if not path.exists():
        return
    for attempt in range(4):
        try:
            if path.is_dir():
                shutil.rmtree(path)
            else:
                path.unlink()
            return
        except OSError:
            if attempt == 3:
                raise
            import time

            time.sleep(0.2 * (attempt + 1))


def clean_dir(path: Path) -> None:
    """清空并重建指定构建目录，避免残留旧插件文件。"""
    remove_path(path)
    path.mkdir(parents=True, exist_ok=True)


def clean_dest() -> None:
    """清空并重建 assets 插件目标目录，避免残留旧插件文件。"""
    clean_dir(DST)


def merge_extra_plugins(stage: Path) -> None:
    """把 build-config.toml 声明的附加插件仓库合并进暂存目录。

    附加插件已是 release 形态（入口字节码与单文件画布），不经 luac 重编；
    与内置插件共用同一次原子切换，保证外部扫描不会看到半截资产。
    """
    try:
        from sync_extra_plugins import fetch_all
    except ImportError:
        return
    for plugin_dir in fetch_all():
        target = stage / plugin_dir.name
        remove_path(target)
        shutil.copytree(plugin_dir, target)
        print(f"[build_plugins] 附加插件 {plugin_dir.name} -> assets/plugins/{plugin_dir.name}")


def publish_stage() -> None:
    """把已构建完成的暂存目录原子切换为 assets/plugins。

    外部进程（Gradle 资产合并、IDE 同步）随时可能扫描 assets/plugins；
    若直接在目标目录里边删边写，会读到只含首个插件的半截目录和未编译的
    debug 源码。这里先在 STAGE 里把全部插件构建完，再按旧目录改名、
    新目录改名、删旧目录的顺序切换，任一步失败即回滚，保证读取者只看到完整状态。
    """
    DST.parent.mkdir(parents=True, exist_ok=True)
    STAGE.parent.mkdir(parents=True, exist_ok=True)
    remove_path(BACKUP)
    moved_old = False
    try:
        if DST.exists():
            DST.rename(BACKUP)
            moved_old = True
        STAGE.rename(DST)
    except OSError:
        if moved_old and not DST.exists() and BACKUP.exists():
            BACKUP.rename(DST)
        raise
    remove_path(BACKUP)


def read_manifest(path: Path) -> dict:
    """读取并解析 manifest.toml / manifest.json；缺失或格式非法时退出并报错。"""
    try:
        text = path.read_text(encoding="utf-8")
        return tomllib.loads(text) if path.suffix == ".toml" else json.loads(text)
    except (OSError, ValueError, tomllib.TOMLDecodeError) as e:
        raise SystemExit(f"读取 manifest 失败 {path}: {e}")


def write_manifest(path: Path, data: dict) -> None:
    """写回 manifest：TOML 仅替换顶层 entry 行保留原排版；JSON 格式化写回。"""
    if path.suffix == ".toml":
        text = path.read_text(encoding="utf-8")
        line = f'entry = "{data["entry"]}"'
        replaced, count = re.subn(
            r'(?m)^entry\s*=\s*(?:"[^"]*"|\'[^\']*\')\s*(?:#.*)?$', line, text, count=1
        )
        out = replaced if count else text.rstrip() + "\n" + line + "\n"
        path.write_text(out, encoding="utf-8")
        return
    path.write_text(
        json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def compile_entry(luac: Path, lua_file: Path, out_file: Path, staging: Path) -> None:
    """用 luac 把入口编译为字节码；失败时带插件名给出明确错误。

    字节码先让 luac 写到工作区内的 staging 目录，再由 Python 搬到 assets：
    - 不能走 stdout：Windows 下 C stdout 是文本模式，会把字节码里的 0x0A 写成 0x0D0A，损坏 chunk；
    - 不直接写 assets：部分沙箱/权限环境下 luac 直接 open 仓库内路径会被拒；
    - staging 用工作区路径（非 /tmp），保证 luac 有写权限，落盘前校验签名。
    """
    staging.mkdir(parents=True, exist_ok=True)
    staged = staging / (lua_file.parent.name + ".luac")
    if staged.exists():
        staged.unlink()
    proc = subprocess.run(
        [str(luac), "-o", str(staged), str(lua_file)],
        capture_output=True,
    )
    if proc.returncode != 0 or not staged.is_file():
        detail = (
            (proc.stderr or proc.stdout or b"")
            .decode("utf-8", errors="replace")
            .strip()
        )
        raise SystemExit(f"luac 编译失败 {lua_file}:\n{detail}")
    blob = staged.read_bytes()
    if not blob.startswith(BYTECODE_MAGIC):
        version = blob[4:5]
        raise SystemExit(
            f"编译产物不是 Lua 5.4 字节码: {lua_file}（前 5 字节 {blob[:5]!r}，"
            f"期望 {BYTECODE_MAGIC!r}）。当前引擎是 mlua vendored Lua 5.4，"
            f"请用 android-lua/target/release/luac54（cargo build --release --bin luac54）。"
        )
    shutil.copyfile(staged, out_file)


def find_tsc() -> str | None:
    """查找 TypeScript 编译器：TSC 环境变量 → PATH；没有编译时含 TS 的插件直接报错。"""
    env = os.environ.get("TSC")
    if env and Path(env).is_file():
        return env
    return shutil.which("tsc")


def compile_typescript(web: Path, tsc: str | None) -> None:
    """把 web/*.ts 逐个编成同名 .js；仅当存在 TS 源时才需要 tsc。"""
    ts_files = sorted(p for p in web.rglob("*.ts") if not p.name.endswith(".d.ts"))
    if not ts_files:
        return
    if not tsc:
        raise SystemExit(
            f"{web.parent.name}: 存在 TypeScript 源但未找到 tsc。\n"
            "  1) 安装 TypeScript：npm i -g typescript\n"
            "  2) 或用 TSC 环境变量指定 tsc 路径"
        )
    for ts in ts_files:
        proc = subprocess.run(
            # module=es2020 兼容 TS 5.x / 7.x，且无 import/export 时输出普通脚本，
            # 可直接内联进 WebView 的 <script>（不会生成 ES module 语法）。
            [
                tsc,
                "--target",
                "ES2020",
                "--module",
                "es2020",
                "--lib",
                "ES2020,DOM",
                "--skipLibCheck",
                str(ts),
            ],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0 or not ts.with_suffix(".js").is_file():
            raise SystemExit(
                f"tsc 编译失败 {ts}:\n{(proc.stderr or proc.stdout).strip()}"
            )
        ts.unlink()  # TS 源码不进 assets；构建后只留内联后的 index.html


def safe_local_ref(web: Path, ref: str) -> Path:
    """把 HTML 里的相对资源引用限制在 web/ 目录内，拒绝外链、绝对路径与 .. 穿越。"""
    ref = ref.strip()
    if (
        not ref
        or "://" in ref
        or ref.startswith("//")
        or ref.startswith("/")
        or "\\" in ref
    ):
        raise SystemExit(f"HTML 画布不允许外链或绝对路径资源: {ref}")
    parts = ref.split("/")
    if ".." in parts or "." in parts:
        raise SystemExit(f"HTML 画布资源路径越界: {ref}")
    target = (web.joinpath(*parts)).resolve()
    if not str(target).startswith(str(web.resolve()) + os.sep):
        raise SystemExit(f"HTML 画布资源路径越界: {ref}")
    if not target.is_file():
        raise SystemExit(f"HTML 画布引用的本地资源不存在: {ref}")
    return target


def bundle_webview(plugin_dir: Path, dst: Path, tsc: str | None) -> None:
    """将 web/ 下的 TS→JS、JS/CSS 内联为单文件 index.html，并校验 manifest 声明。"""
    web = dst / "web"
    manifest_path = find_manifest(dst)
    assert manifest_path is not None
    manifest = read_manifest(manifest_path)
    declared = manifest.get("webview")
    perms = manifest.get("permissions") or []
    has_html = (web / "index.html").is_file()

    if declared is not None:
        entry = declared.get("entry", "") if isinstance(declared, dict) else ""
        if not has_html or entry != "web/index.html":
            raise SystemExit(
                f"{plugin_dir.name}: [webview].entry 必须指向存在的 web/index.html"
            )
        if not isinstance(perms, list) or WEBVIEW_PERMISSION not in perms:
            raise SystemExit(
                f"{plugin_dir.name}: 声明 webview 画布必须包含 {WEBVIEW_PERMISSION} 权限"
            )
    elif has_html:
        raise SystemExit(
            f"{plugin_dir.name}: 存在 web/index.html 但 manifest 未声明 [webview] 与 {WEBVIEW_PERMISSION}"
        )

    if not has_html:
        return

    # 高 DPI 回归门禁：任何用 2D Canvas 的 TS 画布都必须按 devicePixelRatio 设置
    # backing store，否则 CSS 拉伸会让棋子与文字发糊。
    for src in web.rglob("*.ts"):
        text = src.read_text(encoding="utf-8")
        if "getContext('2d')" in text and "devicePixelRatio" not in text:
            raise SystemExit(
                f"{src}: Canvas 画布必须按 devicePixelRatio 设置 backing store，避免高 DPI 发糊"
            )
        if "canvas://action" in text:
            raise SystemExit(
                f"{src}: 不得直接设置 canvas://action 伪导航，须走 CompanionCanvas 串行桥"
            )
    compile_typescript(web, tsc)

    def inline_script(match: re.Match[str]) -> str:
        """把引用本地文件的 script 标签替换为内联脚本，其它原样返回。"""
        attrs, body = match.group(1), match.group(2)
        src = ATTR_SRC.search(attrs)
        if src:
            text = safe_local_ref(web, src.group(1)).read_text(encoding="utf-8")
            clean_attrs = ATTR_SRC.sub("", attrs).strip()
            prefix = " " + clean_attrs if clean_attrs else ""
            return f"<script{prefix}>{text}</script>"
        return match.group(0)

    def inline_link(match: re.Match[str]) -> str:
        """把引用本地文件的样式链接替换为内联 style 标签。"""
        attrs = match.group(1)
        href = ATTR_HREF.search(attrs)
        if not href:
            return "" if "stylesheet" in attrs.lower() else match.group(0)
        text = safe_local_ref(web, href.group(1)).read_text(encoding="utf-8")
        return f"<style>{text}</style>"

    html = (web / "index.html").read_text(encoding="utf-8")
    html = SCRIPT_TAG.sub(inline_script, html)
    html = LINK_TAG.sub(inline_link, html)
    if "companion-canvas-bridge:v1" not in html:
        bridge = f"<script>{CANVAS_BRIDGE_JS}</script>"
        first_script = html.find("<script")
        if first_script >= 0:
            html = html[:first_script] + bridge + html[first_script:]
        elif "</body>" in html.lower():
            html = re.sub(
                r"</body>", bridge + "</body>", html, count=1, flags=re.IGNORECASE
            )
        else:
            html += bridge
    if (
        EXTERNAL_SCRIPT.search(html)
        or EXTERNAL_FRAME.search(html)
        or EXTERNAL_LINK.search(html)
        or "<iframe" in html.lower()
        or "<object" in html.lower()
        or "<embed" in html.lower()
    ):
        raise SystemExit(
            f"{plugin_dir.name}: HTML 画布含外链或禁止元素（script src / iframe / object / embed）"
        )
    if not html.strip().encode("utf-8") or len(html.encode("utf-8")) > MAX_HTML_BYTES:
        raise SystemExit(
            f"{plugin_dir.name}: HTML 画布为空或超过 {MAX_HTML_BYTES} 字节上限"
        )
    (web / "index.html").write_text(html, encoding="utf-8")
    for aux in web.iterdir():
        if aux.name != "index.html" and aux.is_file():
            aux.unlink()
    print(
        f"[build_plugins] {plugin_dir.name}: 单文件画布 web/index.html ({len(html.encode('utf-8'))} bytes)"
    )


def build(mode: str, luac_explicit: str | None, all_plugin: bool = False) -> None:
    """按 mode（debug/release）把插件构建到 assets；release 下编译入口并改写 manifest。"""
    plugins, skipped = ensure_source(all_plugin)
    luac = None
    if mode == "release":
        luac = find_luac(luac_explicit)
        if luac is None:
            raise SystemExit(
                "release 构建需要 luac54（Lua 5.4），未找到。\n"
                "  1) 先构建：cd android-lua && cargo build --release --bin luac54\n"
                "  2) 或用 --luac 指定路径 / 设置环境变量 LUAC"
            )
        print(f"[build_plugins] luac = {luac}")

    clean_dir(STAGE)
    tsc = find_tsc()
    staging = ROOT / ".tmp-build" / "plugins-luac"
    if staging.exists():
        shutil.rmtree(staging)
    compiled = 0
    for src in plugins:
        dst = STAGE / src.name
        shutil.copytree(src, dst)
        bundle_webview(src, dst, tsc)
        manifest_path = find_manifest(dst)
        assert manifest_path is not None
        manifest = read_manifest(manifest_path)
        entry = manifest.get("entry") or "main.lua"
        if not entry.endswith(".lua"):
            # 兼容已经是 .luac 的第三方声明：release 下重编，debug 下原样保留。
            if mode == "release" and entry.endswith(".luac"):
                entry = entry[:-5] + ".lua"
            else:
                print(f"[build_plugins] {src.name}: entry={entry}，跳过编译")
                continue
        lua_file = dst / entry
        if mode == "debug":
            continue
        # release：编译入口并改写 manifest
        if not lua_file.is_file():
            raise SystemExit(f"{src.name}: 入口文件不存在 {lua_file}")
        out_file = dst / (entry[:-4] + ".luac")
        compile_entry(luac, lua_file, out_file, staging)
        lua_file.unlink()  # 源码不进 release 包
        manifest["entry"] = out_file.name
        write_manifest(manifest_path, manifest)
        compiled += 1
        print(f"[build_plugins] {src.name}: {entry} -> {out_file.name}")

    if staging.exists():
        shutil.rmtree(staging)
    merge_extra_plugins(STAGE)
    publish_stage()
    total = len(plugins)
    print(
        f"[build_plugins] mode={mode} 插件 {total} 个（全部内置插件），编译入口 {compiled} 个，"
        f"输出 -> {DST.relative_to(ROOT)}"
    )
    if skipped:
        print(f"[build_plugins] 跳过 {len(skipped)} 个插件：{', '.join(skipped)}")


def main() -> int:
    """解析命令行模式与 luac 路径，执行构建并返回退出码。"""
    parser = argparse.ArgumentParser(
        description="构建内置插件到 assets（debug 源码 / release 字节码）"
    )
    parser.add_argument(
        "mode",
        nargs="?",
        choices=["debug", "release"],
        default="debug",
        help="构建模式：debug（默认，源码）或 release（字节码）",
    )
    parser.add_argument(
        "--luac",
        default=None,
        help="显式指定 luac 路径（release 用）；也可用环境变量 LUAC",
    )
    parser.add_argument(
        "--all-plugin",
        action="store_true",
        help="兼容旧命令保留：当前内置插件全量打包，不再区分精简包与全插件包",
    )
    args = parser.parse_args()
    build(args.mode, args.luac, args.all_plugin)
    return 0


if __name__ == "__main__":
    sys.exit(main())
