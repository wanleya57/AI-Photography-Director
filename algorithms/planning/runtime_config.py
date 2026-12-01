"""B20 / F10: Reproducible runtime configuration, strict validation, and SHA-256 manifest.

Fixes F10 defects:
- Rejects NaN/Inf/non-positive max_plan_latency_ms and invalid openblas_num_threads.
- build_reproducibility_manifest strictly raises FileNotFoundError on missing tracked files.
- Records Python version, scientific dependency versions, and git HEAD commit SHA.
"""

from dataclasses import asdict, dataclass
import hashlib
import json
import math
from pathlib import Path
import importlib.metadata
import platform
import subprocess
from typing import Sequence

from algorithms.planning.probabilistic import CalibrationGate


@dataclass(frozen=True)
class RuntimePolicySwitch:
    default_policy: str = "CGLS"  # Safe production default: "DIRECT" or "CGLS"
    fallback_policy: str = "DIRECT"
    enable_2d_fallback: bool = True
    enable_metric_3d_guidance: bool = False  # Enabled only after PoC-02 calibration
    experimental_probabilistic_policy: str | None = None  # "NEI" or "DVAPS"
    calibration_gate: CalibrationGate = CalibrationGate()
    max_plan_latency_ms: float = 50.0
    openblas_num_threads: int = 1

    def __post_init__(self):
        if not isinstance(self.calibration_gate, CalibrationGate):
            raise ValueError("A validated CalibrationGate is required")
        if type(self.enable_2d_fallback) is not bool or type(self.enable_metric_3d_guidance) is not bool:
            raise ValueError("Guidance switches must be explicit booleans")
        if self.enable_metric_3d_guidance and not self.calibration_gate.h1_passed:
            raise ValueError("Metric 3D guidance requires H1 validation")
        if not isinstance(self.default_policy, str) or self.default_policy.upper() not in ("DIRECT", "CGLS"):
            raise ValueError("Safe default_policy must be DIRECT or CGLS")
        if not isinstance(self.fallback_policy, str) or self.fallback_policy.upper() not in ("DIRECT", "CGLS"):
            raise ValueError("fallback_policy must be DIRECT or CGLS")
        if (isinstance(self.max_plan_latency_ms, bool)
                or not math.isfinite(self.max_plan_latency_ms) or self.max_plan_latency_ms <= 0.0):
            raise ValueError("max_plan_latency_ms must be finite and positive")
        if isinstance(self.openblas_num_threads, bool) or not isinstance(self.openblas_num_threads, int) or self.openblas_num_threads < 1:
            raise ValueError("openblas_num_threads must be a positive integer")

    def resolve_active_policy(self) -> tuple[str, str | None]:
        """Return (active_policy, reason_if_downgraded)."""
        exp = self.experimental_probabilistic_policy
        if exp is None:
            return self.default_policy.upper(), None
        exp_u = exp.upper()
        if exp_u not in ("NEI", "DVAPS"):
            return self.default_policy.upper(), "UNKNOWN_EXPERIMENTAL_POLICY"
        if not self.calibration_gate.probabilistic_allowed:
            return self.default_policy.upper(), "CALIBRATION_GATE_CLOSED"
        return exp_u, None

    def config_sha256(self) -> str:
        payload = json.dumps(asdict(self), sort_keys=True, separators=(",", ":")).encode("utf-8")
        return hashlib.sha256(payload).hexdigest()


def file_sha256(path: Path) -> str:
    h = hashlib.sha256()
    with Path(path).open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _detect_git_head(repo_root: Path) -> str | None:
    if not (repo_root / ".git").exists():
        return None
    try:
        out = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=str(repo_root), stderr=subprocess.DEVNULL, text=True
        ).strip()
        return out or None
    except (OSError, subprocess.CalledProcessError):
        return None


def _detect_dependencies() -> dict[str, str | None]:
    deps: dict[str, str | None] = {}
    for pkg in ("numpy", "scipy", "Pillow", "pydantic", "PyYAML", "jsonschema", "pytest", "matplotlib"):
        try:
            deps[pkg] = importlib.metadata.version(pkg)
        except importlib.metadata.PackageNotFoundError:
            deps[pkg] = None
    return deps


def build_reproducibility_manifest(
    repo_root: Path,
    tracked_relative_paths: Sequence[str],
    switch: RuntimePolicySwitch,
    *,
    strict: bool = True,
) -> dict:
    """Generate a strict manifest recording environment, git HEAD, config & file SHA-256 hashes."""
    root = Path(repo_root).resolve()
    file_hashes: dict[str, str] = {}
    missing: list[str] = []
    for rel in sorted(tracked_relative_paths):
        p = (root / rel).resolve()
        if Path(rel).is_absolute() or not p.is_relative_to(root):
            raise ValueError(f"Manifest path must be inside the repository: {rel}")
        if p.is_file():
            file_hashes[rel] = file_sha256(p)
        else:
            missing.append(rel)
    if strict and missing:
        raise FileNotFoundError(f"Missing tracked files in manifest: {missing}")

    active_policy, downgrade_reason = switch.resolve_active_policy()
    return {
        "schema_version": "b20-manifest-v2",
        "python_version": platform.python_version(),
        "dependencies": _detect_dependencies(),
        "local_git_head": _detect_git_head(root),
        "active_policy": active_policy,
        "downgrade_reason": downgrade_reason,
        "config_sha256": switch.config_sha256(),
        "switch": asdict(switch),
        "repro_command": f"OPENBLAS_NUM_THREADS={switch.openblas_num_threads} python -m pytest",
        "repro_command_powershell": f"$env:OPENBLAS_NUM_THREADS='{switch.openblas_num_threads}'; python -m pytest",
        "repro_command_android_powershell": "Run from android: .\\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :app:lintDebug",
        "file_sha256": file_hashes,
        "missing_paths": missing,
    }


_REPRO_PATHS = (
    "algorithms", "contracts", "experiments/*.py", "experiments/demos", "experiments/planning",
    "experiments/templates", "experiments/tests", "experiments/records", "tests", "requirements.txt", "pytest.ini",
    "android/app/src", "android/app/build.gradle.kts", "android/build.gradle.kts",
    "android/settings.gradle.kts", "android/gradle.properties", "android/gradle", "android/keystore/debug.keystore",
    "android/app/proguard-rules.pro", "android/.gitignore",
    "android/gradlew", "android/gradlew.bat",
)


def main() -> None:
    root = Path(__file__).resolve().parents[2]
    paths = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", *_REPRO_PATHS],
        cwd=root, encoding="utf-8",
    ).split("\0")
    manifest = build_reproducibility_manifest(root, sorted(set(paths) - {""}), RuntimePolicySwitch())
    dirty = subprocess.check_output(
        ["git", "status", "--porcelain", "--untracked-files=all", "--", *_REPRO_PATHS],
        cwd=root, encoding="utf-8",
    )
    manifest["repro_paths_dirty"] = bool(dirty)
    print(json.dumps(manifest, ensure_ascii=True, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()
