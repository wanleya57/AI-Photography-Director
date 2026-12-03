"""viz 的契约测试：未观测点不得被画成有效点。"""

from __future__ import annotations

import numpy as np
from PIL import Image

from algorithms.vision.pose_mapper import Pose2D
from algorithms.vision.viz import VALID_COLOR, draw_pose


def make_pose(points) -> Pose2D:
    return Pose2D.model_validate(
        {
            "topology": "MEDIAPIPE_33",
            "image_id": "img-1",
            "coord_frame": "P_CANONICAL_NORM",
            "points": points,
            "required_visible": [],
            "view_condition": None,
        }
    )


def blank(size=(200, 200)) -> Image.Image:
    return Image.new("RGB", size, (255, 255, 255))


def count_color(img: Image.Image, rgb) -> int:
    arr = np.asarray(img)[:, :, :3]
    return int(np.all(arr == np.array(rgb), axis=-1).sum())


def test_valid_point_is_drawn():
    pose = make_pose(
        [
            {
                "index": 0,
                "u": 0.5,
                "v": 0.5,
                "valid": True,
                "visibility": 0.99,
                "presence": 0.99,
            }
        ]
    )
    out = draw_pose(blank(), pose)
    assert count_color(out, VALID_COLOR) > 0


def test_invalid_point_with_coordinates_is_not_drawn_as_valid():
    pose = make_pose(
        [
            {
                "index": 27,
                "u": 0.5,
                "v": 0.5,
                "valid": False,
                "visibility": 0.1,
                "presence": 0.1,
            }
        ]
    )
    out = draw_pose(blank(), pose)
    assert count_color(out, VALID_COLOR) == 0, "未观测点不得画成实心有效点"


def test_point_without_coordinates_draws_nothing():
    pose = make_pose(
        [
            {
                "index": 27,
                "u": None,
                "v": None,
                "valid": False,
                "visibility": 0.0,
                "presence": 0.0,
            }
        ]
    )
    out = draw_pose(blank(), pose)
    assert count_color(out, VALID_COLOR) == 0


def test_original_image_is_not_mutated():
    img = blank()
    pose = make_pose(
        [
            {
                "index": 0,
                "u": 0.5,
                "v": 0.5,
                "valid": True,
                "visibility": 0.99,
                "presence": 0.99,
            }
        ]
    )
    draw_pose(img, pose)
    assert count_color(img, VALID_COLOR) == 0
