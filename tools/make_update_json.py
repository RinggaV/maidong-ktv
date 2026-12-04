#!/usr/bin/env python3
"""生成 `update.json` —— App 内「检查更新」读取的描述文件。

由 CI（`.github/workflows/build-instabox.yml`，`publish=release`）调用；
本地也可以直接跑，用来核对将要发布的内容。

为什么需要它：App 以前直连 `api.github.com` 取最新 Release，国内网络经常超时或被限流。
改成读一个约 1KB 的静态描述文件后，就可以和小文件一样走镜像代理，并且能校验 APK 的
大小与 sha256。

字段
----
version / versionCode : 与 app/build.gradle 一致（App 优先用 versionCode 判断新旧）
tag / apk / url       : APK 的固定下载地址（版本化 Release 的附件）
size / sha256         : App 下载后校验；代理即使不可信也换不掉包
notes                 : Release 说明（纯文本，App 弹窗直接显示）
publishedAt           : 生成时间（UTC）
"""

import argparse
import datetime
import hashlib
import json
import os
import sys


def sha256_of(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description="生成 App 更新描述文件 update.json")
    parser.add_argument("--version", required=True, help="versionName，例如 1.6.4")
    parser.add_argument("--code", required=True, type=int, help="versionCode，例如 47")
    parser.add_argument("--tag", required=True, help="Release tag，例如 v1.6.4")
    parser.add_argument("--apk", required=True, help="APK 文件路径")
    parser.add_argument("--notes-file", default="", help="Release 说明文件（UTF-8）")
    parser.add_argument("--repo", default="RinggaV/maidong-ktv", help="GitHub 仓库")
    parser.add_argument("--base-url", default="", help="覆盖下载地址前缀（默认 GitHub Release）")
    parser.add_argument("--out", required=True, help="输出文件路径")
    args = parser.parse_args()

    if not os.path.isfile(args.apk):
        print(f"[update.json] APK 不存在: {args.apk}", file=sys.stderr)
        return 2

    apk_name = os.path.basename(args.apk)
    size = os.path.getsize(args.apk)
    digest = sha256_of(args.apk)

    notes = ""
    if args.notes_file and os.path.isfile(args.notes_file):
        with open(args.notes_file, encoding="utf-8") as handle:
            notes = handle.read().strip()

    base = args.base_url.rstrip("/") or f"https://github.com/{args.repo}/releases/download"

    payload = {
        "version": args.version.lstrip("v"),
        "versionCode": args.code,
        "tag": args.tag,
        "apk": apk_name,
        "size": size,
        "sha256": digest,
        "url": f"{base}/{args.tag}/{apk_name}",
        "title": f"麦动KTV V{args.version.lstrip('v')}",
        "notes": notes,
        "publishedAt": datetime.datetime.now(datetime.timezone.utc)
        .replace(microsecond=0)
        .isoformat()
        .replace("+00:00", "Z"),
    }

    with open(args.out, "w", encoding="utf-8", newline="\n") as handle:
        json.dump(payload, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    print(f"[update.json] {args.out}")
    print(f"  version={payload['version']} code={payload['versionCode']} "
          f"size={size} sha256={digest[:16]}…")
    print(f"  url={payload['url']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
