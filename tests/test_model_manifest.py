"""模型资产登记表的结构校验（models/manifest.csv）。

不是功能测试，是防止"登记表被填成好看的样子"：
  - 必须恰好 12 列（12 号口径）；
  - SHA256 只能是 64 位十六进制或空字符串，**不能写 PENDING 之类占位词**；
  - decision 只能是四个受控值；
  - APPROVED 必须同时有 hash、weight_license 与 reviewer，否则不允许出现在发布包清单里。
"""

from __future__ import annotations

import csv
import re
from pathlib import Path

import pytest

MANIFEST = Path(__file__).resolve().parents[1] / "models" / "manifest.csv"

COLUMNS = [
    "name", "repo_url", "commit", "weight_url", "SHA256",
    "code_license", "weight_license", "data_license",
    "usage_constraints", "reviewer", "checked_date", "decision",
]
DECISIONS = {"APPROVED", "INTERNAL_ONLY", "BLOCKED", "PENDING"}
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")


def load_rows() -> list[dict]:
    assert MANIFEST.exists(), "models/manifest.csv 不见了"
    with MANIFEST.open(encoding="utf-8-sig") as fh:
        return list(csv.DictReader(fh))


def test_manifest_has_exactly_the_12_columns():
    with MANIFEST.open(encoding="utf-8-sig") as fh:
        header = next(csv.reader(fh))
    assert header == COLUMNS


def test_every_row_has_a_name_and_valid_decision():
    for row in load_rows():
        assert row["name"].strip(), "有空名字的行"
        assert row["decision"] in DECISIONS, f"{row['name']} 的 decision 非法：{row['decision']}"


def test_sha256_is_hash_or_empty_never_a_placeholder():
    for row in load_rows():
        value = row["SHA256"].strip()
        if not value:
            continue
        assert SHA256_RE.match(value.lower()), (
            f"{row['name']} 的 SHA256 不是 64 位十六进制，也不为空：{value!r}"
        )


def test_approved_assets_are_fully_evidenced():
    for row in load_rows():
        if row["decision"] != "APPROVED":
            continue
        assert row["SHA256"].strip(), f"{row['name']} 标了 APPROVED 却没有 hash"
        assert row["weight_license"].strip() not in ("", "PENDING"), (
            f"{row['name']} 标了 APPROVED 却没有权重许可结论"
        )
        assert row["reviewer"].strip(), f"{row['name']} 标了 APPROVED 却没有复核人"


def test_pending_assets_do_not_claim_a_hash():
    """还没核过的资产不能带 hash —— 那会让人以为已经核过了。"""
    for row in load_rows():
        if row["decision"] != "PENDING":
            continue
        assert not row["SHA256"].strip(), (
            f"{row['name']} 仍是 PENDING，却已经填了 hash；先核再填"
        )


def test_pose_model_hash_matches_the_registered_value():
    rows = {row["name"]: row for row in load_rows()}
    pose = rows.get("pose_landmarker_full")
    assert pose is not None, "端侧姿态模型必须登记"
    assert pose["SHA256"].lower() == "4eaa5eb7a98365221087693fcc286334cf0858e2eb6e15b506aa4a7ecdcec4ad"
    assert pose["decision"] == "INTERNAL_ONLY", "许可未确认前只能是 INTERNAL_ONLY"


if __name__ == "__main__":
    raise SystemExit(pytest.main([__file__, "-q"]))
