"""两套半身姿势模板：骨架定义 + ControlNet 控制图（C-vision.md #2/#3）。

为什么要这个模块：
  - C-vision.md 要求"两个可明显区分、真人容易摆出的半身姿势模板，并画成匹配目标框的姿势控制图"；
  - 云端预览用姿势图做结构条件，所以骨架必须落在**目标框**里，且能被 ControlNet 读懂；
  - 模板还同时用于端侧提示（Kotlin `HalfBodyPoseAssessor`），因此**模板几何必须能通过它自己的判据**：
    端侧量的是 `P_CANONICAL_NORM` 下的肩线倾角与肩宽，所以判据也必须在 canonical 坐标里复算。

三个必须成立的性质（都有测试）：
  1. 骨架落点都在 target box 内，且半身构图（头到髋）填满框高；
  2. 两个模板在 canonical 坐标下可量化区分（肩宽差 ≥ 4% 画面宽，或躯干偏转差 ≥ 15%）；
  3. 用 `HalfBodyPoseAssessor` 的阈值复算模板自身 → SATISFIED。

控制图输出采用 **OpenPose-18** 格式（不是 MediaPipe 33），因为 ControlNet 的 openpose 权重
按 OpenPose 关键点顺序训练；直接画 33 点，模型会读到错误结构。
半身题材不画下肢（膝/踝不可见），否则模型会生成不存在的腿。
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

from PIL import Image, ImageDraw

from .pose_mapper import TOPOLOGY_SIZE

# --- OpenPose-18 -----------------------------------------------------------

OPENPOSE18_NAMES: tuple[str, ...] = (
    "nose", "neck",
    "r_shoulder", "r_elbow", "r_wrist",
    "l_shoulder", "l_elbow", "l_wrist",
    "r_hip", "r_knee", "r_ankle",
    "l_hip", "l_knee", "l_ankle",
    "r_eye", "l_eye", "r_ear", "l_ear",
)

# (起点, 终点) —— 前 13 条是身体，后 4 条是头/脸
OPENPOSE18_EDGES: tuple[tuple[int, int], ...] = (
    (1, 2), (1, 5),
    (2, 3), (3, 4),
    (5, 6), (6, 7),
    (1, 8), (1, 11),
    (8, 9), (9, 10),
    (11, 12), (12, 13),
    (1, 0),
    (0, 14), (14, 16),
    (0, 15), (15, 17),
)
FACE_EDGE_START = 13

OPENPOSE18_COLORS: tuple[tuple[int, int, int], ...] = (
    (255, 0, 0), (255, 85, 0), (255, 170, 0), (255, 255, 0), (170, 255, 0),
    (85, 255, 0), (0, 255, 0), (0, 255, 85), (0, 255, 170), (0, 255, 255),
    (0, 170, 255), (0, 85, 255), (0, 0, 255), (85, 0, 255), (170, 0, 255),
    (255, 0, 255), (255, 0, 170), (255, 0, 85),
)

BACKGROUND = (0, 0, 0)


@dataclass(frozen=True)
class NormBox:
    """归一化框：左上原点、x 向右、y 向下（与 guidance 一致）。"""

    x0: float
    y0: float
    x1: float
    y1: float

    def __post_init__(self) -> None:
        if not (0.0 <= self.x0 < self.x1 <= 1.0 and 0.0 <= self.y0 < self.y1 <= 1.0):
            raise ValueError(f"invalid box {self}")

    @property
    def width(self) -> float:
        return self.x1 - self.x0

    @property
    def height(self) -> float:
        return self.y1 - self.y0


DEFAULT_TARGET_BOX = NormBox(0.22, 0.05, 0.78, 0.98)


# --- 骨架构造（框内相对坐标，半身填满框高） --------------------------------

def _half_body_skeleton(
    shoulder_half_span: float,
    shoulder_tilt: float,
    head_shift: float = 0.0,
    torso_shift: float = 0.0,
    head_width: float = 0.36,
    head_top: float = 0.06,
    head_height: float = 0.30,
) -> dict[int, tuple[float, float]]:
    """半身骨架，坐标相对 target box（0..1）。

    比例按半身/腰上肖像：头高约框高 30%、头宽约 0.36 框宽；肩线在 0.42，
    肩到髋约 1.8 个头高；髋落在框底 0.95（真实半身像髋部常被裁切）。
    """
    cx = 0.5 + head_shift
    chin = head_top + head_height
    eye_y = head_top + 0.45 * head_height
    nose_y = head_top + 0.60 * head_height
    ear_y = head_top + 0.52 * head_height
    mouth_y = head_top + 0.78 * head_height

    half_head = head_width / 2.0
    eye_l = (cx - half_head * 0.42, eye_y)
    eye_r = (cx + half_head * 0.42, eye_y)
    ear_l = (cx - half_head * 0.95, ear_y)
    ear_r = (cx + half_head * 0.95, ear_y)
    nose = (cx, nose_y)

    neck = (0.5 + torso_shift * 0.3, chin + 0.045)
    ls = (0.5 - shoulder_half_span + torso_shift, 0.42 + shoulder_tilt / 2.0)   # 11 左肩
    rs = (0.5 + shoulder_half_span + torso_shift, 0.42 - shoulder_tilt / 2.0)   # 12 右肩

    l_elbow = (ls[0] - 0.045 + torso_shift * 0.5, 0.60)
    r_elbow = (rs[0] + 0.045 + torso_shift * 0.5, 0.60)
    l_wrist = (l_elbow[0] + 0.020, 0.80)
    r_wrist = (r_elbow[0] - 0.020, 0.80)

    hips_l = (0.5 - shoulder_half_span * 0.85 + torso_shift, 0.95)
    hips_r = (0.5 + shoulder_half_span * 0.85 + torso_shift, 0.95)

    return {
        0: nose,
        1: eye_l, 2: eye_l, 3: eye_l,
        4: eye_r, 5: eye_r, 6: eye_r,
        7: ear_l, 8: ear_r,
        9: (cx - half_head * 0.25, mouth_y),
        10: (cx + half_head * 0.25, mouth_y),
        11: ls, 12: rs,
        13: l_elbow, 14: r_elbow,
        15: l_wrist, 16: r_wrist,
        17: (l_wrist[0] - 0.010, l_wrist[1] + 0.018),
        18: (r_wrist[0] + 0.010, r_wrist[1] + 0.018),
        19: (l_wrist[0] - 0.018, l_wrist[1] + 0.028),
        20: (r_wrist[0] + 0.018, r_wrist[1] + 0.028),
        21: (l_wrist[0] - 0.026, l_wrist[1] + 0.038),
        22: (r_wrist[0] + 0.026, r_wrist[1] + 0.038),
        23: hips_l, 24: hips_r,
    }


@dataclass(frozen=True)
class PoseTemplate:
    template_id: str
    version: str
    display_name: str
    skeleton: dict[int, tuple[float, float]]   # 相对 target box 的 0..1
    hint_if_far: str = ""

    @property
    def key(self) -> tuple[str, str]:
        return self.template_id, self.version


FRONT_RELAXED = PoseTemplate(
    template_id="half_body_front_relaxed",
    version="v1",
    display_name="正面自然半身",
    skeleton=_half_body_skeleton(shoulder_half_span=0.280, shoulder_tilt=0.016),
    hint_if_far="把肩膀放松，站直一点",
)

SLIGHT_TURN = PoseTemplate(
    template_id="half_body_slight_turn",
    version="v1",
    display_name="微侧放松半身",
    skeleton=_half_body_skeleton(
        shoulder_half_span=0.200, shoulder_tilt=0.050, head_shift=0.020, torso_shift=0.018
    ),
    hint_if_far="身体稍微侧一点",
)

DEFAULT_TEMPLATES: tuple[PoseTemplate, ...] = (FRONT_RELAXED, SLIGHT_TURN)
TEMPLATE_INDEX: dict[tuple[str, str], PoseTemplate] = {t.key: t for t in DEFAULT_TEMPLATES}


# --- 与端侧判据对齐（canonical 坐标） --------------------------------------

MIN_VISIBILITY = 0.50
MIN_PRESENCE = 0.50
FRONT_TILT_LIMIT = 0.045
TURN_TILT_LIMIT = 0.06
TURN_SPAN_LIMIT = 0.34


def skeleton_in_box(template: PoseTemplate, box: NormBox = DEFAULT_TARGET_BOX) -> dict[int, tuple[float, float]]:
    """框内相对坐标 -> canonical `P_CANONICAL_NORM`。"""
    out: dict[int, tuple[float, float]] = {}
    for index, (u, v) in template.skeleton.items():
        cu = box.x0 + u * box.width
        cv = box.y0 + v * box.height
        out[index] = (min(max(cu, 0.0), 1.0), min(max(cv, 0.0), 1.0))
    return out


def canonical_shoulders(
    template: PoseTemplate, box: NormBox = DEFAULT_TARGET_BOX
) -> tuple[tuple[float, float], tuple[float, float]]:
    pts = skeleton_in_box(template, box)
    return pts[11], pts[12]


def template_metrics(
    template: PoseTemplate, box: NormBox = DEFAULT_TARGET_BOX
) -> dict:
    """端侧真正会量的两个量：肩线倾角与肩宽（都在 canonical 坐标里）。"""
    ls, rs = canonical_shoulders(template, box)
    tilt = ls[1] - rs[1]          # +y 向下
    span = abs(ls[0] - rs[0])
    return {
        "shoulder_tilt": round(tilt, 4),
        "shoulder_span": round(span, 4),
        "box_width": round(box.width, 4),
    }


def assess_against_kotlin_rules(
    template: PoseTemplate, box: NormBox = DEFAULT_TARGET_BOX
) -> tuple[str, str | None]:
    """用 Kotlin `HalfBodyPoseAssessor` 的阈值复算模板自身，返回 (status, hint)。"""
    m = template_metrics(template, box)
    tilt, span = m["shoulder_tilt"], m["shoulder_span"]

    if template.template_id == SLIGHT_TURN.template_id:
        if abs(tilt) > TURN_TILT_LIMIT:
            return "NEEDS_ADJUSTMENT", ("把左肩放松一点" if tilt < 0 else "把右肩放松一点")
        if span > TURN_SPAN_LIMIT:
            return "NEEDS_ADJUSTMENT", "身体稍微侧一点"
        return "SATISFIED", None

    if abs(tilt) > FRONT_TILT_LIMIT:
        return "NEEDS_ADJUSTMENT", ("把左肩放松一点" if tilt < 0 else "把右肩放松一点")
    return "SATISFIED", None


# --- OpenPose-18 转换与渲染 ------------------------------------------------

# MediaPipe 33 -> OpenPose 18（只取半身可见的关节）
MP_TO_OPENPOSE = {
    0: 0,     # nose
    12: 2,    # right shoulder
    14: 3,    # right elbow
    16: 4,    # right wrist
    11: 5,    # left shoulder
    13: 6,    # left elbow
    15: 7,    # left wrist
    24: 8,    # right hip
    23: 11,   # left hip
    8: 16,    # right ear
    7: 17,    # left ear
}


def to_openpose18(points: dict[int, tuple[float, float]]) -> dict[int, tuple[float, float]]:
    """MediaPipe-33 索引 -> OpenPose-18；neck 取双肩中点。"""
    out: dict[int, tuple[float, float]] = {}
    for mp, op in MP_TO_OPENPOSE.items():
        if mp in points:
            out[op] = points[mp]
    if 11 in points and 12 in points:
        out[1] = (
            (points[11][0] + points[12][0]) / 2.0,
            (points[11][1] + points[12][1]) / 2.0,
        )
    if 4 in points:
        out[15] = points[4]
    if 1 in points:
        out[14] = points[1]
    return dict(sorted(out.items()))


def render_control_image(
    template: PoseTemplate,
    box: NormBox | None = None,
    width: int = 768,
    height: int = 1024,
    stick_width: int = 8,
    dot_radius: int = 6,
    with_face: bool = True,
) -> Image.Image:
    """渲染 OpenPose-18 姿势控制图，可直接作为 ControlNet 的 openpose 条件。"""
    box = box or DEFAULT_TARGET_BOX
    pose18 = to_openpose18(skeleton_in_box(template, box))

    canvas = Image.new("RGB", (width, height), BACKGROUND)
    draw = ImageDraw.Draw(canvas)

    def px(p: tuple[float, float]) -> tuple[float, float]:
        return p[0] * width, p[1] * height

    for edge_index, (a, b) in enumerate(OPENPOSE18_EDGES):
        if a not in pose18 or b not in pose18:
            continue
        if not with_face and edge_index >= FACE_EDGE_START:
            continue
        color = OPENPOSE18_COLORS[edge_index % len(OPENPOSE18_COLORS)]
        draw.line([px(pose18[a]), px(pose18[b])], fill=color, width=stick_width)

    for index, point in pose18.items():
        if not with_face and index >= 14:
            continue
        color = OPENPOSE18_COLORS[index % len(OPENPOSE18_COLORS)]
        x, y = px(point)
        draw.ellipse(
            [x - dot_radius, y - dot_radius, x + dot_radius, y + dot_radius], fill=color
        )
    return canvas


def check_templates_distinguishable(
    a: PoseTemplate = FRONT_RELAXED,
    b: PoseTemplate = SLIGHT_TURN,
    box: NormBox = DEFAULT_TARGET_BOX,
    min_span_delta: float = 0.04,
    min_tilt_delta: float = 0.03,
) -> dict:
    """两套模板必须"可明显区分"：canonical 肩宽差 ≥4% 画面宽，或肩线倾角差 ≥0.03。"""
    ma, mb = template_metrics(a, box), template_metrics(b, box)
    span_delta = abs(ma["shoulder_span"] - mb["shoulder_span"])
    tilt_delta = abs(ma["shoulder_tilt"] - mb["shoulder_tilt"])
    distinct = span_delta >= min_span_delta or tilt_delta >= min_tilt_delta
    return {
        "distinct": distinct,
        "shoulder_span_delta": round(span_delta, 4),
        "shoulder_tilt_delta": round(tilt_delta, 4),
        "front": ma,
        "turn": mb,
        "reason": None if distinct else "templates are too similar to be told apart by users",
    }


def save_template_assets(
    out_dir: str | Path,
    box: NormBox | None = None,
    size: tuple[int, int] = (768, 1024),
) -> list[Path]:
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    written = []
    for template in DEFAULT_TEMPLATES:
        path = out / f"{template.template_id}.{template.version}.openpose.png"
        render_control_image(template, box=box, width=size[0], height=size[1]).save(path, format="PNG")
        written.append(path)
    return written


def is_within_topology(template: PoseTemplate) -> bool:
    return bool(template.skeleton) and max(template.skeleton) < TOPOLOGY_SIZE


# --- 给人看的姿势卡 --------------------------------------------------------

GUIDE_BACKGROUND = (250, 250, 250)
GUIDE_BODY = (40, 40, 45)
GUIDE_LIMB = (70, 90, 150)
GUIDE_BOX = (200, 200, 205)
GUIDE_SKIN = (236, 214, 196)


def render_guide_card(
    template: PoseTemplate,
    box: NormBox | None = None,
    width: int = 768,
    height: int = 1024,
    line_width: int = 10,
    draw_target_box: bool = True,
) -> Image.Image:
    """给人看的姿势卡：头是圆的、躯干是实体，画在同一 target box 里。

    与 `render_control_image` 分开的原因：ControlNet 读的是 OpenPose-18 关键点格式，
    用户看到的应该是"一个人"，不是一堆彩色线段。两者用同一份骨架，位置严格一致。
    """
    box = box or DEFAULT_TARGET_BOX
    pts = skeleton_in_box(template, box)

    canvas = Image.new("RGB", (width, height), GUIDE_BACKGROUND)
    draw = ImageDraw.Draw(canvas)

    def px(p: tuple[float, float]) -> tuple[float, float]:
        return p[0] * width, p[1] * height

    if draw_target_box:
        x0, y0 = px((box.x0, box.y0))
        x1, y1 = px((box.x1, box.y1))
        draw.rectangle([x0, y0, x1, y1], outline=GUIDE_BOX, width=3)

    ls, rs = pts[11], pts[12]
    lh, rh = pts[23], pts[24]
    draw.polygon([px(ls), px(rs), px(rh), px(lh)], fill=(226, 230, 240))

    for a, b in ((11, 13), (13, 15), (12, 14), (14, 16)):
        draw.line([px(pts[a]), px(pts[b])], fill=GUIDE_LIMB, width=line_width)

    neck_xy = ((ls[0] + rs[0]) / 2.0, (ls[1] + rs[1]) / 2.0)
    head_c = (pts[0][0], pts[0][1])
    draw.line([px(neck_xy), px(head_c)], fill=GUIDE_BODY, width=line_width)

    head_r = 0.085 * min(width, height)
    cx, cy = px(head_c)
    draw.ellipse(
        [cx - head_r, cy - head_r * 1.15, cx + head_r, cy + head_r * 1.15],
        fill=GUIDE_SKIN,
        outline=GUIDE_BODY,
        width=4,
    )

    for index in (23, 24, 15, 16):
        x, y = px(pts[index])
        draw.ellipse([x - 6, y - 6, x + 6, y + 6], fill=GUIDE_LIMB)
    return canvas


def save_guide_cards(
    out_dir: str | Path,
    box: NormBox | None = None,
    size: tuple[int, int] = (768, 1024),
) -> list[Path]:
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    written = []
    for template in DEFAULT_TEMPLATES:
        path = out / f"{template.template_id}.{template.version}.guide.png"
        render_guide_card(template, box=box, width=size[0], height=size[1]).save(path, format="PNG")
        written.append(path)
    return written
