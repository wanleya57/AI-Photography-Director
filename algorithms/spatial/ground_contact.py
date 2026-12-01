"""02 no-Depth ground-contact reference, using rectified image pixels.

The adapter supplies evidence and mapped DEVICE_MONOTONIC timestamps. This
module never infers ground semantics, metric scale, or movement safety.
"""

from dataclasses import dataclass
import math

import numpy as np

from algorithms.spatial.geometry import is_se3, rotation_cv_from_ar
from contracts.association import associate_timepoints
from contracts.timepoint import INT64_MAX, delta_ns


@dataclass(frozen=True)
class ImageRef:
    device_session_id: str
    camera_session_epoch_id: str
    calibration_epoch_id: str
    frame_id: str
    image_id: str
    pixel_space: str

    def valid(self):
        return all(isinstance(value, str) and value for value in vars(self).values())


@dataclass(frozen=True)
class MapIdentity:
    device_session_id: str
    ar_session_epoch_id: str
    map_epoch_id: str
    anchor_id: str

    def valid(self):
        return all(isinstance(value, str) and value for value in vars(self).values())


@dataclass(frozen=True)
class RectifiedImage:
    ref: ImageRef
    width: int
    height: int
    K: np.ndarray
    rectification_valid: bool = False


@dataclass(frozen=True)
class PersonObservation:
    ref: ImageRef
    timestamp: dict
    time_uncertainty_ns: int | None
    ground_pixel: np.ndarray | None = None
    ground_visible: bool = False
    ground_contact_confirmed: bool = False
    bearing_pixel: np.ndarray | None = None


@dataclass(frozen=True)
class AssociatedPose:
    image_ref: ImageRef
    map_ref: MapIdentity
    timestamp: dict
    time_uncertainty_ns: int | None
    T_map_from_camera_ar: np.ndarray
    tracking_state: str = "UNKNOWN"
    metric_scale_valid: bool = False
    association_valid: bool = False


@dataclass(frozen=True)
class GroundPlane:
    map_ref: MapIdentity
    timestamp: dict
    time_uncertainty_ns: int | None
    normal: np.ndarray  # unit normal in A_MAP
    offset_m: float  # n.T X + offset = 0
    support_vertices_m: np.ndarray  # ordered convex polygon in A_MAP
    ground_confirmed: bool = False
    tracking_state: str = "UNKNOWN"


@dataclass(frozen=True)
class GroundContactConfig:
    max_observation_age_ns: int
    max_pose_delta_ns: int
    max_plane_age_ns: int
    min_incidence_sine: float
    max_position_sigma_m: float
    uncertainty_sigma_multiplier: float
    calibrated: bool = False

    def __post_init__(self):
        if type(self.calibrated) is not bool:
            raise ValueError("Calibration status must be an explicit boolean")
        times = (self.max_observation_age_ns, self.max_pose_delta_ns, self.max_plane_age_ns)
        if any(type(value) is not int or not 0 < value <= INT64_MAX for value in times):
            raise ValueError("Timing limits require positive int64 nanoseconds")
        if not math.isfinite(self.min_incidence_sine) or not 0 < self.min_incidence_sine <= 1:
            raise ValueError("Invalid minimum incidence sine")
        for value in (self.max_position_sigma_m, self.uncertainty_sigma_multiplier):
            if not math.isfinite(value) or value <= 0:
                raise ValueError("Uncertainty thresholds must be finite and positive")


@dataclass(frozen=True)
class GroundContactEstimate:
    reason: str
    bearing_cv: np.ndarray | None = None  # unit C_CV direction, no metric scale
    ground_contact_m: np.ndarray | None = None
    distance_m: float | None = None  # camera-to-contact slant range
    covariance_m2: np.ndarray | None = None
    map_ref: MapIdentity | None = None
    source_image: ImageRef | None = None

    @property
    def metric_valid(self) -> bool:
        return self.ground_contact_m is not None


