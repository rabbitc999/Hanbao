# -*- coding: utf-8 -*-
"""构建两种插件配比的 release APK，并发布成 GitHub Release。

本机没有 gh CLI，但 Git 凭据管理器里存着能推 origin 的 token，
所以走 `git credential fill` 取凭据 + GitHub REST API，不需要额外配置。

发行分两类，每个 Release 同时上传两个 APK 资产：
- `Hanbao-<版本>.apk`：主包，含主仓全部 4 个内置插件（联网搜索 / 纪念日 / 五子棋 / language-boost）；
- `Hanbao-<版本>-all-plugin.apk`：与主包插件内容一致，仅文件名后缀不同。

理科人设与工具箱、出行服务已拆成独立仓库 StemHanbaoPlugins 与 TravelHanbaoPlugins，
在 build-config.toml 的 [[build.plugin_repos]] 里填 GitHub Release 链接即可按需打进 APK。

脚本会自己按两种口径各构建一次（发版前默认会先跑一遍 CI 门禁，失败直接停止，不建议跳过）。
语音识别优先本地 SenseVoice（模型由应用内按需下载），未下载时回退角色耳朵选定的在线服务商；发行包不附带本地识别权重。
必须先把改动提交并推到 origin：tag 会落在当时远端默认分支的提交上。

用法：
    python tools/release.py --tag v1.0.0 --notes-file tools/out/notes.md --dry-run
    python tools/release.py --tag v1.0.0 --name "v1.0.0 首个正式版" --notes-file tools/out/notes.md

    # 紧急情况才跳过门禁；正常发布不要加
    python tools/release.py --tag v1.0.0 --notes-file tools/out/notes.md --skip-gate

--dry-run 会校验：CI 门禁、凭据能不能用、两种 APK 能否构建出来、tag 与 versionName 口径对不对，
但不创建任何远端东西。
"""

import argparse
import json
import mimetypes
import os
import re
import shutil
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOLS = os.path.dirname(os.path.abspath(__file__))
API = "https://api.github.com"
UA = "Hanbao-release/1.0"

# 两类发行版：主包与带 -all-plugin 后缀的完整包，插件内容一致（主仓内置插件全量打包）。
# suffix 同时决定 APK 资产名与临时文件名后缀。
VARIANTS = (
    {"key": "partial", "label": "主包", "all_plugin": False, "suffix": ""},
    {
        "key": "all-plugin",
        "label": "完整包",
        "all_plugin": True,
        "suffix": "-all-plugin",
    },
)
# 先构建完整包再构建主包：两个口径插件内容一致（全部内置插件），最后一次 build_plugins
# 落在工作区的 assets 也是全量资产，发版后直接跑 Gradle 不会漏插件。
BUILD_ORDER = (VARIANTS[1], VARIANTS[0])


def git(*args):
    """在项目根执行一条 git 命令，返回去掉首尾空白的标准输出。"""
    return subprocess.run(
        ["git", "-C", ROOT] + list(args), capture_output=True, text=True, check=True
    ).stdout.strip()


def token():
    """从 Git 凭据管理器取 github.com 的密码（就是能推 origin 的那个 token）。"""
    p = subprocess.run(
        ["git", "credential", "fill"],
        input="protocol=https\nhost=github.com\n\n",
        capture_output=True,
        text=True,
    )
    cred = dict(l.split("=", 1) for l in p.stdout.strip().splitlines() if "=" in l)
    tok = cred.get("password", "")
    if not tok:
        raise SystemExit(
            "拿不到 GitHub 凭据：git push 能用的话这里才有；" "否则请手动在网页上发布。"
        )
    return tok


def repo_slug():
    """从 origin 远程地址解析出 GitHub 的 owner/repo 标识。"""
    url = git("remote", "get-url", "origin")
    m = re.search(r"github\.com[:/]([^/]+)/([^/.]+)", url)
    if not m:
        raise SystemExit("origin 不是 GitHub 仓库：%s" % url)
    return "%s/%s" % (m.group(1), m.group(2))


