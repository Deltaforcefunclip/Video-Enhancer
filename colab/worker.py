#!/usr/bin/env python3
"""Production ONNX worker for Video Enhancer (Google Colab + Google Drive).

Uses the validated Benchmark_ONNX_Original pipeline: texture input 540 px,
HUD detail residual C55, original FP32 model inputs, depth relighting, and
FFmpeg audio mux. No HTTP server, tunnel, or exposed port is created.
"""

from __future__ import annotations

import importlib.util
import json
import math
import shutil
import subprocess
import sys
import time
import traceback
import threading
from datetime import datetime, timezone
from fractions import Fraction
from pathlib import Path

DRIVE_ROOT = Path("/content/drive/MyDrive/VideoEnhancer")
MODEL_DIR = DRIVE_ROOT / "models"
INPUT_DIR = DRIVE_ROOT / "input"
PROCESSING_DIR = DRIVE_ROOT / "processing"
OUTPUT_DIR = DRIVE_ROOT / "output"
FAILED_DIR = DRIVE_ROOT / "failed"
LOG_DIR = DRIVE_ROOT / "logs"
STATUS_FILE = DRIVE_ROOT / "worker_status.json"
TEMP_ROOT = Path("/content/video_enhancer_work")

POLL_SECONDS = 20
OUTPUT_PREFIX = "AI_Enhanced_"
VIDEO_EXTENSIONS = {".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v"}

# Keep the proven benchmark settings unchanged (INPUT540_C55).
UPSCALE = False
TEXTURE_STRENGTH = 1.0
RELIGHT_INTENSITY = 0.25
SHADOW_INTENSITY = 0.20
HUD_DETAIL_STRENGTH = 0.55
AI_LONG_SIDE = 540
OUTPUT_FPS_OVERRIDE = 0

_STATUS_LOCK = threading.Lock()
_STATUS = {
    "status": "STARTING",
    "mode": "IDLE",
    "gpu": "Unknown",
    "current_file": "",
    "processed_frames": 0,
    "total_frames": 0,
    "message": "Worker sedang menyiapkan model",
}


def update_worker_status(**values) -> None:
    with _STATUS_LOCK:
        _STATUS.update(values)


def write_worker_status() -> None:
    with _STATUS_LOCK:
        payload = dict(_STATUS)
    payload["updated_at"] = int(time.time())
    payload["updated_at_iso"] = datetime.now(timezone.utc).isoformat()
    temporary = STATUS_FILE.with_suffix(".json.tmp")
    try:
        temporary.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        temporary.replace(STATUS_FILE)
    except Exception as exc:
        print(f"Gagal memperbarui heartbeat Drive: {exc}")


def heartbeat_loop() -> None:
    while True:
        write_worker_status()
        time.sleep(15)


def run(command: list[str], *, capture: bool = False) -> subprocess.CompletedProcess:
    return subprocess.run(
        command,
        check=True,
        text=True,
        stdout=subprocess.PIPE if capture else None,
        stderr=subprocess.PIPE if capture else None,
    )


def mount_drive() -> None:
    # Autentikasi Drive hanya dilakukan oleh sel notebook khusus.
    # Worker tidak pernah memanggil drive.mount(), sehingga aman dijalankan
    # melalui runpy maupun proses Python biasa setelah mount selesai.
    my_drive = Path("/content/drive/MyDrive")
    if not my_drive.is_dir():
        raise RuntimeError(
            "Folder Google Drive belum tersedia di /content/drive/MyDrive. "
            "Jalankan sel pertama notebook untuk mount dan otorisasi Google Drive, "
            "lalu jalankan sel worker."
        )
    print("Google Drive terdeteksi; mount dilewati oleh worker.")


def prepare_folders() -> None:
    for folder in (MODEL_DIR, INPUT_DIR, PROCESSING_DIR, OUTPUT_DIR, FAILED_DIR, LOG_DIR):
        folder.mkdir(parents=True, exist_ok=True)
    TEMP_ROOT.mkdir(parents=True, exist_ok=True)


