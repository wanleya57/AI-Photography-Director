"""盲评随机化（C16/C17）。

原则：
  - 评审端只看到随机编号，不得出现方法名；
  - 左右顺序按成对平衡分配（同一对比左右各半，避免位置偏倚）；
  - 同一 seed 完全可复现；
  - 方法↔编号映射单独输出，受控保存，不进评审包。
"""

from __future__ import annotations

import csv
import random
import string
from pathlib import Path

CODE_ALPHABET = string.ascii_uppercase + string.digits
PAIR_COLUMNS = [
    "pair_id",
    "scene_id",
    "person_id",
    "left_code",
    "right_code",
    "winner",
    "tie",
    "reason_code",
    "rated_at",
]


def make_codes(methods: list[str], rng: random.Random, length: int = 3) -> dict[str, str]:
    """为每个方法生成唯一随机编号；编号不含方法名任何信息。"""
    used: set[str] = set()
    mapping: dict[str, str] = {}
    for method in methods:
        while True:
            code = "".join(rng.choice(CODE_ALPHABET) for _ in range(length))
            if code not in used:
                used.add(code)
                mapping[method] = code
                break
    return mapping


def build_pairs(
    subjects: list[tuple[str, str]],
    comparisons: list[tuple[str, str]],
    methods: list[str],
    seed: int = 20261128,
    reps: int = 1,
    code_length: int = 3,
) -> tuple[list[dict], dict]:
    """生成盲评对照表。

    subjects: [(scene_id, person_id), ...]
    comparisons: [(method_a, method_b), ...]，例如 [("R3", "R0"), ("R3", "R1")]
    返回 (pairs, mapping)：pairs 可直写 CSV；mapping 受控保存。
    """
    rng = random.Random(seed)
    codes = make_codes(methods, rng, length=code_length)

    pairs: list[dict] = []
    idx = 0
    slot: dict[tuple[str, str], int] = {}
    for scene_id, person_id in subjects:
        for a, b in comparisons:
            for _rep in range(reps):
                # 交替决定谁在左：同一对比内左右严格各半
                key = (a, b)
                n = slot.get(key, 0)
                slot[key] = n + 1
                left, right = (a, b) if n % 2 == 0 else (b, a)
                idx += 1
                pairs.append(
                    {
                        "pair_id": f"P{idx:04d}",
                        "scene_id": scene_id,
                        "person_id": person_id,
                        "left_code": codes[left],
                        "right_code": codes[right],
                        "winner": "",
                        "tie": "",
                        "reason_code": "",
                        "rated_at": "",
                    }
                )

    # 随机化行顺序（采集顺序），不影响配对内容
    rng.shuffle(pairs)
    # 但 pair_id 必须与行序无关地唯一，重新编号保持可读
    for i, row in enumerate(pairs, start=1):
        row["pair_id"] = f"P{i:04d}"

    mapping = {
        "seed": seed,
        "code_length": code_length,
        "methods_to_codes": dict(codes),
        "codes_to_methods": {v: k for k, v in codes.items()},
    }
    return pairs, mapping


def write_pairs(pairs: list[dict], path: str | Path) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="", encoding="utf-8") as fh:
        writer = csv.DictWriter(fh, fieldnames=PAIR_COLUMNS)
        writer.writeheader()
        writer.writerows(pairs)
    return path


def left_counts(pairs: list[dict]) -> dict[str, int]:
    counts: dict[str, int] = {}
    for row in pairs:
        counts[row["left_code"]] = counts.get(row["left_code"], 0) + 1
    return counts