def apk_path():
    """返回 Gradle 最近一次产出的 release APK 路径；文件不存在时退出并报错。"""
    p = os.path.join(
        ROOT, "app", "build", "outputs", "apk", "release", "app-release.apk"
    )
    if not os.path.exists(p):
        raise SystemExit("找不到 %s，先确认 Gradle assembleRelease 是否成功" % p)
    return p


def build_meta():
    """从构建元数据读取版本名，供校验 tag 与生成 APK 资产名使用。"""
    p = os.path.join(
        ROOT, "app", "build", "outputs", "apk", "release", "output-metadata.json"
    )
    with open(p, encoding="utf-8") as fp:
        el = json.load(fp)["elements"][0]
    return el["versionName"]


def tag_matches(tag, name):
    """校验 tag 为三段式 vX.Y.Z，且去掉前缀 v 后与 APK 的 versionName 完全一致。"""
    return bool(re.fullmatch(r"v\d+\.\d+\.\d+", tag)) and tag[1:] == name


def run_cmd(cmd, env=None):
    """在项目根执行构建命令，失败时带完整命令退出。"""
    text = [str(x) for x in cmd]
    print("+ " + " ".join(text), flush=True)
    rc = subprocess.run(text, cwd=ROOT, env=env).returncode
    if rc != 0:
        raise SystemExit("命令执行失败（退出码 %s）：%s" % (rc, " ".join(text)))


def java_env():
    """准备带 JAVA_HOME 的构建环境；复用门禁脚本的 JDK 解析口径。"""
    sys.path.insert(0, TOOLS)
    import ci_gate  # noqa: E402  （延迟导入，避免 --help 也依赖门禁模块）

    return ci_gate.java_env(ci_gate.resolve_java_home())


def build_variant(variant, env):
    """按指定插件配比构建一次 release APK，返回临时副本路径与构建版本号。"""
    print("\n== 构建%s ==" % variant["label"], flush=True)
    cmd = [sys.executable, os.path.join(TOOLS, "build_plugins.py"), "release"]
    if variant["all_plugin"]:
        cmd.append("--all-plugin")
    run_cmd(cmd)
    gradle = os.path.join(ROOT, "gradlew.bat" if os.name == "nt" else "gradlew")
    run_cmd([gradle, ":app:assembleRelease", "--offline", "--console=plain"], env=env)
    version_name = build_meta()
    out_dir = os.path.join(ROOT, ".tmp-build", "release-apk")
    os.makedirs(out_dir, exist_ok=True)
    dest = os.path.join(out_dir, "app-release%s.apk" % variant["suffix"])
    shutil.copyfile(apk_path(), dest)
    print("已产出：%s (%.1f MB)" % (dest, os.path.getsize(dest) / 1048576), flush=True)
    return dest, version_name


