#!/usr/bin/env python3
"""按 build-config.toml 声明从 GitHub 附加插件仓库拉取 release zip 并校验。

主仓默认不内置可独立分发的插件；需要打出带理科人设或出行服务的 APK 时，
在 build-config.toml 或被忽略的 build.local.toml 里声明 [[build.plugin_repos]]，
构建期由 tools/build_plugins.py 调用本脚本把插件合并进 assets/plugins/。

每条配置支持两种写法：
  url = "https://github.com/owner/repo/releases/download/v1.0.0/Plugin-1.0.0.zip"
  repo = "owner/repo"                       # 取最新 release 中名字含 repo 的 zip 资产
  tag = "v1.0.0"                            # 与 repo 搭配锁定版本
  sha256 = "..."                            # 可选，校验下载包完整性
  enabled = false                           # 可选，默认 true

下载结果按 URL 摘要缓存到 .tmp-build/extra-plugin-cache/，避免每次构建重复联网。
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import sys
import tomllib
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from urllib.parse import urlparse

ROOT = Path(__file__).resolve().parent.parent
CONFIG = ROOT / "build-config.toml"
LOCAL_CONFIG = ROOT / "build.local.toml"
CACHE = ROOT / ".tmp-build" / "extra-plugin-cache"
EXTRACT = ROOT / ".tmp-build" / "extra-plugins"
BYTECODE_MAGIC = b"\x1bLuaT"
ALLOWED_HOSTS = frozenset({"github.com", "objects.githubusercontent.com", "api.github.com"})
UA = "Hanbao-extra-plugin-sync"


def load_repos() -> list[dict]:
    """合并主配置与本地配置中的 [[build.plugin_repos]]，按 url 去重。"""
    repos: list[dict] = []
    for path in (CONFIG, LOCAL_CONFIG):
        if not path.is_file():
            continue
        data = tomllib.loads(path.read_text(encoding="utf-8"))
        repos.extend(data.get("build", {}).get("plugin_repos", []))
    result: list[dict] = []
    seen: set[str] = set()
    for item in repos:
        if not isinstance(item, dict) or item.get("enabled", True) is False:
            continue
        key = item.get("url") or item.get("repo") or ""
        if not key or key in seen:
            continue
        seen.add(key)
        result.append(item)
    return result


def github_headers() -> dict:
    """构造 GitHub API 请求头，可选使用 GITHUB_TOKEN 提升限速。"""
    headers = {"Accept": "application/vnd.github+json", "User-Agent": UA}
    token = os.environ.get("GITHUB_TOKEN", "").strip()
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return headers


def resolve_repo_url(item: dict) -> str:
    """把 repo/tag 形式解析为 GitHub Release 的 zip 资产直链，网络或响应异常给出中文报错。"""
    repo = str(item.get("repo", "")).strip()
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo):
        raise SystemExit(f"附加插件仓库 repo 格式非法：{repo}")
    tag = str(item.get("tag", "")).strip()
    path = f"/repos/{repo}/releases/tags/{tag}" if tag else f"/repos/{repo}/releases/latest"
    try:
        req = urllib.request.Request("https://api.github.com" + path, headers=github_headers())
        with urllib.request.urlopen(req, timeout=30) as resp:
            release = json.load(resp)
    except urllib.error.HTTPError as e:
        raise SystemExit(f"查询附加插件仓库 {repo} 的 Release 失败（HTTP {e.code}）：{e.reason}")
    except urllib.error.URLError as e:
        raise SystemExit(f"查询附加插件仓库 {repo} 的 Release 失败：{e.reason}")
    except (TimeoutError, OSError) as e:
        raise SystemExit(f"查询附加插件仓库 {repo} 的 Release 超时或网络异常：{e}")
    except json.JSONDecodeError as e:
        raise SystemExit(f"附加插件仓库 {repo} 的 Release 响应解析失败：{e}")
    short = repo.split("/", 1)[1]
    assets = [
        a for a in release.get("assets", [])
        if str(a.get("name", "")).lower().endswith(".zip") and short.lower() in str(a.get("name", "")).lower()
    ]
    if not assets:
        assets = [a for a in release.get("assets", []) if str(a.get("name", "")).lower().endswith(".zip")]
    if not assets:
        raise SystemExit(f"附加插件仓库 {repo} 的 release {tag or 'latest'} 没有 zip 资产")
    return str(assets[0]["browser_download_url"])


def sha_matches(digest: str, expected_sha: str) -> bool:
    """比对 SHA-256；没有配置期望值时视为通过。"""
    expected = expected_sha.strip().lower()
    return not expected or digest.lower() == expected


def download(url: str, expected_sha: str) -> Path:
    """下载并缓存 zip，校验主机白名单与可选 SHA-256；缓存命中也要先过校验。"""
    parsed = urlparse(url)
    if parsed.scheme != "https" or parsed.hostname not in ALLOWED_HOSTS or parsed.username or parsed.password:
        raise SystemExit(f"附加插件地址只允许 HTTPS GitHub 链接且不能带凭证：{url}")
    CACHE.mkdir(parents=True, exist_ok=True)
    cached = CACHE / (hashlib.sha256(url.encode("utf-8")).hexdigest()[:16] + ".zip")
    if cached.is_file():
        cached_digest = hashlib.sha256(cached.read_bytes()).hexdigest()
        if sha_matches(cached_digest, expected_sha):
            return cached
        # 旧缓存与当前 sha256 配置不符时丢弃重下，避免校验被缓存短路绕过。
        print(f"[extra-plugins] 缓存 SHA-256 与配置不一致，重新下载 {url}", file=sys.stderr)
        cached.unlink()
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            blob = resp.read()
    except urllib.error.HTTPError as e:
        raise SystemExit(f"下载附加插件失败（HTTP {e.code}）：{url}")
    except urllib.error.URLError as e:
        raise SystemExit(f"下载附加插件失败：{url}（{e.reason}）")
    except (TimeoutError, OSError) as e:
        raise SystemExit(f"下载附加插件超时或网络异常：{url}（{e}）")
    if not blob.startswith(b"PK\x03\x04"):
        raise SystemExit(f"附加插件下载内容不是 zip：{url}")
    digest = hashlib.sha256(blob).hexdigest()
    if not sha_matches(digest, expected_sha):
        raise SystemExit(f"附加插件 SHA-256 不匹配：{url}（实际 {digest}）")
    cached.write_bytes(blob)
    print(f"[extra-plugins] 已缓存 {url}（{len(blob)} bytes）")
    return cached


def extract(zip_path: Path, dest: Path) -> Path:
    """解压 zip 到独立目录并定位 manifest.toml 所在根，拒绝路径逃逸。"""
    if dest.exists():
        shutil.rmtree(dest)
    dest.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path) as z:
        for entry in z.infolist():
            name = entry.filename
            if name.startswith("/") or ".." in name.split("/") or "\\" in name:
                raise SystemExit(f"附加插件 zip 含非法路径：{name}")
            target = dest / name
            if entry.is_dir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(z.read(entry))
    manifest = dest / "manifest.toml"
    if manifest.is_file():
        return dest
    for child in sorted(dest.iterdir()):
        if child.is_dir() and (child / "manifest.toml").is_file():
            return child
    raise SystemExit(f"附加插件 zip 里找不到 manifest.toml：{zip_path.name}")


def verify_release(plugin_dir: Path) -> str:
    """校验解压后的插件确为 release 形态，返回插件 id。"""
    manifest = tomllib.loads((plugin_dir / "manifest.toml").read_text(encoding="utf-8"))
    plugin_id = str(manifest.get("id", ""))
    if not re.fullmatch(r"[A-Za-z0-9._-]+", plugin_id):
        raise SystemExit(f"附加插件 id 非法：{plugin_id!r}")
    entry = str(manifest.get("entry", ""))
    if not entry.endswith(".luac") or not (plugin_dir / entry).is_file():
        raise SystemExit(f"附加插件 {plugin_id} 缺少入口字节码 {entry}")
    if not (plugin_dir / entry).read_bytes().startswith(BYTECODE_MAGIC):
        raise SystemExit(f"附加插件 {plugin_id} 的入口字节码不是 Lua 5.4 格式")
    if (plugin_dir / "main.lua").is_file():
        raise SystemExit(f"附加插件 {plugin_id} 残留 debug 源码 main.lua")
    web = plugin_dir / "web"
    if web.is_dir():
        for aux in web.iterdir():
            if aux.name != "index.html":
                raise SystemExit(f"附加插件 {plugin_id} 的 web/ 残留未内联资源 {aux.name}")
    return plugin_id


def fetch_all() -> list[Path]:
    """拉取全部已启用的附加插件，返回校验通过的插件目录列表。"""
    repos = load_repos()
    if not repos:
        return []
    EXTRACT.mkdir(parents=True, exist_ok=True)
    results: list[Path] = []
    for index, item in enumerate(repos):
        url = str(item.get("url") or "").strip() or resolve_repo_url(item)
        zip_path = download(url, str(item.get("sha256") or ""))
        dest = EXTRACT / f"repo-{index}"
        plugin_dir = extract(zip_path, dest)
        plugin_id = verify_release(plugin_dir)
        final = EXTRACT / plugin_id
        if final.exists():
            shutil.rmtree(final)
        shutil.copytree(plugin_dir, final)
        print(f"[extra-plugins] 已就绪 {plugin_id}（来自 {url}）")
        results.append(final)
    return results


def main() -> int:
    """命令行入口，供单独排查附加插件配置使用。"""
    dirs = fetch_all()
    print(f"[extra-plugins] 共 {len(dirs)} 个附加插件")
    return 0


if __name__ == "__main__":
    sys.exit(main())
