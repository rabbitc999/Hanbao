#!/usr/bin/env python3
"""把仓库根目录 prompt/ 下的提示词模板同步到 Android 与 CLI 两端。

用法（在仓库任意目录）：
    python tools/sync_prompts.py          # 同步：复制 prompt/*.tmpl 到两端
    python tools/sync_prompts.py --check  # 只校验：两端与源不一致时返回非零

提示词唯一真相源是仓库根目录的 prompt/；app/src/main/assets/prompts/ 与
cli/prompts/ 都是构建产物，由本脚本生成、不入库。三处入口会自动调用：
Android 由 app/build.gradle.kts 的 syncPrompts 挂到 preBuild（复制到 assets/prompts），
CLI 由 cli/build.rs 在 cargo 编译前执行，
一键构建脚本 build.sh / build.ps1 在开始阶段显式同步一次。

脚本幂等：目标文件内容与源一致时不重写，避免无谓刷新 mtime 触发重编。
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "prompt"
TARGETS = (
    ("Android", ROOT / "app" / "src" / "main" / "assets" / "prompts"),
    ("CLI", ROOT / "cli" / "prompts"),
)


def source_files() -> dict[str, bytes]:
    """读取真相源目录里的全部 .tmpl 模板，返回 文件名 -> 字节内容。"""
    if not SOURCE.is_dir():
        raise SystemExit(f"缺少提示词源目录：{SOURCE}")
    files = {
        path.name: path.read_bytes()
        for path in sorted(SOURCE.glob("*.tmpl"))
        if path.is_file()
    }
    if not files:
        raise SystemExit(f"提示词源目录为空：{SOURCE}")
    return files


def sync() -> int:
    """把源模板同步到全部目标目录，返回实际写入或删除的文件数。"""
    files = source_files()
    changed = 0
    for _, target in TARGETS:
        target.mkdir(parents=True, exist_ok=True)
        # 先删除目标里源目录已不存在的旧模板，保证删除操作也能传播到两端。
        for stale in sorted(target.glob("*.tmpl")):
            if stale.name not in files:
                stale.unlink()
                changed += 1
        for name, content in files.items():
            path = target / name
            if path.is_file() and path.read_bytes() == content:
                continue
            path.write_bytes(content)
            changed += 1
    return changed


def drift() -> list[str]:
    """列出两端与源不一致的条目；空列表表示三处完全一致。"""
    files = source_files()
    problems: list[str] = []
    for label, target in TARGETS:
        if not target.is_dir():
            problems.append(f"{label}: 目标目录不存在 {target}")
            continue
        existing = {path.name for path in target.glob("*.tmpl") if path.is_file()}
        for name in sorted(set(files) - existing):
            problems.append(f"{label}: 缺少 {name}")
        for name in sorted(existing - set(files)):
            problems.append(f"{label}: 多出 {name}")
        for name in sorted(set(files) & existing):
            if (target / name).read_bytes() != files[name]:
                problems.append(f"{label}: 内容不一致 {name}")
    return problems


def main() -> int:
    """命令行入口：默认同步，--check 只校验不写入。"""
    parser = argparse.ArgumentParser(description="同步 prompt/ 提示词模板到 Android 与 CLI")
    parser.add_argument("--check", action="store_true", help="只校验两端是否与源一致")
    parser.add_argument("--quiet", action="store_true", help="成功时不打印摘要")
    args = parser.parse_args()

    if args.check:
        problems = drift()
        if problems:
            print("提示词未同步：", file=sys.stderr)
            for item in problems:
                print(f"  - {item}", file=sys.stderr)
            print("请运行 python tools/sync_prompts.py 后重试", file=sys.stderr)
            return 1
        if not args.quiet:
            count = len(source_files())
            print(f"提示词已同步：{count} 个模板，两端一致")
        return 0

    changed = sync()
    problems = drift()
    if problems:
        print("提示词同步后仍不一致：", file=sys.stderr)
        for item in problems:
            print(f"  - {item}", file=sys.stderr)
        return 1
    if not args.quiet:
        count = len(source_files())
        action = f"更新 {changed} 个文件" if changed else "无需变更"
        print(f"提示词同步完成：{count} 个模板 -> Android / CLI（{action}）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
