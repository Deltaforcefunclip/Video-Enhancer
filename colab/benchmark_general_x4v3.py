#!/usr/bin/env python3
"""Benchmark Real-ESRGAN General x4v3 on a Drive video in Colab T4.

This is an isolated benchmark: it does not move/delete the source video and
does not change the production worker. Output is written to
MyDrive/VideoEnhancer/benchmark/.
"""
from __future__ import annotations

import json
import shutil
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

DRIVE_ROOT = Path("/content/drive/MyDrive/VideoEnhancer")
INPUT_DIR = DRIVE_ROOT / "input"
BENCHMARK_DIR = DRIVE_ROOT / "benchmark"
WORK_DIR = Path("/content/video_enhancer_x4v3_benchmark")
WEIGHTS_DIR = Path("/content/VideoEnhancer_weights")
MODEL_URLS = (
    "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-general-x4v3.pth",
)
MODEL_PATH = WEIGHTS_DIR / "realesr-general-x4v3.pth"
MODEL_MIN_BYTES = 1_000_000
OUTSCALE = 2.0
MAX_RETRIES_PER_SOURCE = 3
VIDEO_EXTENSIONS = {".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v"}


def run(command: list[str], capture: bool = False) -> subprocess.CompletedProcess:
    return subprocess.run(
        command,
        check=True,
        text=True,
        stdout=subprocess.PIPE if capture else None,
        stderr=subprocess.PIPE if capture else None,
    )


def mount_drive() -> None:
    # This script is launched with !python in a Colab notebook. A subprocess
    # has no active IPython kernel, so google.colab.drive.mount() cannot run here.
    # Mount Drive in a notebook cell first; this process then reuses that mount.
    if not Path("/content/drive/MyDrive").is_dir():
        raise RuntimeError(
            "Google Drive belum ter-mount. Jalankan di cell Colab tersendiri:\\n"
            "from google.colab import drive\\n"
            "drive.mount('/content/drive')\\n"
            "Setelah otorisasi selesai, jalankan ulang benchmark."
        )
    print("Google Drive sudah ter-mount; memakai mount yang aktif.")


def download_model() -> None:
    import requests

    WEIGHTS_DIR.mkdir(parents=True, exist_ok=True)
    if MODEL_PATH.exists() and MODEL_PATH.stat().st_size >= MODEL_MIN_BYTES:
        print(f"Bobot x4v3 sudah tersedia: {MODEL_PATH}")
        return

    temporary = MODEL_PATH.with_suffix(".download")
    temporary.unlink(missing_ok=True)
    errors: list[str] = []
    for url in MODEL_URLS:
        for attempt in range(1, MAX_RETRIES_PER_SOURCE + 1):
            try:
                print(
                    f"Unduh model General x4v3 dari {url.split('/')[2]} "
                    f"(percobaan {attempt}/{MAX_RETRIES_PER_SOURCE})..."
                )
                downloaded = 0
                with requests.get(
                    url,
                    stream=True,
                    timeout=(30, 180),
                    headers={"User-Agent": "VideoEnhancer-Colab-Benchmark/1.0"},
                ) as response:
                    response.raise_for_status()
                    with temporary.open("wb") as target:
                        for chunk in response.iter_content(chunk_size=8 * 1024 * 1024):
                            if chunk:
                                target.write(chunk)
                                downloaded += len(chunk)
                if downloaded < MODEL_MIN_BYTES:
                    raise RuntimeError(f"File model terlalu kecil: {downloaded:,} byte.")
                temporary.replace(MODEL_PATH)
                print(f"Model x4v3 siap ({downloaded / 1_000_000:.1f} MB).")
                return
            except Exception as exc:
                errors.append(f"{url} percobaan {attempt}: {type(exc).__name__}: {exc}")
                temporary.unlink(missing_ok=True)
                print(f"Unduhan gagal: {type(exc).__name__}: {exc}")
                time.sleep(min(3 * attempt, 10))
    raise RuntimeError("Tidak berhasil mengunduh model x4v3.\n" + "\n".join(errors))


def build_upsampler():
    import torch
    from realesrgan import RealESRGANer
    from realesrgan.archs.srvgg_arch import SRVGGNetCompact

    model = SRVGGNetCompact(
        num_in_ch=3,
        num_out_ch=3,
        num_feat=64,
        num_conv=32,
        upscale=4,
        act_type="prelu",
    )
    upsampler = RealESRGANer(
        scale=4,
        model_path=str(MODEL_PATH),
        model=model,
        tile=0,
        tile_pad=10,
        pre_pad=0,
        half=True,
        gpu_id=0,
    )
    upsampler.model.eval()
    print("Model realesr-general-x4v3 siap di Tesla T4 (FP16).")
    print("Output disetel 2x agar ukuran hasil sebanding dengan worker x2plus.")
    return upsampler


def probe(path: Path) -> dict:
    result = run([
        "ffprobe", "-v", "error", "-select_streams", "v:0",
        "-show_entries", "stream=width,height,avg_frame_rate,duration:format=duration",
        "-of", "json", str(path),
    ], capture=True)
    data = json.loads(result.stdout)
    stream = data["streams"][0]
    duration = stream.get("duration") or data.get("format", {}).get("duration") or "0"
    from fractions import Fraction
    fps = Fraction(stream.get("avg_frame_rate") or "30/1")
    return {
        "width": int(stream["width"]),
        "height": int(stream["height"]),
        "fps": fps,
        "duration": float(duration),
    }


