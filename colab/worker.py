#!/usr/bin/env python3
"""Video Enhancer Colab environment bootstrap.

Stage 1 only: mount Google Drive, create the agreed workspace folders,
and report available GPU/FFmpeg capabilities. Video processing is added
in a later project stage.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
from pathlib import Path


DRIVE_ROOT = Path("/content/drive/MyDrive/VideoEnhancer")
FOLDER_NAMES = ("input", "processing", "output", "failed", "logs")


def mount_google_drive() -> None:
    """Mount the user's Google Drive from a Google Colab runtime."""
    try:
        from google.colab import drive
    except ImportError as exc:
        raise RuntimeError(
            "This script must be run inside Google Colab, not a local Python runtime."
        ) from exc

    drive.mount("/content/drive", force_remount=False)


def prepare_workspace() -> None:
    """Create the standard Drive Bridge folder structure."""
    for name in FOLDER_NAMES:
        (DRIVE_ROOT / name).mkdir(parents=True, exist_ok=True)

    print(f"Workspace ready: {DRIVE_ROOT}")
    for name in FOLDER_NAMES:
        print(f"  - {name}/")


def report_command(name: str, args: list[str]) -> bool:
    executable = shutil.which(name)
    if not executable:
        print(f"{name}: not found")
        return False

    result = subprocess.run(
        [executable, *args],
        check=False,
        capture_output=True,
        text=True,
    )
    output = (result.stdout or result.stderr).strip()
    first_line = output.splitlines()[0] if output else f"exit code {result.returncode}"
    print(f"{name}: {first_line}")
    return result.returncode == 0


def report_runtime() -> None:
    print(f"Python: {sys.version.split()[0]}")
    print(f"Colab runtime: {'yes' if 'COLAB_RELEASE_TAG' in os.environ else 'unknown'}")
    gpu_available = report_command("nvidia-smi", ["--query-gpu=name,memory.total", "--format=csv,noheader"])
    report_command("ffmpeg", ["-version"])

    if not gpu_available:
        print("GPU unavailable. Select Runtime > Change runtime type > GPU in Colab.")
    else:
        print("GPU detected. The exact GPU model depends on Colab availability.")


def main() -> None:
    mount_google_drive()
    prepare_workspace()
    report_runtime()
    print("Bootstrap complete. No video has been uploaded, moved, or processed.")


if __name__ == "__main__":
    main()