def call(url, tok, method="GET", body=None, ctype="application/json", raw=None):
    """调用 GitHub API，返回 (HTTP 状态码, 解析后的 JSON)；body/raw 为请求体。"""
    headers = {
        "Authorization": "Bearer " + tok,
        "Accept": "application/vnd.github+json",
        "User-Agent": UA,
    }
    data = None
    if raw is not None:
        data = raw
        headers["Content-Type"] = ctype
    elif body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=180) as r:
            return r.status, json.loads(r.read().decode("utf-8") or "{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode("utf-8") or "{}")


def main():
    """构建部分插件 / 全插件两种 APK 并发布 GitHub Release；--dry-run 时不实际发布。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("--tag", required=True)
    ap.add_argument("--name", default="")
    ap.add_argument("--notes-file", default="")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument(
        "--skip-gate",
        action="store_true",
        help="跳过发布前 CI 门禁（仅紧急情况；正常发布不要用）",
    )
    args = ap.parse_args()

    if not args.skip_gate:
        print("== CI 门禁 ==")
        gate = os.path.join(TOOLS, "ci_gate.py")
        rc = subprocess.run([sys.executable, gate]).returncode
        if rc != 0:
            raise SystemExit(
                "CI 门禁未通过，已停止发布；先在本地修到 python tools/ci_gate.py 全绿"
            )

    slug = repo_slug()
    tok = token()
    status, me = call(API + "/user", tok)
    if status != 200:
        raise SystemExit("凭据无效（HTTP %s）：%s" % (status, me))
    print("凭据      : ok (%s)" % me.get("login"))

    # 每种插件配比各打一次包；两份包版本号必须一致。
    env = java_env()
    built = {}
    versions = set()
    for variant in BUILD_ORDER:
        path, version_name = build_variant(variant, env)
        built[variant["key"]] = path
        versions.add(version_name)
    if len(versions) != 1:
        raise SystemExit("两次构建的 versionName 不一致：%s" % sorted(versions))
    name = versions.pop()

    notes = ""
    if args.notes_file:
        with open(args.notes_file, encoding="utf-8") as fp:
            notes = fp.read().strip()

    tag_version = args.tag.lstrip("v")
    print("\n仓库      : %s" % slug)
    print("version   : %s" % name)
    print("tag       : %s" % args.tag)
    for variant in VARIANTS:
        path = built[variant["key"]]
        print(
            "APK(%s): %s (%.1f MB)"
            % (variant["label"], path, os.path.getsize(path) / 1048576)
        )
    if not tag_matches(args.tag, name):
        raise SystemExit(
            "tag 不符合发布口径：%s vs versionName %s（tag 去 v 后须与 versionName 一致）"
            % (args.tag, name)
        )

    status, rel = call("%s/repos/%s/releases/tags/%s" % (API, slug, args.tag), tok)
    if status == 200:
        print("已存在同名 release：%s（改用 PATCH 或换 tag）" % rel.get("html_url"))

    if args.dry_run:
        print("dry-run：校验通过，未创建任何东西")
        return

    # 1) 建 release（先不挂资产）
    body = {
        "tag_name": args.tag,
        "name": args.name or args.tag,
        "body": notes,
        "draft": False,
        "prerelease": False,
    }
    if status == 200:
        # tag 已存在时 GitHub 不允许改 target_commitish（会返回 422），只更新标题与说明。
        status, rel = call(
            "%s/repos/%s/releases/%s" % (API, slug, rel["id"]),
            tok,
            method="PATCH",
            body=body,
        )
    else:
        status, rel = call(
            "%s/repos/%s/releases" % (API, slug), tok, method="POST", body=body
        )
    if status not in (200, 201):
        raise SystemExit("创建 release 失败（HTTP %s）：%s" % (status, rel))
    print("release   : %s" % rel["html_url"])

    # 2) 上传两种 APK 资产；重发同 tag 时先删掉同名旧资产，避免 422。
    upload_url = rel["upload_url"].split("{")[0]
    existing_assets = {a["name"]: a["id"] for a in rel.get("assets", [])}
    ctype = (
        mimetypes.guess_type(built["partial"])[0]
        or "application/vnd.android.package-archive"
    )
    for variant in VARIANTS:
        path = built[variant["key"]]
        # 资产名跟 tag 去 v 后的串走：Hanbao-1.0.0.apk 与 Hanbao-1.0.0-all-plugin.apk。
        asset_name = "Hanbao-%s%s.apk" % (tag_version, variant["suffix"])
        if asset_name in existing_assets:
            del_status, _ = call(
                "%s/repos/%s/releases/assets/%s"
                % (API, slug, existing_assets[asset_name]),
                tok,
                method="DELETE",
            )
            if del_status not in (200, 204):
                raise SystemExit(
                    "删除旧资产失败（HTTP %s）：%s" % (del_status, asset_name)
                )
        with open(path, "rb") as fp:
            payload = fp.read()
        status, asset = call(
            "%s?name=%s" % (upload_url, urllib.parse.quote(asset_name)),
            tok,
            method="POST",
            ctype=ctype,
            raw=payload,
        )
        if status not in (200, 201):
            raise SystemExit(
                "上传 %s 失败（HTTP %s）：%s" % (asset_name, status, asset)
            )
        print(
            "asset     : %s (%.1f MB)"
            % (asset["browser_download_url"], asset["size"] / 1048576)
        )


if __name__ == "__main__":
    main()