def _vector(value, shape):
    if value is None:
        raise ValueError("Missing numerical input")
    array = np.asarray(value, dtype=np.float64)
    if array.shape != shape or not np.all(np.isfinite(array)):
        raise ValueError("Invalid numerical input")
    return array


def pixel_ray_cv(pixel, K) -> np.ndarray:
    """Unit ray for an undistorted pixel in the same coordinate space as K."""
    uv = _vector(pixel, (2,))
    K = _vector(K, (3, 3))
    if (not np.allclose(K[2], [0., 0., 1.], rtol=0, atol=1e-12)
            or K[0, 0] <= 0 or K[1, 1] <= 0 or abs(K[1, 0]) > 1e-12):
        raise ValueError("Expected a rectified pinhole intrinsic matrix")
    ray = np.linalg.solve(K, np.append(uv, 1.))
    norm = np.linalg.norm(ray)
    if not math.isfinite(norm) or norm <= 0 or ray[2] <= 0:
        raise ValueError("Invalid camera ray")
    return ray / norm


def intersection_and_jacobian(origin, ray, normal, offset_m):
    """Return X, slant range and dX/d[C(3), r(3), n(3), d(1)].

    r and n are unit vectors at the linearization point. The joint input
    covariance must use these ambient coordinates, with correlations and
    normalization already propagated by the caller.
    """
    C = _vector(origin, (3,))
    r = _vector(ray, (3,))
    n = _vector(normal, (3,))
    if not all(np.isclose(np.linalg.norm(v), 1., atol=1e-9, rtol=0) for v in (r, n)):
        raise ValueError("Ray and plane normal must be unit vectors")
    if not math.isfinite(offset_m):
        raise ValueError("Invalid plane offset")
    g = n @ C + offset_m
    h = n @ r
    if abs(h) <= 1e-12:
        raise ValueError("Ray is parallel to plane")
    distance = -g / h
    if not math.isfinite(distance) or distance <= 0:
        raise ValueError("Intersection is not in front of the camera")
    point = C + distance * r
    d_distance = np.r_[-n / h, g * n / h**2, -C / h + g * r / h**2, -1. / h]
    jacobian = np.outer(r, d_distance)
    jacobian[:, :3] += np.eye(3)
    jacobian[:, 3:6] += distance * np.eye(3)
    if not np.all(np.isfinite(point)) or not np.all(np.isfinite(jacobian)):
        raise ValueError("Nonfinite intersection")
    return point, float(distance), jacobian


def _covariance(value):
    covariance = _vector(value, (10, 10))
    if not np.allclose(covariance, covariance.T, rtol=1e-9, atol=1e-12):
        raise ValueError("Covariance must be symmetric")
    covariance = (covariance + covariance.T) * .5
    eigenvalues, basis = np.linalg.eigh(covariance)
    if eigenvalues[0] < -1e-12 * max(1., eigenvalues[-1]):
        raise ValueError("Covariance must be positive semidefinite")
    return (basis * np.maximum(eigenvalues, 0.)) @ basis.T


def _support_margins(vertices, normal, offset, point, covariance, multiplier):
    """Check convex support and require the uncertainty margin inside each edge."""
    vertices = np.asarray(vertices, dtype=np.float64)
    if (vertices.ndim != 2 or vertices.shape[1] != 3 or len(vertices) < 3
            or not np.all(np.isfinite(vertices))
            or np.any(np.abs(vertices @ normal + offset) > 1e-6)):
        raise ValueError("Invalid planar support polygon")
    edges = np.roll(vertices, -1, axis=0) - vertices
    inward = np.cross(normal, edges)
    lengths = np.linalg.norm(inward, axis=1)
    if not np.all(np.isfinite(lengths)) or np.any(lengths <= 1e-9):
        raise ValueError("Degenerate support polygon")
    inward /= lengths[:, None]
    sides = np.einsum("ijk,ik->ij", vertices[None, :, :] - vertices[:, None, :], inward)
    if np.all(sides <= 1e-9):
        inward = -inward
        sides = -sides
    # Each nonincident vertex must be strictly inside each edge. Reject
    # nonconvex, self-intersecting, duplicate and collinear-vertex polygons.
    incident = np.eye(len(vertices), dtype=bool) | np.roll(np.eye(len(vertices), dtype=bool), 1, axis=1)
    if np.any(sides[~incident] <= 1e-9):
        raise ValueError("Support must be a strictly convex ordered polygon")
    margins = np.einsum("ij,ij->i", point - vertices, inward)
    variance = np.einsum("ij,jk,ik->i", inward, covariance, inward)
    return bool(np.all(margins >= multiplier * np.sqrt(np.maximum(variance, 0.))))