def install_dependencies() -> None:
    if shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None:
        raise RuntimeError("FFmpeg/FFprobe tidak tersedia pada runtime Colab.")
    if importlib.util.find_spec("onnxruntime") is None:
        run([sys.executable, "-m", "pip", "install", "-q", "onnxruntime-gpu"])
    if importlib.util.find_spec("cv2") is None:
        run([sys.executable, "-m", "pip", "install", "-q", "opencv-python-headless"])
    import numpy  # noqa: F401
    import cv2  # noqa: F401
    import onnxruntime as ort
    print(f"NumPy: {numpy.__version__} | OpenCV: {cv2.__version__}")
    print(f"ONNX Runtime: {ort.__version__} | providers: {ort.get_available_providers()}")
    if "CUDAExecutionProvider" not in ort.get_available_providers():
        raise RuntimeError(
            "CUDAExecutionProvider tidak tersedia. Pastikan Colab memakai GPU T4 "
            "dan paket onnxruntime-gpu berhasil terpasang."
        )
    try:
        print(subprocess.check_output(["nvidia-smi", "-L"], text=True).strip())
    except Exception as exc:
        raise RuntimeError("GPU NVIDIA tidak terdeteksi oleh runtime Colab.") from exc


def probe_video(path: Path) -> dict:
    result = run([
        "ffprobe", "-v", "error", "-select_streams", "v:0",
        "-show_entries",
        "stream=width,height,avg_frame_rate,r_frame_rate,duration:format=duration",
        "-of", "json", str(path),
    ], capture=True)
    data = json.loads(result.stdout)
    streams = data.get("streams", [])
    if not streams:
        raise RuntimeError("Video tidak memiliki stream video yang valid.")
    stream = streams[0]
    fps_text = stream.get("avg_frame_rate") or stream.get("r_frame_rate") or "30/1"
    try:
        source_fps = Fraction(fps_text)
    except Exception:
        source_fps = Fraction(30, 1)
    if source_fps <= 0:
        source_fps = Fraction(30, 1)
    duration_text = stream.get("duration") or data.get("format", {}).get("duration")
    duration = float(duration_text) if duration_text not in (None, "N/A") else 0.0
    return {
        "width": int(stream["width"]),
        "height": int(stream["height"]),
        "fps_fraction": source_fps,
        "fps": float(source_fps),
        "duration": duration,
    }


