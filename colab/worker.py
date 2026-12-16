#!/usr/bin/env python3
"""Google Drive bridge worker for Video Enhancer.

Run this file in a Google Colab GPU runtime. It watches MyDrive/VideoEnhancer/input,
processes videos with the official Real-ESRGAN x2plus model, and writes verified
MP4 files to output. No server, tunnel, or exposed port is created.
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import time
import traceback
import urllib.request
from fractions import Fraction
from pathlib import Path

DRIVE_ROOT = Path("/content/drive/MyDrive/VideoEnhancer")
INPUT_DIR = DRIVE_ROOT / "input"
PROCESSING_DIR = DRIVE_ROOT / "processing"
OUTPUT_DIR = DRIVE_ROOT / "output"
FAILED_DIR = DRIVE_ROOT / "failed"
LOG_DIR = DRIVE_ROOT / "logs"
WEIGHTS_DIR = Path("/content/VideoEnhancer_weights")
MODEL_URL = (
    "https://github.com/xinntao/Real-ESRGAN/releases/download/"
    "v0.2.1/RealESRGAN_x2plus.pth"
)
MODEL_PATH = WEIGHTS_DIR / "RealESRGAN_x2plus.pth"
POLL_SECONDS = 20
TILE_SIZE = 256
OUTPUT_PREFIX = "AI_Enhanced_"
VIDEO_EXTENSIONS = {".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v"}


def run(command: list[str], *, capture: bool = False) -> subprocess.CompletedProcess:
    return subprocess.run(
        command,
        check=True,
        text=True,
        stdout=subprocess.PIPE if capture else None,
        stderr=subprocess.PIPE if capture else None,
    )


def mount_drive() -> None:
    try:
        from google.colab import drive
    except ImportError as exc:
        raise RuntimeError("Jalankan worker ini dari Google Colab.") from exc
    drive.mount("/content/drive", force_remount=False)


def prepare_folders() -> None:
    for folder in (INPUT_DIR, PROCESSING_DIR, OUTPUT_DIR, FAILED_DIR, LOG_DIR):
        folder.mkdir(parents=True, exist_ok=True)
    WEIGHTS_DIR.mkdir(parents=True, exist_ok=True)


def check_runtime() -> None:
    if shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None:
        raise RuntimeError("FFmpeg/FFprobe tidak ditemukan pada runtime Colab.")
    import torch

    if not torch.cuda.is_available():
        raise RuntimeError(
            "GPU CUDA tidak tersedia. Pilih Runtime > Change runtime type > GPU, "
            "lalu jalankan ulang worker."
        )
    print(f"GPU aktif: {torch.cuda.get_device_name(0)}")
    print(f"PyTorch: {torch.__version__} | CUDA: {torch.version.cuda}")
    print("Inferensi menggunakan FP16 (half precision).")


def install_model_dependencies() -> None:
    """Prepare upstream source trees without running their fragile setup.py installers.

    Colab currently uses Python 3.13. BasicSR 1.4.2's legacy setup.py fails
    during package metadata generation on Python 3.13. Importing the upstream
    source trees directly avoids that packaging failure and does not replace
    the CUDA-enabled torch/torchvision already installed by Colab.
    """
    basicsr_dir = Path("/content/BasicSR")
    realesrgan_dir = Path("/content/Real-ESRGAN")

    if not basicsr_dir.exists():
        run(["git", "clone", "--depth", "1",
             "https://github.com/XPixelGroup/BasicSR.git", str(basicsr_dir)])
    if not realesrgan_dir.exists():
        run(["git", "clone", "--depth", "1",
             "https://github.com/xinntao/Real-ESRGAN.git", str(realesrgan_dir)])

    # Install only supporting libraries. --no-deps prevents pip from changing
    # Colab's preinstalled torch, torchvision, CUDA, or NumPy stack.
    run([
        sys.executable, "-m", "pip", "install", "--quiet", "--no-deps",
        "addict", "future", "lmdb", "opencv-python-headless", "Pillow",
        "PyYAML", "requests", "scikit-image", "scipy", "tqdm", "yapf",
    ])

    for source_dir in (str(basicsr_dir), str(realesrgan_dir)):
        if source_dir not in sys.path:
            sys.path.insert(0, source_dir)

    # Fail here with a useful diagnostic instead of starting a long video job
    # with an incomplete or incompatible Python environment.
    import basicsr  # noqa: F401
    import realesrgan  # noqa: F401
    print("BasicSR dan Real-ESRGAN source berhasil dimuat tanpa instalasi setup.py.")


def load_upsampler():
    import torch
    import torchvision

    # BasicSR 1.4.2 imports this legacy module path on newer torchvision.
    try:
        import torchvision.transforms.functional_tensor  # noqa: F401
    except ImportError:
        import sys as _sys
        _sys.modules["torchvision.transforms.functional_tensor"] = (
            torchvision.transforms.functional
        )

    from basicsr.archs.rrdbnet_arch import RRDBNet
    from realesrgan import RealESRGANer

    if not MODEL_PATH.exists() or MODEL_PATH.stat().st_size < 1_000_000:
        print("Mengunduh model resmi RealESRGAN_x2plus...")
        temporary = MODEL_PATH.with_suffix(".download")
        urllib.request.urlretrieve(MODEL_URL, temporary)
        if temporary.stat().st_size < 1_000_000:
            temporary.unlink(missing_ok=True)
            raise RuntimeError("Unduhan bobot model tidak lengkap.")
        temporary.replace(MODEL_PATH)

    network = RRDBNet(
        num_in_ch=3,
        num_out_ch=3,
        num_feat=64,
        num_block=23,
        num_grow_ch=32,
        scale=2,
    )
    upsampler = RealESRGANer(
        scale=2,
        model_path=str(MODEL_PATH),
        model=network,
        tile=TILE_SIZE,
        tile_pad=16,
        pre_pad=0,
        half=torch.cuda.is_available(),
        gpu_id=0,
    )
    print("Model Real-ESRGAN x2 siap (GPU FP16, tile 256).")
    return upsampler


def probe_video(path: Path) -> dict:
    result = run([
        "ffprobe", "-v", "error", "-select_streams", "v:0",
        "-show_entries",
        "stream=width,height,avg_frame_rate,r_frame_rate,duration,nb_frames:"
        "format=duration",
        "-of", "json", str(path),
    ], capture=True)
    data = json.loads(result.stdout)
    streams = data.get("streams", [])
    if not streams:
        raise RuntimeError("Video tidak memiliki stream video yang valid.")
    stream = streams[0]
    fps_text = stream.get("avg_frame_rate") or stream.get("r_frame_rate") or "30/1"
    fps = Fraction(fps_text)
    if fps <= 0:
        fps = Fraction(30, 1)
    duration_text = stream.get("duration") or data.get("format", {}).get("duration")
    duration = float(duration_text) if duration_text not in (None, "N/A") else 0.0
    return {
        "width": int(stream["width"]),
        "height": int(stream["height"]),
        "fps": fps,
        "duration": duration,
    }


def enhance_frames(source: Path, frame_dir: Path, output_frames: Path, upsampler) -> int:
    import cv2
    from tqdm.auto import tqdm

    frame_dir.mkdir(parents=True, exist_ok=True)
    output_frames.mkdir(parents=True, exist_ok=True)
    run([
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-i", str(source), "-map", "0:v:0", "-vsync", "0",
        str(frame_dir / "frame_%08d.png"),
    ])
    frames = sorted(frame_dir.glob("frame_*.png"))
    if not frames:
        raise RuntimeError("FFmpeg tidak berhasil mengekstrak frame.")

    for index, frame_path in enumerate(tqdm(frames, desc=f"Enhance {source.name}")):
        image = cv2.imread(str(frame_path), cv2.IMREAD_COLOR)
        if image is None:
            raise RuntimeError(f"Frame rusak/tidak dapat dibaca: {frame_path.name}")
        enhanced, _ = upsampler.enhance(image, outscale=2)
        destination = output_frames / frame_path.name
        if not cv2.imwrite(
            str(destination), enhanced,
            [cv2.IMWRITE_PNG_COMPRESSION, 1],
        ):
            raise RuntimeError(f"Gagal menyimpan frame: {destination.name}")
        if (index + 1) % 100 == 0:
            print(f"Frame selesai: {index + 1}/{len(frames)}")

    return len(frames)


def assemble_video(
    source: Path, output: Path, enhanced_frames: Path, fps: Fraction
) -> None:
    frame_pattern = str(enhanced_frames / "frame_%08d.png")
    run([
        "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
        "-framerate", f"{fps.numerator}/{fps.denominator}",
        "-i", frame_pattern,
        "-i", str(source),
        "-map", "0:v:0",
        "-map", "1:a?",
        "-map_metadata", "1",
        "-c:v", "libx264",
        "-preset", "veryfast",
        "-crf", "18",
        "-pix_fmt", "yuv420p",
        "-c:a", "aac",
        "-b:a", "192k",
        "-movflags", "+faststart",
        str(output),
    ])


def verify_output(source: Path, output: Path, expected_duration: float) -> None:
    if not output.exists() or output.stat().st_size < 100_000:
        raise RuntimeError("File output tidak ada atau ukurannya tidak wajar.")
    info = probe_video(output)
    if info["width"] <= 0 or info["height"] <= 0:
        raise RuntimeError("Resolusi video hasil tidak valid.")
    if expected_duration > 0 and info["duration"] > 0:
        tolerance = max(1.5, 3.0 / float(info["fps"]))
        if abs(info["duration"] - expected_duration) > tolerance:
            raise RuntimeError(
                "Durasi hasil berbeda terlalu jauh dari sumber: "
                f"{expected_duration:.2f}s -> {info['duration']:.2f}s."
            )
    run(["ffmpeg", "-v", "error", "-i", str(output), "-f", "null", "-"])


def write_job_log(name: str, text: str) -> None:
    stamp = time.strftime("%Y%m%d-%H%M%S")
    log_path = LOG_DIR / f"{stamp}_{name}.log"
    log_path.write_text(text, encoding="utf-8")


def process_video(source: Path, upsampler) -> None:
    job_path = PROCESSING_DIR / source.name
    source.replace(job_path)
    output = OUTPUT_DIR / f"{OUTPUT_PREFIX}{source.name}"
    temp_root = Path("/content/video_enhancer_work") / job_path.stem
    input_frames = temp_root / "input_frames"
    enhanced_frames = temp_root / "enhanced_frames"
    temp_output = temp_root / output.name

    try:
        metadata = probe_video(job_path)
        print(
            f"Memproses {job_path.name}: {metadata['width']}x{metadata['height']} "
            f"@ {metadata['fps']} fps, {metadata['duration']:.2f}s"
        )
        frame_count = enhance_frames(
            job_path, input_frames, enhanced_frames, upsampler
        )
        assemble_video(job_path, temp_output, enhanced_frames, metadata["fps"])
        verify_output(job_path, temp_output, metadata["duration"])

        # Publish only after the complete MP4 passes validation.
        shutil.move(str(temp_output), str(output))
        job_path.unlink()
        write_job_log(
            source.name,
            f"SUCCESS\nframes={frame_count}\noutput={output.name}\n"
            f"size={output.stat().st_size}\n",
        )
        print(f"SELESAI: {output}")
    except Exception:
        error_text = traceback.format_exc()
        write_job_log(source.name, f"FAILED\n{error_text}")
        failed_path = FAILED_DIR / source.name
        if job_path.exists():
            if failed_path.exists():
                failed_path = FAILED_DIR / (
                    f"{job_path.stem}_{int(time.time())}{job_path.suffix}"
                )
            job_path.replace(failed_path)
        print(f"GAGAL memproses {source.name}:\n{error_text}")
    finally:
        shutil.rmtree(temp_root, ignore_errors=True)
        try:
            import torch
            if torch.cuda.is_available():
                torch.cuda.empty_cache()
        except Exception:
            pass


def main() -> None:
    mount_drive()
    prepare_folders()
    check_runtime()
    install_model_dependencies()
    upsampler = load_upsampler()

    print("\nVideo Enhancer Worker aktif.")
    print(f"Pantau folder: {INPUT_DIR}")
    print(f"Folder hasil:  {OUTPUT_DIR}")
    print("Biarkan cell Colab tetap berjalan. Tekan Stop untuk menghentikan watcher.\n")

    while True:
        candidates = sorted(
            path for path in INPUT_DIR.iterdir()
            if path.is_file() and path.suffix.lower() in VIDEO_EXTENSIONS
            and not path.name.startswith(".")
        )
        for source in candidates:
            # Ignore a file that is still being uploaded/copied to Drive.
            first_size = source.stat().st_size
            time.sleep(2)
            if not source.exists() or source.stat().st_size != first_size:
                continue
            print(f"Video baru terdeteksi: {source.name}")
            process_video(source, upsampler)
        time.sleep(POLL_SECONDS)


if __name__ == "__main__":
    main()
