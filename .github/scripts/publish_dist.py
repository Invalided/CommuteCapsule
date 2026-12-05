#!/usr/bin/env python3
"""把最新的正式版与测试版写入 dist 分支，供 jsDelivr 镜像分发。

dist 分支结构：
  stable.json   最新正式版（GitHub 上标记为最新、非预发布的 Release）
  beta.json     语义化版本最高的版本（含正式版与预发布版本）
  apk/          上述两个版本的安装包；不再被引用的旧安装包随提交删除

版本文件字段：version、versionCode、apk（相对 dist 根目录的路径）、sha256、size、notes、published。

每次运行都由 GitHub 上的 Release 列表重新生成，结果与运行次数无关；安装包从 Release 附件下载。
提交后请求 jsDelivr 刷新两个版本文件的缓存。不使用强制推送。

环境变量：GITHUB_REPOSITORY、GH_TOKEN（gh 命令使用）。
"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

REPO = os.environ["GITHUB_REPOSITORY"]
SEMVER = re.compile(r"^v?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$")


def sh(*args, cwd=None, check=True, capture=False):
    line = " ".join(args)
    token = os.environ.get("GH_TOKEN")
    print("+", line.replace(token, "***") if token else line, flush=True)
    r = subprocess.run(args, cwd=cwd, check=check, text=True, capture_output=capture)
    return r.stdout if capture else r.returncode


def semver_key(tag):
    """SemVer 2.0.0 优先级排序键；不符合格式返回 None"""
    m = SEMVER.match(tag)
    if not m:
        return None
    core = tuple(int(x) for x in m.group(1, 2, 3))
    pre = m.group(4)
    if not pre:
        return core + ((1,),)
    ids = []
    for p in pre.split("."):
        ids.append((0, int(p), "") if p.isdigit() else (1, 0, p))
    return core + ((0, tuple(ids)),)


def version_code(name):
    """与 app/build.gradle.kts 一致：(主*10000+次*100+修订)*100+阶段号"""
    m = SEMVER.match(name)
    a, b, c = (int(x) for x in m.group(1, 2, 3))
    pre = m.group(4) or ""
    stage = 99 if not pre else 0
    s = re.match(r"^(alpha|beta|rc)\.(\d+)$", pre)
    if s:
        stage = {"alpha": 0, "beta": 20, "rc": 60}[s.group(1)] + int(s.group(2))
    return (a * 10000 + b * 100 + c) * 100 + stage


def releases():
    out = sh("gh", "api", f"repos/{REPO}/releases?per_page=30", capture=True)
    result = []
    for r in json.loads(out):
        if r.get("draft"):
            continue
        tag = r["tag_name"]
        if semver_key(tag) is None:
            continue
        apk = next((a for a in r.get("assets", []) if a["name"].endswith(".apk")), None)
        if apk is None:
            continue
        result.append({"tag": tag, "name": tag.lstrip("v"), "pre": r.get("prerelease", False) or "-" in tag,
                       "apk": apk, "notes": (r.get("body") or "")[:600], "published": r.get("published_at", "")})
    return result


def main():
    rs = releases()
    if not rs:
        print("没有可发布的版本")
        return
    stable = max((r for r in rs if not r["pre"]), key=lambda r: semver_key(r["tag"]), default=None)
    beta = max(rs, key=lambda r: semver_key(r["tag"]))

    work = tempfile.mkdtemp()
    url = f"https://x-access-token:{os.environ['GH_TOKEN']}@github.com/{REPO}.git"
    exists = sh("git", "ls-remote", "--exit-code", "--heads", url, "dist", check=False, capture=False) == 0
    if exists:
        sh("git", "clone", "--depth", "1", "--branch", "dist", url, work)
    else:
        sh("git", "init", "-b", "dist", work)
        sh("git", "remote", "add", "origin", url, cwd=work)
        with open(os.path.join(work, "README.md"), "w", encoding="utf-8") as f:
            f.write("# dist\n\n此分支由发版流程自动生成，供 jsDelivr 镜像分发安装包与版本文件，请勿手动修改。\n")
    sh("git", "config", "user.name", "github-actions[bot]", cwd=work)
    sh("git", "config", "user.email", "41898282+github-actions[bot]@users.noreply.github.com", cwd=work)

    apk_dir = os.path.join(work, "apk")
    os.makedirs(apk_dir, exist_ok=True)
    keep = set()
    for channel, r in (("stable", stable), ("beta", beta)):
        path = os.path.join(work, f"{channel}.json")
        if r is None:
            if os.path.exists(path):
                os.remove(path)
            continue
        fname = r["apk"]["name"]
        dest = os.path.join(apk_dir, fname)
        if not os.path.exists(dest):
            tmp = tempfile.mkdtemp()
            sh("gh", "release", "download", r["tag"], "-R", REPO, "-p", fname, "-D", tmp)
            shutil.move(os.path.join(tmp, fname), dest)
        keep.add(fname)
        with open(dest, "rb") as f:
            data = f.read()
        if len(data) > 20 * 1024 * 1024:
            sys.exit(f"{fname} 超过 jsDelivr 的 20 MB 单文件上限")
        info = {
            "version": r["name"],
            "versionCode": version_code(r["name"]),
            "apk": f"apk/{fname}",
            "sha256": hashlib.sha256(data).hexdigest(),
            "size": len(data),
            "notes": r["notes"],
            "published": r["published"],
        }
        with open(path, "w", encoding="utf-8") as f:
            json.dump(info, f, ensure_ascii=False, indent=2)
            f.write("\n")
        print(f"{channel}: v{r['name']} sha256={info['sha256']}")
    for f in os.listdir(apk_dir):
        if f not in keep:
            os.remove(os.path.join(apk_dir, f))

    sh("git", "add", "-A", cwd=work)
    if sh("git", "diff", "--cached", "--quiet", cwd=work, check=False) == 0:
        print("dist 分支无变化")
    else:
        names = ", ".join(sorted({f"v{r['name']}" for r in (stable, beta) if r}))
        sh("git", "commit", "-m", f"发布镜像：{names}", cwd=work)
        sh("git", "push", "origin", "HEAD:dist", cwd=work)

    for name in ("stable.json", "beta.json"):
        purge = f"https://purge.jsdelivr.net/gh/{REPO}@dist/{name}"
        try:
            with urllib.request.urlopen(purge, timeout=30) as resp:
                print(purge, resp.status)
        except Exception as e:  # 刷新失败不影响发版，缓存最迟按 jsDelivr 规则自然过期
            print(f"::warning::jsDelivr 缓存刷新失败：{purge} {e}")


if __name__ == "__main__":
    main()
