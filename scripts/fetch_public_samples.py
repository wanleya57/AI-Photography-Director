"""从 Wikimedia Commons 抓取 CC0 / 公有领域人像，用于**内部管线验证**（不是授权样张）。

为什么要这个脚本：
  C01 的真实样张必须由 A 提供并带被摄者同意记录，团队拿不到之前，
  MediaPipe 与 C04 属性只在合成图上跑过。公开许可照片可以让管线在**真实照片**上
  跑一遍，把"能不能跑"和"准不准"分开：前者可验证，后者仍 NOT_RUN。

硬约束：
  - 只接受 CC0 / Public domain（无署名义务、无 share-alike），来源与许可逐张记录；
  - 图片只落到 data/public/（.gitignore 屏蔽），**永不入库**；
  - 不得用于演示、宣传或任何对外材料：这些是被摄者未同意的真实人像；
  - 每张图片的 SHA256、来源页、许可、作者写进 manifest，可追溯、可替换、可删除。

用法：
    python scripts/fetch_public_samples.py --out-dir data/public --limit 12
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

API = "https://commons.wikimedia.org/w/api.php"
UA = "AIPhotographyDirector-research/0.1 (internal validation; contact: team)"
ALLOWED_LICENSE_PREFIXES = ("cc0", "public domain", "pd-")
ALLOWED_LICENSE_EXACT = {"cc0", "public domain", "public domain mark 1.0", "cc-zero"}

# 关键词覆盖：全身 / 半身 / 多人 / 无人物（负样本）
QUERIES = [
    "full body portrait standing",
    "man standing full length",
    "woman standing full length",
    "portrait photograph shoulders",
    "people group outdoor",
    "landscape no people",
]


def api_get(params: dict) -> dict:
    params = {**params, "format": "json", "formatversion": "2"}
    url = API + "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def license_ok(short_name: str) -> bool:
    s = (short_name or "").strip().lower()
    if not s:
        return False
    if s in ALLOWED_LICENSE_EXACT:
        return True
    return any(s.startswith(p) for p in ALLOWED_LICENSE_PREFIXES)


def search_files(query: str, limit: int) -> list[str]:
    data = api_get(
        {
            "action": "query",
            "list": "search",
            "srsearch": f"{query} filetype:bitmap",
            "srnamespace": "6",
            "srlimit": str(limit),
        }
    )
    return [hit["title"] for hit in data.get("query", {}).get("search", [])]


def file_info(title: str) -> dict | None:
    data = api_get(
        {
            "action": "query",
            "titles": title,
            "prop": "imageinfo",
            "iiprop": "url|extmetadata|size|sha1|user",
            "iiurlwidth": "900",
        }
    )
    pages = data.get("query", {}).get("pages", [])
    if not pages or "imageinfo" not in pages[0]:
        return None
    info = pages[0]["imageinfo"][0]
    meta = info.get("extmetadata", {})
    return {
        "title": pages[0]["title"],
        "url": info.get("thumburl") or info.get("url"),
        "page": info.get("descriptionurl"),
        "width": info.get("width"),
        "height": info.get("height"),
        "license": (meta.get("LicenseShortName", {}).get("value") or "").strip(),
        "artist": (meta.get("Artist", {}).get("value") or "").strip(),
        "credit": (meta.get("Credit", {}).get("value") or "").strip(),
        "uploader": info.get("user", ""),
        "sha1": info.get("sha1", ""),
    }


def download(url: str, dst: Path) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=60) as resp:
        blob = resp.read()
    dst.write_bytes(blob)
    return hashlib.sha256(blob).hexdigest()


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out-dir", default="data/public")
    ap.add_argument("--manifest", default="experiments/manifests/public_samples.csv")
    ap.add_argument("--limit", type=int, default=12)
    ap.add_argument("--per-query", type=int, default=6)
    args = ap.parse_args(argv)

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = Path(args.manifest)
    manifest_path.parent.mkdir(parents=True, exist_ok=True)

    rows: list[dict] = []
    seen: set[str] = set()
    for query in QUERIES:
        if len(rows) >= args.limit:
            break
        try:
            titles = search_files(query, args.per_query)
        except Exception as exc:  # noqa: BLE001
            print(f"[WARN] search failed for {query!r}: {exc}", file=sys.stderr)
            continue
        for title in titles:
            if len(rows) >= args.limit:
                break
            if title in seen:
                continue
            seen.add(title)
            try:
                info = file_info(title)
            except Exception as exc:  # noqa: BLE001
                print(f"[WARN] info failed {title}: {exc}", file=sys.stderr)
                continue
            if not info or not info["url"]:
                continue
            if not license_ok(info["license"]):
                print(f"[SKIP] {title}  license={info['license']!r}")
                continue
            name = f"{len(rows):02d}_" + "".join(
                ch if ch.isalnum() or ch in "-_" else "_" for ch in title.split(":")[-1]
            )[:60]
            dst = out_dir / (name if name.lower().endswith((".jpg", ".jpeg", ".png")) else name + ".jpg")
            if dst.suffix.lower() not in (".jpg", ".jpeg", ".png"):
                dst = dst.with_suffix(".jpg")
            try:
                sha = download(info["url"], dst)
            except Exception as exc:  # noqa: BLE001
                print(f"[WARN] download failed {title}: {exc}", file=sys.stderr)
                continue
            rows.append(
                {
                    "file": str(dst).replace("\\", "/"),
                    "query": query,
                    "commons_title": title,
                    "source_page": info["page"],
                    "author": info["artist"],
                    "license": info["license"],
                    "width": info["width"],
                    "height": info["height"],
                    "sha256": sha,
                    "usage": "INTERNAL_VALIDATION_ONLY",
                    "consent": "NOT_AVAILABLE_PUBLIC_LICENSE",
                    "note": "公开许可图片；被摄者未同意，禁止用于演示/对外材料",
                }
            )
            print(f"[OK] {dst.name}  {info['license']}")
            time.sleep(0.3)

    if rows:
        with manifest_path.open("w", newline="", encoding="utf-8-sig") as fh:
            writer = csv.DictWriter(fh, fieldnames=list(rows[0].keys()))
            writer.writeheader()
            writer.writerows(rows)
        print(f"\n[DONE] {len(rows)} 张 -> {out_dir}；manifest -> {manifest_path}")
    else:
        print("[FAIL] 没有拿到任何图片")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