def even(value: float) -> int:
    return max(2, (int(round(value)) // 2) * 2)


def create_sessions():
    import onnxruntime as ort
    import numpy as np

    texture_path = MODEL_DIR / "realesr_texture.onnx"
    depth_path = MODEL_DIR / "model_quantized.onnx"
    depth_data_path = MODEL_DIR / "model_quantized.onnx_data"
    for path in (texture_path, depth_path, depth_data_path):
        if not path.is_file() or path.stat().st_size == 0:
            raise FileNotFoundError(f"Model wajib tidak ditemukan/kosong: {path}")
        print(f"Model OK: {path.name} ({path.stat().st_size / 1024 / 1024:.2f} MB)")

    options = ort.SessionOptions()
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    options.intra_op_num_threads = 4
    options.inter_op_num_threads = 1
    providers = [("CUDAExecutionProvider", {"device_id": 0}), "CPUExecutionProvider"]

    texture_session = ort.InferenceSession(
        str(texture_path), sess_options=options, providers=providers
    )
    depth_session = ort.InferenceSession(
        str(depth_path), sess_options=options, providers=providers
    )
    print("Texture providers:", texture_session.get_providers())
    print("Depth providers:", depth_session.get_providers())
    if (
        "CUDAExecutionProvider" not in texture_session.get_providers()
        or "CUDAExecutionProvider" not in depth_session.get_providers()
    ):
        raise RuntimeError("Kedua model wajib aktif pada CUDAExecutionProvider.")

    texture_input_name = texture_session.get_inputs()[0].name
    depth_input_name = depth_session.get_inputs()[0].name

    # Validate model scale exactly as in the benchmark.
    dummy = np.zeros((1, 3, 64, 64), dtype=np.float32)
    dummy_output = texture_session.run(
        None, {texture_input_name: dummy}
    )[0]
    scale = int(dummy_output.shape[2] // 64)
    if scale < 2:
        scale = 4
    print(f"Texture model scale: x{scale}; input tensor: FP32")
    return texture_session, depth_session, texture_input_name, depth_input_name, scale


class FrameEnhancer:
    """Stateful equivalent of the validated benchmark's per-frame pipeline."""

    def __init__(self, sessions, source_width: int, source_height: int, fps: int):
        import numpy as np
        import cv2

        (
            self.texture_session,
            self.depth_session,
            self.texture_input_name,
            self.depth_input_name,
            self.scale,
        ) = sessions
        self.np = np
        self.cv2 = cv2
        self.fps = fps
        long_side = max(source_width, source_height)
        target_long = 1920 if UPSCALE else min(long_side, 1920)
        ratio = target_long / long_side
        self.out_w = even(source_width * ratio)
        self.out_h = even(source_height * ratio)

        if self.out_w >= self.out_h:
            self.ai_w = even(AI_LONG_SIDE)
            self.ai_h = max(64, even(AI_LONG_SIDE * self.out_h / self.out_w))
        else:
            self.ai_h = even(AI_LONG_SIDE)
            self.ai_w = max(64, even(AI_LONG_SIDE * self.out_w / self.out_h))

        self.depth_previous = None
        self.depth_dark = None
        self.depth_light = None
        self.depth_every = max(3, fps // 6)

        self.mean = np.array([0.485, 0.456, 0.406], np.float32)
        self.std = np.array([0.229, 0.224, 0.225], np.float32)
        bump = 12.0
        light_length = math.sqrt(0.5 * 0.5 + 0.6 * 0.6 + 0.62 * 0.62)
        self.lx = -0.5 / light_length
        self.ly = -0.6 / light_length
        self.lz = 0.62 / light_length
        print(
            f"Output {self.out_w}x{self.out_h} | AI input {self.ai_w}x{self.ai_h} "
            f"| C{int(HUD_DETAIL_STRENGTH * 100):02d}"
        )

    def texture_infer(self, rgb):
        np, cv2 = self.np, self.cv2
        interpolation = cv2.INTER_AREA if rgb.shape[1] > self.ai_w else cv2.INTER_CUBIC
        small = cv2.resize(rgb, (self.ai_w, self.ai_h), interpolation=interpolation)
        tensor = np.transpose(small.astype(np.float32) / 255.0, (2, 0, 1))[None, ...]
        result = self.texture_session.run(
            None, {self.texture_input_name: tensor}
        )[0]
        result = np.clip(result[0].transpose(1, 2, 0), 0, 1)
        return np.rint(result * 255).astype(np.uint8)

    def depth_infer(self, rgb):
        np, cv2 = self.np, self.cv2
        small = cv2.resize(rgb, (168, 168), interpolation=cv2.INTER_AREA)
        tensor = (small.astype(np.float32) / 255.0 - self.mean) / self.std
        tensor = np.transpose(tensor, (2, 0, 1))[None, ...].astype(np.float32)
        raw = self.depth_session.run(
            None, {self.depth_input_name: tensor}
        )[0]
        raw = np.asarray(raw).squeeze().astype(np.float32)
        low, high = np.percentile(raw, [2, 98])
        depth = np.clip((raw - low) / max(float(high - low), 1e-5), 0, 1)
        depth = depth.astype(np.float32)
        if self.depth_previous is not None and self.depth_previous.shape == depth.shape:
            depth = self.depth_previous * 0.4 + depth * 0.6
        self.depth_previous = depth

        blurred = cv2.blur(depth, (15, 15), borderType=cv2.BORDER_REPLICATE)
        dx = cv2.Sobel(depth, cv2.CV_32F, 1, 0, ksize=3) / 8.0
        dy = cv2.Sobel(depth, cv2.CV_32F, 0, 1, ksize=3) / 8.0
        nx, ny = -dx * 12.0, -dy * 12.0
        inverse = 1.0 / np.sqrt(nx * nx + ny * ny + 1.0)
        shade = (nx * self.lx + ny * self.ly + self.lz) * inverse - self.lz
        ambient_occlusion = np.maximum(0.0, blurred - depth)
        light_add = np.clip(
            RELIGHT_INTENSITY * np.maximum(0, shade) * 1.1, 0, 0.4
        )
        darken = np.clip(
            SHADOW_INTENSITY * (np.maximum(0, -shade) + ambient_occlusion * 2.5),
            0, 0.55,
        )
        self.depth_dark = np.clip(1.0 - darken, 0, 1).astype(np.float32)
        self.depth_light = np.clip(light_add, 0, 1).astype(np.float32)

    def process(self, bgr, frame_index: int):
        np, cv2 = self.np, self.cv2
        rgb = cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB)

        if TEXTURE_STRENGTH > 0.05:
            ai = self.texture_infer(rgb)
            enhanced = cv2.resize(
                ai, (self.out_w, self.out_h), interpolation=cv2.INTER_LANCZOS4
            )
            if TEXTURE_STRENGTH < 0.98:
                base = cv2.resize(
                    rgb, (self.out_w, self.out_h), interpolation=cv2.INTER_LANCZOS4
                )
                enhanced = cv2.addWeighted(
                    base, 1 - TEXTURE_STRENGTH, enhanced, TEXTURE_STRENGTH, 0
                )
        else:
            enhanced = cv2.resize(
                rgb, (self.out_w, self.out_h), interpolation=cv2.INTER_LANCZOS4
            )

        if RELIGHT_INTENSITY > 0.05 or SHADOW_INTENSITY > 0.05:
            if self.depth_dark is None or frame_index % self.depth_every == 0:
                self.depth_infer(rgb)
            dark = cv2.resize(
                self.depth_dark, (self.out_w, self.out_h), interpolation=cv2.INTER_LINEAR
            )
            light = cv2.resize(
                self.depth_light, (self.out_w, self.out_h), interpolation=cv2.INTER_LINEAR
            )
            frame = enhanced.astype(np.float32) / 255.0
            frame = frame * dark[..., None]
            frame = 1.0 - (1.0 - frame) * (1.0 - light[..., None])
            enhanced = np.clip(frame * 255.0, 0, 255).astype(np.uint8)

        # Exact C55 high-frequency HUD/text residual from the benchmark.
        original_base = cv2.resize(
            rgb, (self.out_w, self.out_h), interpolation=cv2.INTER_LANCZOS4
        )
        smooth = cv2.GaussianBlur(original_base, (0, 0), sigmaX=1.2, sigmaY=1.2)
        detail = original_base.astype(np.float32) - smooth.astype(np.float32)
        restored = np.clip(
            enhanced.astype(np.float32) + detail * HUD_DETAIL_STRENGTH, 0, 255
        ).astype(np.uint8)
        return cv2.cvtColor(restored, cv2.COLOR_RGB2BGR)


def verify_output(source: Path, output: Path, expected_duration: float) -> None:
    if not output.is_file() or output.stat().st_size < 100_000:
        raise RuntimeError("Output tidak ada atau ukuran file tidak wajar.")
    info = probe_video(output)
    if info["width"] <= 0 or info["height"] <= 0:
        raise RuntimeError("Resolusi output tidak valid.")
    if expected_duration > 0 and info["duration"] > 0:
        tolerance = max(1.5, 3.0 / float(info["fps_fraction"]))
        if abs(info["duration"] - expected_duration) > tolerance:
            raise RuntimeError(
                f"Durasi output berbeda: {expected_duration:.2f}s -> "
                f"{info['duration']:.2f}s."
            )
    # Decode validation catches truncated/corrupt MP4 files.
    run(["ffmpeg", "-v", "error", "-i", str(output), "-f", "null", "-"])


def write_job_log(name: str, message: str) -> None:
    stamp = time.strftime("%Y%m%d-%H%M%S")
    safe_name = "".join(c if c.isalnum() or c in "._-" else "_" for c in name)
    (LOG_DIR / f"{stamp}_{safe_name}.log").write_text(message, encoding="utf-8")


def process_video(source: Path, sessions) -> None:
    job_path = PROCESSING_DIR / source.name
    # Atomic move prevents a second watcher pass from claiming the same upload.
    source.replace(job_path)
    output = OUTPUT_DIR / f"{OUTPUT_PREFIX}{source.name}"
    temp_dir = TEMP_ROOT / f"{job_path.stem}_{int(time.time() * 1000)}"
    temp_dir.mkdir(parents=True, exist_ok=True)
    silent_path = temp_dir / "enhanced_silent.mp4"
    temporary_output = temp_dir / output.name

    try:
        import cv2

        metadata = probe_video(job_path)
        fps = int(round(OUTPUT_FPS_OVERRIDE or metadata["fps"]))
        if fps < 1:
            fps = 30
        if fps > round(metadata["fps"]) + 1:
            raise ValueError(
                f"FPS sumber {metadata['fps']:.3f}; output {fps} FPS ditolak."
            )
        limit_seconds = metadata["duration"]
        frame_limit = max(1, int(round(limit_seconds * fps))) if limit_seconds > 0 else None

        update_worker_status(
            mode="PROCESSING", current_file=job_path.name,
            processed_frames=0, total_frames=frame_limit or 0,
            message="AI sedang memproses video"
        )
        print(
            f"Memproses {job_path.name}: {metadata['width']}x{metadata['height']} "
            f"@ {metadata['fps']:.3f} fps, {metadata['duration']:.2f}s"
        )
        enhancer = FrameEnhancer(
            sessions, metadata["width"], metadata["height"], fps
        )
        capture = cv2.VideoCapture(str(job_path))
        if not capture.isOpened():
            raise RuntimeError("OpenCV tidak bisa membuka video sumber.")
        writer = cv2.VideoWriter(
            str(silent_path),
            cv2.VideoWriter_fourcc(*"mp4v"),
            fps,
            (enhancer.out_w, enhancer.out_h),
        )
        if not writer.isOpened():
            capture.release()
            raise RuntimeError("Gagal membuat video sementara.")

        processed = 0
        started = time.time()
        last_report = started
        try:
            while frame_limit is None or processed < frame_limit:
                ok, frame = capture.read()
                if not ok:
                    break
                writer.write(enhancer.process(frame, processed))
                processed += 1
                if processed % 10 == 0:
                    update_worker_status(
                        processed_frames=processed, total_frames=frame_limit or 0,
                        message="AI sedang memproses frame"
                    )
                now = time.time()
                if processed == 1 or processed % 10 == 0 or now - last_report >= 5:
                    elapsed = max(now - started, 1e-6)
                    speed = processed / elapsed
                    eta = (
                        (frame_limit - processed) / max(speed, 1e-6)
                        if frame_limit is not None else 0
                    )
                    print(
                        f"Frame {processed}/{frame_limit or '?'} | "
                        f"{speed:.2f} fps proses | ETA {eta / 60:.1f} menit"
                    )
                    last_report = now
        finally:
            capture.release()
            writer.release()

        if processed == 0:
            raise RuntimeError("Tidak ada frame berhasil diproses.")
        elapsed = max(time.time() - started, 1e-6)
        print(
            f"Inferensi selesai: {processed} frame dalam {elapsed:.1f}s "
            f"({processed / elapsed:.2f} frame/detik)."
        )

        # Same audio mux and encoding settings as the validated benchmark.
        run([
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-i", str(silent_path), "-i", str(job_path),
            "-map", "0:v:0", "-map", "1:a:0?",
            "-c:v", "libx264", "-preset", "veryfast", "-crf", "18",
            "-c:a", "copy", "-shortest", "-movflags", "+faststart",
            str(temporary_output),
        ])
        verify_output(job_path, temporary_output, metadata["duration"])

        # Publish only after output has passed validation; Android expects this prefix.
        shutil.move(str(temporary_output), str(output))
        job_path.unlink()
        write_job_log(
            source.name,
            f"SUCCESS\nframes={processed}\noutput={output.name}\n"
            f"duration={metadata['duration']}\nsize={output.stat().st_size}\n",
        )
        print(f"SELESAI: {output.name} ({output.stat().st_size / 1024 / 1024:.2f} MB)")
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
        shutil.rmtree(temp_dir, ignore_errors=True)
        try:
            import onnxruntime as ort
            # Release cached CUDA allocator blocks between videos when supported.
            for session in getattr(process_video, "_sessions", []):
                del session
        except Exception:
            pass


def main() -> None:
    mount_drive()
    prepare_folders()
    install_dependencies()
    sessions = create_sessions()

    gpu_name = "NVIDIA GPU"
    try:
        gpu_name = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=name", "--format=csv,noheader"],
            text=True
        ).strip().splitlines()[0]
    except Exception:
        pass
    update_worker_status(
        status="ACTIVE", mode="IDLE", gpu=gpu_name, current_file="",
        processed_frames=0, total_frames=0, message="Worker siap menerima video"
    )
    threading.Thread(target=heartbeat_loop, name="drive-heartbeat", daemon=True).start()
    print("\nVideo Enhancer ONNX Worker aktif.")
    print(f"Model: {MODEL_DIR}")
    print(f"Pantau: {INPUT_DIR}")
    print(f"Output: {OUTPUT_DIR}")
    print("Profil produksi: ONNX INPUT540_C55 | FP32 | CUDA | no tiling.")
    print("Biarkan cell Colab tetap berjalan. Tekan Stop untuk menghentikan watcher.\n")

    while True:
        candidates = sorted(
            path for path in INPUT_DIR.iterdir()
            if path.is_file()
            and path.suffix.lower() in VIDEO_EXTENSIONS
            and not path.name.startswith(".")
        )
        for source in candidates:
            try:
                initial_size = source.stat().st_size
                time.sleep(2)
                if not source.exists() or source.stat().st_size != initial_size:
                    continue
                print(f"Video baru terdeteksi: {source.name}")
                update_worker_status(
                    mode="PROCESSING", current_file=source.name,
                    processed_frames=0, total_frames=0, message="Menyiapkan video"
                )
                process_video(source, sessions)
                update_worker_status(
                    mode="IDLE", current_file="", processed_frames=0,
                    total_frames=0, message="Menunggu video baru"
                )
            except FileNotFoundError:
                # Another worker may have atomically claimed the file.
                continue
            except Exception:
                print(f"Kesalahan watcher untuk {source.name}:")
                traceback.print_exc()
        time.sleep(POLL_SECONDS)


if __name__ == "__main__":
    main()
