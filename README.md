# Video Enhancer

Android client for a lightweight, cloud-assisted video enhancement workflow.

The target architecture uses **Google Drive as the bridge** between the Android app and a Google Colab GPU worker. The Android device is responsible for selecting, uploading, monitoring, and downloading videos; heavy AI processing is intended to run in Colab.

## Project architecture

```text
Android app (Kotlin)
  | upload / status polling / download
  v
Google Drive /MyDrive/VideoEnhancer/
  ├── input/
  ├── processing/
  ├── output/
  ├── failed/
  └── logs/
  ^
  | mount and process
Google Colab worker (Python + GPU + FFmpeg)
```

No tunneling service or publicly exposed Colab web server is part of this design. Google Drive is the only bridge.

## Development stages

1. Repository and build foundation.
2. Google Cloud project, Drive API, and Android OAuth configuration.
3. Android video selection and resilient background upload.
4. Colab Drive watcher and job-state handling.
5. AI model evaluation and integration on a Colab GPU.
6. FFmpeg output assembly with source timing and audio preservation.
7. Android output monitoring, download, and Gallery save.
8. End-to-end performance, quality, and recovery testing.

Each stage is validated before the next one is started.

## Current stage

**Stage 1 — repository foundation.**

- Existing Android Kotlin project and GitHub Actions build are retained.
- `colab/worker.py` is an environment bootstrap: it mounts Drive, creates the workspace folders, and reports GPU/FFmpeg availability.
- The bootstrap does not process or delete videos. The actual watcher and AI pipeline are added in later stages.

## Android build

The existing GitHub Actions workflow builds the debug APK with JDK 17:

`.github/workflows/android.yml`

Open the repository's Actions tab to inspect build status and download the APK artifact after a successful run.

## Google Cloud configuration (later stage)

The Drive API and OAuth setup will be documented in Stage 2. Never commit OAuth client secrets, refresh tokens, access tokens, or private keys. The Android OAuth client must be configured with the final application package and signing-certificate SHA-1.

## Colab constraints

Colab GPU type and availability are not guaranteed. NVIDIA T4 is a target runtime when assigned, not a fixed entitlement. Processing time depends on GPU availability, video resolution, frame rate, model, and session limits.