def choose_source() -> Path:
    files = sorted(
        (p for p in INPUT_DIR.iterdir()
         if p.is_file() and p.suffix.lower() in VIDEO_EXTENSIONS),
        key=lambda p: p.stat().st_mtime,
        reverse=True,
    )
    if not files:
        raise RuntimeError(
            f"Tidak ada video di {INPUT_DIR}. Letakkan/copy video uji ke folder input "
            "setelah worker produksi dihentikan."
        )
    print(f"Video uji dipilih: {files[0].name}")
    return files[0]


def main() -> None:
    import torch

    mount_drive()
    INPUT_DIR.mkdir(parents=True, exist_ok=True)
    BENCHMARK_DIR.mkdir(parents=True, exist_ok=True)
    if not torch.cuda.is_available():
        raise RuntimeError("GPU CUDA tidak tersedia. Pilih runtime GPU Tesla T4.")
    print(f"GPU: {torch.cuda.get_device_name(0)} | PyTorch: {torch.__version__}")
    print(f"CUDA: {torch.version.cuda} | FP16 aktif.")

    # Reuse the tested source-tree/dependency preparation from the production worker.
    sys.path.insert(0, str(Path("/content")))
    import importlib.util
    worker_path = Path("/content/video_enhancer_worker.py")
    if not worker_path.exists():
        raise RuntimeError(
            "File /content/video_enhancer_worker.py tidak ditemukan. "
            "Jalankan dulu cell notebook utama sampai worker.py terunduh, "
            "lalu Stop worker sebelum menjalankan benchmark."
        )
    spec = importlib.util.spec_from_file_location("video_enhancer_worker", worker_path)
    worker = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(worker)
    worker.install_model_dependencies()

    # Import OpenCV/tqdm after dependency preparation to avoid stale module handles.
    import cv2
    from tqdm.auto import tqdm

    source = choose_source()
    metadata = probe(source)
    print(
        f"Sumber: {metadata['width']}x{metadata['height']} @ {metadata['fps']} fps, "
        f"{metadata['duration']:.2f} detik"
    )
    download_model()
    upsampler = build_upsampler()

    job_dir = WORK_DIR / source.stem
    input_frames = job_dir / "input_frames"
    output_frames = job_dir / "output_frames"
    job_dir.mkdir(parents=True, exist_ok=True)
    input_frames.mkdir(parents=True, exist_ok=True)
    output_frames.mkdir(parents=True, exist_ok=True)

    try:
        run([
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-i", str(source), "-map", "0:v:0", "-vsync", "0",
            str(input_frames / "frame_%08d.png"),
        ])
        frames = sorted(input_frames.glob("frame_*.png"))
        if not frames:
            raise RuntimeError("Tidak ada frame yang berhasil diekstrak.")

        torch.backends.cudnn.benchmark = True
        torch.cuda.reset_peak_memory_stats()
        started = time.perf_counter()
        progress = tqdm(frames, desc="General x4v3", unit="frame")
        for index, frame_path in enumerate(progress, start=1):
            image = cv2.imread(str(frame_path), cv2.IMREAD_COLOR)
            if image is None:
                raise RuntimeError(f"Frame tidak dapat dibaca: {frame_path.name}")
            with torch.inference_mode():
                enhanced, _ = upsampler.enhance(image, outscale=OUTSCALE)
            if not cv2.imwrite(
                str(output_frames / frame_path.name),
                enhanced,
                [cv2.IMWRITE_PNG_COMPRESSION, 0],
            ):
                raise RuntimeError(f"Gagal menyimpan {frame_path.name}")
            elapsed = max(time.perf_counter() - started, 0.001)
            progress.set_postfix(
                fps=f"{index / elapsed:.2f}",
                elapsed=f"{elapsed:.0f}s",
            )
            if index % 25 == 0 or index == len(frames):
                print(
                    f"Frame {index}/{len(frames)} | "
                    f"{index / elapsed:.2f} frame/detik"
                )

        inference_seconds = time.perf_counter() - started
        output_name = f"BENCH_General_x4v3_2x_{source.stem}.mp4"
        local_output = job_dir / output_name
        drive_output = BENCHMARK_DIR / output_name
        run([
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-framerate", f"{metadata['fps'].numerator}/{metadata['fps'].denominator}",
            "-i", str(output_frames / "frame_%08d.png"),
            "-i", str(source),
            "-map", "0:v:0", "-map", "1:a?",
            "-map_metadata", "1",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "18",
            "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "192k",
            "-movflags", "+faststart", str(local_output),
        ])
        shutil.copy2(local_output, drive_output)

        total_seconds = time.perf_counter() - started
        peak_vram_gb = torch.cuda.max_memory_allocated() / (1024 ** 3)
        report = {
            "model": "realesr-general-x4v3",
            "scale": OUTSCALE,
            "precision": "FP16",
            "gpu": torch.cuda.get_device_name(0),
            "input": source.name,
            "input_width": metadata["width"],
            "input_height": metadata["height"],
            "input_duration_seconds": metadata["duration"],
            "input_fps": str(metadata["fps"]),
            "frames": len(frames),
            "inference_seconds": round(inference_seconds, 2),
            "inference_fps": round(len(frames) / max(inference_seconds, 0.001), 3),
            "total_seconds_including_encode": round(total_seconds, 2),
            "peak_allocated_vram_gb": round(peak_vram_gb, 3),
            "output": str(drive_output),
        }
        report_path = BENCHMARK_DIR / f"{source.stem}_general_x4v3_report.json"
        report_path.write_text(json.dumps(report, indent=2), encoding="utf-8")
        print("\n=== BENCHMARK SELESAI ===")
        print(json.dumps(report, indent=2))
        print(f"Video hasil: {drive_output}")
        print(f"Laporan: {report_path}")
    finally:
        shutil.rmtree(job_dir, ignore_errors=True)
        torch.cuda.empty_cache()


if __name__ == "__main__":
    main()
