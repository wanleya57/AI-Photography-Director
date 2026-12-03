"""实验记录（13 号「统一实验记录模板」）。

所有 null 为待实测，不是结果；status=NOT_RUN 时禁止填 results。
"""

from __future__ import annotations

from pathlib import Path
from typing import Literal

import yaml
from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

Status = Literal["NOT_RUN", "RUNNING", "DONE"]
Decision = Literal["PENDING", "GO", "NO_GO", "INCONCLUSIVE", "NOT_RUN"]


class RunRecord(BaseModel):
    model_config = ConfigDict(extra="forbid", protected_namespaces=())

    run_id: str = Field(min_length=1)
    status: Status = "NOT_RUN"
    hypothesis: str | None = None
    owner: str | None = None
    commit: str | None = None
    model_hashes: list[str] = Field(default_factory=list)
    device_config: str | None = None
    protocol_version: int = 2
    seed: int | None = None
    pre_registered_thresholds: dict | str | None = None
    raw_log_ref: str | None = None
    sample_count: int | None = None
    results: dict | None = None
    failure_cases: list[dict | str] = Field(default_factory=list)
    # 13 号模板只写 failure_cases: []，未限定元素形态。
    # 允许结构化记录（case/file/observed/cause/impact/disposition），
    # 因为"可复现的失败"比一句话更接近 13 号对证据的要求；
    # 旧的纯字符串写法仍然合法。
    decision: Decision = "PENDING"
    rollback: str | None = None

    @model_validator(mode="after")
    def _not_run_has_no_results(self) -> "RunRecord":
        if self.status == "NOT_RUN" and self.results is not None:
            raise ValueError("status=NOT_RUN 时不得填写 results（未实测不得产生结果）")
        if self.status == "DONE" and self.decision == "PENDING":
            raise ValueError("status=DONE 必须给出 decision")
        if self.decision == "GO" and (
            self.status != "DONE" or not self.sample_count or self.sample_count < 1
            or not self.results or not (self.raw_log_ref or "").strip()
        ):
            raise ValueError("GO requires a completed run, positive sample count, results and a raw log reference")
        return self

    @model_validator(mode="after")
    def _protocol_version_fixed(self) -> "RunRecord":
        if self.protocol_version != 2:
            raise ValueError("protocol_version 固定为 2（11 号 schema_version）")
        return self


def load_run(path: str | Path) -> RunRecord:
    payload = yaml.safe_load(Path(path).read_text(encoding="utf-8"))
    return RunRecord.model_validate(payload)


def save_run(record: RunRecord, path: str | Path) -> Path:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        yaml.safe_dump(record.model_dump(), allow_unicode=True, sort_keys=False),
        encoding="utf-8",
    )
    return path


def template(run_id: str, hypothesis: str | None = None) -> RunRecord:
    return RunRecord(run_id=run_id, hypothesis=hypothesis)


def is_valid(payload: dict) -> bool:
    try:
        RunRecord.model_validate(payload)
        return True
    except ValidationError:
        return False
