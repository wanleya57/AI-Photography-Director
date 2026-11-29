"""扫描 models/ 下的模型文件，生成 12 号 12 项许可登记表（待人工补许可字段）。

用法：
    python scripts/hash_models.py --dir models --out models/manifest.generated.csv
"""

from __future__ import annotations

import argparse
import csv
import hashlib
from pathlib import Path

MANIFEST_COLUMNS = [
    "name",
    "repo_url",
    "commit",
    "weight_url",
    "SHA256",
    "code_license",
    "weight_license",
    "data_license",
    "usage_constraints",
    "reviewer",
    "checked_date",
    "decision",
]

MODEL_SUFFIXES = {".task", ".onnx", ".pth", ".pt", ".tflite", ".bin", ".safetensors", ".ckpt"}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def scan(root: Path) -> list[dict]:
    rows = []
    for path in sorted(root.rglob("*")):
        if not path.is_file() or path.suffix.lower() not in MODEL_SUFFIXES:
            continue
        rows.append(
            {
                "name": path.stem,
                "repo_url": "",
                "commit": "",
                "weight_url": "",
                "SHA256": sha256_file(path),
                "code_license": "",
                "weight_license": "",
                "data_license": "",
                "usage_constraints": "待核；未核对前仅内部验证",
                "reviewer": "",
                "checked_date": "",
                "decision": "PENDING",
            }
        )
    return rows


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="生成模型许可登记表")
    ap.add_argument("--dir", default="models")
    ap.add_argument("--out", default="models/manifest.generated.csv")
    args = ap.parse_args(argv)

    root = Path(args.dir)
    if not root.exists():
        print(f"[FAIL] directory not found: {root}")
        return 2

    rows = scan(root)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", newline="", encoding="utf-8") as fh:
        writer = csv.DictWriter(fh, fieldnames=MANIFEST_COLUMNS)
        writer.writeheader()
        writer.writerows(rows)

    print(f"[OK] {len(rows)} model file(s) -> {out}")
    for row in rows:
        print(f"  {row['name']:<32} {row['SHA256'][:16]}...  decision={row['decision']}")
    if not rows:
        print("  (no model files under models/ yet; put the downloaded weights there first)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