def _time_uncertainty(value):
    return type(value) is int and 0 <= value <= INT64_MAX


def _age_valid(now, source, uncertainty, limit):
    if not _time_uncertainty(uncertainty):
        return False
    try:
        if now["domain"] != "DEVICE_MONOTONIC" or source["domain"] != "DEVICE_MONOTONIC":
            return False
        age = delta_ns(now, source)
    except (KeyError, TypeError, ValueError):
        return False
    return 0 <= age - uncertainty and age + uncertainty <= limit


def estimate_ground_contact(image: RectifiedImage, observation: PersonObservation,
                            pose: AssociatedPose | None, plane: GroundPlane | None,
                            current_map: MapIdentity | None, now: dict,
                            config: GroundContactConfig,
                            joint_covariance: np.ndarray | None = None) -> GroundContactEstimate:
    """Estimate a contact point, or return a reason and independently valid bearing.

    Timestamps must already be mapped to the same DEVICE_MONOTONIC clock,
    with mapping error included in the supplied uncertainty bounds. The
    covariance must cover pose, ray (pixel, K, pose rotation), and plane
    uncertainties in the joint parameter order documented above. A missing
    covariance or an uncalibrated configuration disables metric publication.
    """
    bearing = None
    source_image = None

    def rejected(reason):
        return GroundContactEstimate(reason, bearing, source_image=source_image)

    if not image.ref.valid() or image.ref != observation.ref or image.rectification_valid is not True:
        return rejected("IMAGE_GEOMETRY_UNAVAILABLE")
    if (type(image.width) is not int or type(image.height) is not int
            or min(image.width, image.height) <= 0):
        return rejected("IMAGE_GEOMETRY_UNAVAILABLE")
    if not _age_valid(now, observation.timestamp, observation.time_uncertainty_ns,
                      config.max_observation_age_ns):
        return rejected("OBSERVATION_TIME_INVALID")
    source_image = image.ref

    def image_ray(pixel):
        uv = _vector(pixel, (2,))
        if not (0 <= uv[0] < image.width and 0 <= uv[1] < image.height):
            raise ValueError("Pixel outside image")
        return pixel_ray_cv(uv, image.K)

    if observation.bearing_pixel is not None:
        try:
            bearing = image_ray(observation.bearing_pixel)
        except (ValueError, TypeError, np.linalg.LinAlgError):
            pass
    if observation.ground_visible is not True or observation.ground_contact_confirmed is not True:
        return rejected("GROUND_CONTACT_UNCONFIRMED")
    try:
        contact_ray = image_ray(observation.ground_pixel)
    except (ValueError, TypeError, np.linalg.LinAlgError):
        return rejected("CONTACT_PIXEL_INVALID")
    if bearing is None:
        bearing = contact_ray
    if config.calibrated is not True:
        return rejected("METRIC_UNCALIBRATED")
    if (pose is None or current_map is None or not current_map.valid()
            or pose.map_ref != current_map or pose.image_ref != image.ref
            or current_map.device_session_id != image.ref.device_session_id
            or pose.tracking_state != "TRACKING" or pose.metric_scale_valid is not True
            or pose.association_valid is not True):
        return rejected("POSE_UNAVAILABLE")
    if (not _time_uncertainty(pose.time_uncertainty_ns)
            or observation.time_uncertainty_ns + pose.time_uncertainty_ns > INT64_MAX):
        return rejected("POSE_TIME_INVALID")
    try:
        association = associate_timepoints(
            observation.timestamp, pose.timestamp, max_delta_ns=config.max_pose_delta_ns,
            measurement_uncertainty_ns=observation.time_uncertainty_ns + pose.time_uncertainty_ns,
            freshness="FRESH",
        )
        if not association["valid"]:
            return rejected("POSE_TIME_INVALID")
        if not is_se3(pose.T_map_from_camera_ar):
            return rejected("POSE_UNAVAILABLE")
    except (ValueError, TypeError, KeyError, np.linalg.LinAlgError):
        return rejected("POSE_UNAVAILABLE")
    if (plane is None or plane.map_ref != current_map or plane.ground_confirmed is not True
            or plane.tracking_state != "TRACKING"):
        return rejected("GROUND_PLANE_UNAVAILABLE")
    if (not _time_uncertainty(plane.time_uncertainty_ns)
            or not _age_valid(observation.timestamp, plane.timestamp,
                              observation.time_uncertainty_ns + plane.time_uncertainty_ns,
                              config.max_plane_age_ns)):
        return rejected("PLANE_TIME_INVALID")
    transform = np.asarray(pose.T_map_from_camera_ar, dtype=np.float64)
    origin = transform[:3, 3]
    ray = transform[:3, :3] @ rotation_cv_from_ar() @ contact_ray
    try:
        normal = _vector(plane.normal, (3,))
        if not np.isclose(np.linalg.norm(normal), 1., rtol=0, atol=1e-9):
            raise ValueError("Ground plane normal is not unit length")
        if not math.isfinite(plane.offset_m):
            raise ValueError("Invalid ground plane offset")
    except (ValueError, TypeError):
        return rejected("GROUND_PLANE_INVALID")
    h = float(normal @ ray)
    if abs(h) < config.min_incidence_sine:
        return rejected("RAY_NEAR_PARALLEL")
    try:
        point, distance, jacobian = intersection_and_jacobian(origin, ray, normal, plane.offset_m)
    except ValueError:
        return rejected("INTERSECTION_INVALID")
    if joint_covariance is None:
        return rejected("UNCERTAINTY_UNKNOWN")
    try:
        covariance = _covariance(joint_covariance)
        # Require both numerator and denominator to retain their signs over
        # the configured first-order uncertainty margin.
        grad_h = np.r_[np.zeros(3), normal, ray, 0.]
        grad_g = np.r_[normal, np.zeros(3), origin, 1.]
        sigma_h = math.sqrt(max(0., float(grad_h @ covariance @ grad_h)))
        sigma_g = math.sqrt(max(0., float(grad_g @ covariance @ grad_g)))
        multiplier = config.uncertainty_sigma_multiplier
        g = float(normal @ origin + plane.offset_m)
        if abs(h) - multiplier * sigma_h < config.min_incidence_sine or abs(g) <= multiplier * sigma_g:
            return rejected("INTERSECTION_UNCERTAIN")
        covariance_m2 = jacobian @ covariance @ jacobian.T
        covariance_m2 = (covariance_m2 + covariance_m2.T) * .5
        if not np.all(np.isfinite(covariance_m2)):
            raise ValueError("Nonfinite propagated covariance")
        max_sigma = math.sqrt(max(0., float(np.linalg.eigvalsh(covariance_m2)[-1])))
    except (ValueError, TypeError, OverflowError, np.linalg.LinAlgError):
        return rejected("UNCERTAINTY_INVALID")
    if max_sigma > config.max_position_sigma_m:
        return rejected("POSITION_UNCERTAIN")
    try:
        supported = _support_margins(plane.support_vertices_m, normal, plane.offset_m,
                                     point, covariance_m2, multiplier)
    except (ValueError, TypeError):
        return rejected("PLANE_SUPPORT_INVALID")
    if not supported:
        return rejected("OUTSIDE_TRUSTED_SUPPORT")
    return GroundContactEstimate("VALID", bearing, point, distance, covariance_m2, current_map, source_image)
