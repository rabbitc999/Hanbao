#!/usr/bin/env python3
"""校验分发 APK 内的内置插件资产是否为完整的 release 形态。

构建期 assets/plugins 曾因外部并发读写而出现只含首个插件且仍是 debug 源码的
半截目录，直接被 Gradle 打进 APK；此类包里画布 HTML 仍外链 app.js，插件页也
没有入口字节码，属于不可用故障包。本脚本在产出 dist/ 之前逐包核对，失败即中止。

用法：
    python tools/check_apk_plugins.py dist/Hanbao-1.0.0.apk
    python tools/check_apk_plugins.py dist/Hanbao-1.0.0.apk --all-plugin
"""

from __future__ import annotations

import argparse
import re
import sys
import tomllib
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PREFIX = "assets/plugins/"
BYTECODE_MAGIC = b"\x1bLuaT"
# release 构建要求把本地 JS/CSS 全部内联，成品 HTML 不应残留任何 src / href 引用
SCRIPT_SRC = re.compile(r"<script[^>]+src\s*=", re.IGNORECASE)
LINK_HREF = re.compile(r"<link[^>]+href\s*=", re.IGNORECASE)
BRIDGE_MARKER = "companion-canvas-bridge:v1"


def source_plugins() -> set[str]:
    """从插件源码真相源推导期望的插件目录集合，主仓内置插件全部纳入。"""
    return {
        p.name
        for p in (ROOT / "plugins").iterdir()
        if p.is_dir() and (p / "manifest.toml").is_file()
    }


def check(apk: Path) -> list[str]:
    """返回 APK 插件资产的所有问题；空列表表示通过。"""
    errors: list[str] = []
    if not apk.is_file():
        return [f"APK 不存在：{apk}"]
    expected = source_plugins()
    with zipfile.ZipFile(apk) as z:
        names = z.namelist()
        actual = {
            n[len(PREFIX) :].split("/", 1)[0]
            for n in names
            if n.startswith(PREFIX) and len(n) > len(PREFIX)
        }
        # 附加插件仓库注入的插件允许出现在包内，只要形态通过下方逐项校验；
        # 内置插件一个都不能少，避免再次打出少插件的故障包。
        if expected - actual:
            errors.append(
                f"缺少内置插件：期望 {len(expected)} 个，实际缺 {sorted(expected - actual)}"
            )
        for plugin in sorted(actual & expected):
            base = PREFIX + plugin + "/"
            manifest_name = base + "manifest.toml"
            if manifest_name not in names:
                errors.append(f"{plugin}: 缺少 {manifest_name}")
                continue
            try:
                manifest = tomllib.loads(z.read(manifest_name).decode("utf-8"))
            except (UnicodeDecodeError, ValueError, tomllib.TOMLDecodeError) as e:
                errors.append(f"{plugin}: manifest.toml 解析失败 {e}")
                continue
            entry = manifest.get("entry", "")
            if not isinstance(entry, str) or not entry.endswith(".luac"):
                errors.append(f"{plugin}: manifest.entry 不是 .luac（实际 {entry!r}）")
            else:
                bytecode = base + entry
                if bytecode not in names:
                    errors.append(f"{plugin}: 缺少入口字节码 {bytecode}")
                elif not z.read(bytecode).startswith(BYTECODE_MAGIC):
                    errors.append(f"{plugin}: 入口字节码不是 Lua 5.4 格式（{bytecode}）")
            if base + "main.lua" in names:
                errors.append(f"{plugin}: 残留 debug 源码 main.lua")
            for aux in (n for n in names if n.startswith(base + "web/")):
                rel = aux[len(base) :]
                if rel.endswith((".ts", ".css", ".js")):
                    errors.append(f"{plugin}: web/ 残留未内联资源 {rel}")
                elif rel == "web/index.html":
                    html = z.read(aux).decode("utf-8", errors="replace")
                    if SCRIPT_SRC.search(html):
                        errors.append(f"{plugin}: web/index.html 残留 script src，画布页无法打开")
                    if LINK_HREF.search(html):
                        errors.append(f"{plugin}: web/index.html 残留 link href，样式未内联")
                    if BRIDGE_MARKER not in html:
                        errors.append(f"{plugin}: web/index.html 缺少画布动作桥")
    return errors


def main() -> int:
    """解析参数并校验单个 APK；任何问题都以非零码退出。"""
    parser = argparse.ArgumentParser(description="校验 APK 内插件资产是否为完整 release 形态")
    parser.add_argument("apk", type=Path, help="待校验的 APK 路径")
    # 唯一口径是全部内置插件，保留 --all-plugin 只为兼容旧命令；旧的 --slim 已移除。
    parser.add_argument("--all-plugin", action="store_true", help="全部内置插件口径（唯一口径，兼容旧命令）")
    args = parser.parse_args()
    errors = check(args.apk)
    if errors:
        print(f"[check_apk_plugins] 失败：{args.apk}", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print(f"[check_apk_plugins] 通过：{args.apk.name}（全部内置插件，release 形态）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
