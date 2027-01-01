#!/usr/bin/env python3
"""按根目录 build-config.toml 把本机模型与预置伙伴能力嵌入 APK assets 并生成运行时清单。

用途与边界：
- 普通构建默认 enabled = false，脚本只清空旧产物，不碰任何权重文件或密钥。
- 开启后按声明校验源文件字节数与 SHA-256，拷贝到 app/src/main/assets/embedded_models/，
  并写出 manifest.json 供应用启动时释放到 filesDir 并锁定为不可删除。
- build.local.toml 与环境变量可覆盖 api_key 与本机路径，避免真实密钥写进 Git；
  但一旦开启并打包，明文密钥会随 APK assets 分发，因此该包不应公开发布。
- 权重与 manifest 目录已被 .gitignore 排除，TOML 只存路径与校验锚点。
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import sys
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CONFIG = ROOT / "build-config.toml"
LOCAL_CONFIG = ROOT / "build.local.toml"
OUT = ROOT / "app" / "src" / "main" / "assets" / "embedded_models"
MANIFEST = OUT / "manifest.json"
KINDS = {"llm", "asr", "tts"}
FIXED_IDS = {"asr": "sensevoice", "tts": "kokoro"}
CAPABILITY_KEYS = (
    "vision",
    "web_search",
    "file_parsing",
    "speech_recognition",
    "speech_synthesis",
)


def die(message: str) -> None:
    """构建期配置错误直接失败，避免打出缺文件的半截包。"""
    print(f"[embedded-models] 错误：{message}", file=sys.stderr)
    raise SystemExit(1)


def load_toml(path: Path) -> dict:
    """读取 TOML；文件不存在时返回空字典。"""
    if not path.is_file():
        return {}
    with path.open("rb") as f:
        return tomllib.load(f)


def merge_by_id(base: list[dict], override: list[dict]) -> list[dict]:
    """按 id 合并列表，本地配置覆盖同 id 字段并追加新条目。"""
    result = [dict(item) for item in base]
    index = {str(item.get("id", "")): i for i, item in enumerate(result)}
    for item in override:
        mid = str(item.get("id", ""))
        if mid in index:
            result[index[mid]].update(item)
        else:
            index[mid] = len(result)
            result.append(dict(item))
    return result


def merged_config() -> dict:
    """合并 build-config.toml 与可选的 build.local.toml（本地优先）。"""
    base = load_toml(CONFIG)
    local = load_toml(LOCAL_CONFIG)
    merged = dict(base)
    merged["build"] = {**base.get("build", {}), **local.get("build", {})}
    base_embed = base.get("embed", {})
    local_embed = local.get("embed", {})
    merged["embed"] = {
        **base_embed,
        **local_embed,
        "models": merge_by_id(base_embed.get("models", []), local_embed.get("models", [])),
        "providers": merge_by_id(base_embed.get("providers", []), local_embed.get("providers", [])),
    }
    # 本地临时构建只想嵌入模型时，可清空继承的预置伙伴能力，避免打进无密钥的锁定服务
    if local.get("build", {}).get("clear_providers", False):
        merged["embed"]["providers"] = []
    return merged


def safe_rel(value: str, label: str) -> Path:
    """限制相对路径不能逃出目标根目录，也不允许盘符或绝对路径。"""
    p = Path(value)
    if p.is_absolute() or ".." in p.parts or not value.strip():
        die(f"{label} 必须是安全的相对路径：{value}")
    return p


def resolve_source(value: str) -> Path:
    """相对路径优先按 HANBAO_EMBED_ROOT 解析，未设置时相对仓库根。"""
    p = Path(value)
    if p.is_absolute():
        return p
    env_root = os.environ.get("HANBAO_EMBED_ROOT", "").strip()
    base = Path(env_root) if env_root else ROOT
    return (base / p).resolve()


def sha256_of(path: Path) -> str:
    """整文件 SHA-256，分块读避免一次性占用大内存。"""
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def check_file(src: Path, label: str, bytes_expect: int | None, sha_expect: str | None) -> dict:
    """校验单个源文件的存在性、字节数与可选摘要。"""
    if not src.is_file():
        die(f"{label} 不存在：{src}")
    size = src.stat().st_size
    if bytes_expect is not None and size != bytes_expect:
        die(f"{label} 字节数不匹配，期望 {bytes_expect}，实际 {size}：{src}")
    if sha_expect:
        actual = sha256_of(src)
        if actual.lower() != sha_expect.lower():
            die(f"{label} SHA-256 不匹配，期望 {sha_expect}，实际 {actual}：{src}")
    return {"bytes": size, "sha256": sha_expect or ""}


def copy_asset(src: Path, asset_rel: Path, target_rel: Path, meta: dict, entries: list) -> None:
    """拷贝单个文件到 assets，并追加一条运行时释放清单。"""
    dest = OUT / asset_rel
    dest.parent.mkdir(parents=True, exist_ok=True)
    if not dest.exists() or dest.stat().st_size != src.stat().st_size:
        shutil.copy2(src, dest)
    entries.append(
        {
            "asset": f"embedded_models/{asset_rel.as_posix()}",
            "target": target_rel.as_posix(),
            "bytes": meta["bytes"],
            "sha256": meta["sha256"],
        }
    )


def resolve_api_key(provider_id: str, configured: str) -> str:
    """环境变量优先于配置文件，避免把真实密钥留在仓库里。"""
    env_id = "HANBAO_EMBED_API_KEY_" + provider_id.upper().replace("-", "_")
    return (
        os.environ.get(env_id, "").strip()
        or os.environ.get("HANBAO_EMBED_API_KEY", "").strip()
        or configured.strip()
    )


def build_models(models: list[dict], default_model: str) -> tuple[list[dict], bool]:
    """校验并拷贝模型文件，返回运行时模型清单与默认模型是否合法。"""
    seen: set[str] = set()
    default_valid = False
    result = []
    for idx, item in enumerate(models):
        mid = str(item.get("id", "")).strip()
        kind = str(item.get("kind", "")).strip()
        if not mid or kind not in KINDS:
            die(f"第 {idx + 1} 条模型缺少 id 或 kind 非法：{mid!r} / {kind!r}")
        if mid in seen:
            die(f"模型 id 重复：{mid}")
        seen.add(mid)
        if kind in FIXED_IDS and mid != FIXED_IDS[kind]:
            die(f"kind = {kind} 的 id 必须是 {FIXED_IDS[kind]}，实际是 {mid}")

        files_entries: list[dict] = []
        if kind == "llm":
            source = resolve_source(str(item.get("source", "")))
            target = safe_rel(str(item.get("target", "")), f"{mid}.target")
            meta = check_file(source, mid, item.get("bytes"), item.get("sha256"))
            copy_asset(source, Path(mid) / target, target, meta, files_entries)
        else:
            source_dir = resolve_source(str(item.get("source_dir", "")))
            target_dir = safe_rel(str(item.get("target_dir", mid)), f"{mid}.target_dir")
            if not source_dir.is_dir():
                die(f"{mid} 的 source_dir 不存在：{source_dir}")
            for src in sorted(source_dir.rglob("*")):
                if not src.is_file() or src.suffix == ".part" or src.name.startswith("."):
                    continue
                rel = src.relative_to(source_dir)
                target = target_dir / rel
                meta = check_file(src, f"{mid}/{rel.as_posix()}", None, None)
                copy_asset(src, Path(mid) / rel, target, meta, files_entries)
            if not files_entries:
                die(f"{mid} 的 source_dir 下没有可嵌入文件：{source_dir}")

        result.append(
            {
                "id": mid,
                "kind": kind,
                "title": str(item.get("title", mid)),
                "files": files_entries,
            }
        )
        if kind == "llm" and mid == default_model:
            default_valid = True
    return result, default_valid


def build_providers(providers: list[dict]) -> list[dict]:
    """校验预置伙伴能力，返回写入清单的条目（含明文 apiKey）。"""
    seen: set[str] = set()
    result = []
    for idx, item in enumerate(providers):
        pid = str(item.get("id", "")).strip()
        if not pid or pid in seen:
            die(f"第 {idx + 1} 条预置伙伴能力缺少 id 或 id 重复：{pid!r}")
        seen.add(pid)
        name = str(item.get("name", "")).strip()
        base_url = str(item.get("baseUrl", "")).strip()
        model = str(item.get("model", "")).strip()
        if not name or not base_url or not model:
            die(f"预置伙伴能力 {pid} 缺少 name / baseUrl / model")
        api_key = resolve_api_key(pid, str(item.get("api_key", "")))
        if not api_key and not bool(item.get("allow_empty_key", False)):
            die(
                f"预置伙伴能力 {pid} 缺少 api_key；请写进 build.local.toml 或设置 "
                "HANBAO_EMBED_API_KEY 环境变量，或显式 allow_empty_key = true"
            )
        caps = item.get("capabilities", {})
        if not isinstance(caps, dict):
            die(f"预置伙伴能力 {pid} 的 capabilities 必须是表")
        result.append(
            {
                "id": pid,
                "name": name,
                "protocol": str(item.get("protocol", "OPENAI_COMPATIBLE")),
                "baseUrl": base_url,
                "model": model,
                "apiKey": api_key,
                "maxOutputTokens": int(item.get("max_output_tokens", 2048)),
                "isDefault": bool(item.get("is_default", False)),
                "capabilities": {k: bool(caps.get(k, False)) for k in CAPABILITY_KEYS},
            }
        )
    return result


def main() -> None:
    """读取配置、清理旧产物、按需生成嵌入清单。"""
    if not CONFIG.is_file():
        if OUT.exists():
            shutil.rmtree(OUT)
        print("[embedded-models] 未找到 build-config.toml，跳过")
        return

    cfg = merged_config()
    build = cfg.get("build", {})
    if not build.get("enabled", False):
        if OUT.exists():
            shutil.rmtree(OUT)
        print("[embedded-models] 未启用嵌入（build.enabled = false），已清理旧产物")
        return

    embed = cfg.get("embed", {})
    models_raw = embed.get("models", [])
    providers_raw = embed.get("providers", [])
    if not models_raw and not providers_raw:
        die("build.enabled = true 但 [embed.models] 与 [embed.providers] 均为空")

    default_model = str(build.get("default_model", "") or "")
    models, default_valid = build_models(models_raw, default_model)
    if default_model and not default_valid:
        die(f"default_model = {default_model} 未匹配任何 kind = llm 的嵌入模型")
    providers = build_providers(providers_raw)

    if MANIFEST.exists():
        MANIFEST.unlink()
    manifest = {
        "version": 1,
        "defaultModel": default_model,
        "models": models,
        "providers": providers,
    }
    OUT.mkdir(parents=True, exist_ok=True)
    MANIFEST.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    total_bytes = sum(f["bytes"] for m in models for f in m["files"])
    print(
        f"[embedded-models] 已嵌入 {len(models)} 项模型配置（{total_bytes / 1024 / 1024:.1f} MB）"
        f"与 {len(providers)} 项预置伙伴能力，默认模型：{default_model or '无'}"
    )
    if any(p["apiKey"] for p in providers):
        print("[embedded-models] 警告：清单含明文 API Key，此包为敏感构建，请不要分发")


if __name__ == "__main__":
    main()
