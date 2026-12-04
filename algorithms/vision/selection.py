"""技术选片（C-vision.md 第 4 项）。

规则先于模型：**构图达标 > 眼部证据 > 清晰度 > 曝光**，任何一步都不能用"看起来更好"
替代证据。三条硬约束：

1. 半身脸太小、侧脸、遮挡时，眼部状态一律 `UNKNOWN` 并写明原因——不许猜"睁眼"来抬分；
2. 只有 `composition_ok` 为真的帧才能进"达标组"，不达标帧可以兜底但不是推荐位；
3. 明确闭眼只降权、不删除帧；整组都闭眼由流程层决定是否补拍，选片层不做决定。

`eye_evidence_report()` 用来量化"眼闭误判"：自动补拍必须先证明误判率可接受，
否则补拍会打断用户且没有收益（C-vision.md：「先衡量眼闭误判再提自动补拍」）。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Iterable, Sequence

EYE_OPEN = "OPEN"
EYE_CLOSED = "CLOSED"
EYE_UNKNOWN = "UNKNOWN"

EYE_UNKNOWN_REASONS = (
    "FACE_TOO_SMALL",
    "PROFILE_FACE",
    "OCCLUDED",
    "NO_FACE",
    "LOW_CONFIDENCE",
)

# 判定为"脸太小"的最小脸宽占画面比例；未校准，等真实样张与评审再定
MIN_FACE_WIDTH_RATIO = 0.06
# 侧脸阈值：鼻尖相对两耳连线中点偏移超过此值即视为明显侧脸（未校准）
PROFILE_OFFSET_RATIO = 0.25


@dataclass(frozen=True)
class FaceEvidence:
    """眼部证据。`eye_state` 只能由真实检测给出，缺证据时必须 UNKNOWN。"""

    eye_state: str = EYE_UNKNOWN
    reason: str | None = "NO_FACE"
    face_width_ratio: float | None = None
    profile_offset_ratio: float | None = None
    confidence: float | None = None

    def __post_init__(self) -> None:
        if self.eye_state not in (EYE_OPEN, EYE_CLOSED, EYE_UNKNOWN):
            raise ValueError(f"unknown eye_state {self.eye_state!r}")
        if self.eye_state == EYE_UNKNOWN and not self.reason:
            raise ValueError("UNKNOWN eye state must carry a reason")
        if self.reason and self.reason not in EYE_UNKNOWN_REASONS and self.eye_state == EYE_UNKNOWN:
            raise ValueError(f"unknown eye reason {self.reason!r}")


def face_evidence(
    *,
    face_width_ratio: float | None,
    profile_offset_ratio: float | None,
    occluded: bool,
    eye_closed_detected: bool | None,
    confidence: float | None = None,
    min_confidence: float = 0.5,
) -> FaceEvidence:
    """把检测结果收敛成 FaceEvidence，证据不足时降级为 UNKNOWN 并写明原因。"""
    if face_width_ratio is None:
        return FaceEvidence(reason="NO_FACE")
    if occluded:
        return FaceEvidence(reason="OCCLUDED", face_width_ratio=face_width_ratio, confidence=confidence)
    if face_width_ratio < MIN_FACE_WIDTH_RATIO:
        return FaceEvidence(reason="FACE_TOO_SMALL", face_width_ratio=face_width_ratio, confidence=confidence)
    if profile_offset_ratio is not None and abs(profile_offset_ratio) > PROFILE_OFFSET_RATIO:
        return FaceEvidence(reason="PROFILE_FACE", face_width_ratio=face_width_ratio,
                            profile_offset_ratio=profile_offset_ratio, confidence=confidence)
    if eye_closed_detected is None or confidence is None or confidence < min_confidence:
        return FaceEvidence(reason="LOW_CONFIDENCE", face_width_ratio=face_width_ratio,
                            profile_offset_ratio=profile_offset_ratio, confidence=confidence)
    return FaceEvidence(
        eye_state=EYE_CLOSED if eye_closed_detected else EYE_OPEN,
        reason=None,
        face_width_ratio=face_width_ratio,
        profile_offset_ratio=profile_offset_ratio,
        confidence=confidence,
    )


@dataclass(frozen=True)
class FrameEvidence:
    frame_id: str
    composition_ok: bool
    face: FaceEvidence
    blur_laplacian_var: float | None = None
    clip_high: float | None = None
    clip_low: float | None = None
    subject_area_ratio: float | None = None
    notes: tuple[str, ...] = ()

    def eye_known(self) -> bool:
        return self.face.eye_state in (EYE_OPEN, EYE_CLOSED)


@dataclass
class Selection:
    frame_id: str
    rank: int
    reasons: list[str] = field(default_factory=list)


def _eye_penalty(face: FaceEvidence) -> int:
    if face.eye_state == EYE_CLOSED:
        return 2
    if face.eye_state == EYE_OPEN:
        return 0
    return 1  # 未知：不清不楚，排在"明确睁眼"之后、明确闭眼之前


def rank_frames(frames: Sequence[FrameEvidence]) -> list[Selection]:
    """返回有序推荐列表；排序键全部可解释，不含模型自评分数。"""
    def key(frame: FrameEvidence) -> tuple:
        return (
            0 if frame.composition_ok else 1,
            _eye_penalty(frame.face),
            -(frame.blur_laplacian_var if frame.blur_laplacian_var is not None else -1.0),
            (frame.clip_high or 0.0) + (frame.clip_low or 0.0),
            frame.frame_id,
        )

    ordered = sorted(frames, key=key)
    out: list[Selection] = []
    for rank, frame in enumerate(ordered, start=1):
        reasons = []
        reasons.append("COMPOSITION_OK" if frame.composition_ok else "COMPOSITION_NOT_OK")
        if frame.face.eye_state == EYE_OPEN:
            reasons.append("EYES_OPEN")
        elif frame.face.eye_state == EYE_CLOSED:
            reasons.append("EYES_CLOSED")
        else:
            reasons.append(f"EYE_EVIDENCE_UNKNOWN:{frame.face.reason}")
        if frame.blur_laplacian_var is not None:
            reasons.append(f"SHARPNESS={frame.blur_laplacian_var:.4f}")
        out.append(Selection(frame_id=frame.frame_id, rank=rank, reasons=reasons))
    return out


def recommend(frames: Iterable[FrameEvidence]) -> Selection | None:
    ranked = rank_frames(list(frames))
    return ranked[0] if ranked else None


def all_eyes_closed(frames: Sequence[FrameEvidence]) -> bool:
    """整组都**明确**闭眼才为真；存在未知时返回 False（不得据此补拍）。"""
    if not frames:
        return False
    return all(f.face.eye_state == EYE_CLOSED for f in frames)


# --- 眼闭误判评估 ----------------------------------------------------------

@dataclass(frozen=True)
class EyeConfusion:
    true_closed: int
    false_closed: int
    true_open: int
    false_open: int

    @property
    def closed_precision(self) -> float | None:
        denom = self.true_closed + self.false_closed
        return None if denom == 0 else self.true_closed / denom

    @property
    def false_positive_rate(self) -> float | None:
        """把"睁眼"误判成"闭眼"的比例——补拍决策直接受它影响。"""
        denom = self.false_closed + self.true_open
        return None if denom == 0 else self.false_closed / denom


def eye_evidence_report(
    judgements: Iterable[tuple[bool, bool]],
) -> EyeConfusion:
    """judgements: (检测为闭眼, 人工标注为闭眼) 的序列。"""
    tc = fc = to = fo = 0
    for detected_closed, labelled_closed in judgements:
        if detected_closed and labelled_closed:
            tc += 1
        elif detected_closed and not labelled_closed:
            fc += 1
        elif not detected_closed and not labelled_closed:
            to += 1
        else:
            fo += 1
    return EyeConfusion(true_closed=tc, false_closed=fc, true_open=to, false_open=fo)


def auto_retake_allowed(
    confusion: EyeConfusion,
    max_false_positive_rate: float = 0.10,
    min_samples: int = 30,
) -> tuple[bool, str]:
    """只有误判率被证明足够低时，才允许把"闭眼"接进自动补拍。"""
    n = confusion.true_closed + confusion.false_closed + confusion.true_open + confusion.false_open
    if n < min_samples:
        return False, f"NOT_ENOUGH_SAMPLES: {n}/{min_samples}"
    fpr = confusion.false_positive_rate
    if fpr is None:
        return False, "NO_OPEN_EYE_SAMPLES"
    if fpr > max_false_positive_rate:
        return False, f"FALSE_POSITIVE_RATE_TOO_HIGH: {fpr:.3f} > {max_false_positive_rate}"
    return True, f"OK: fpr={fpr:.3f}, n={n}"
