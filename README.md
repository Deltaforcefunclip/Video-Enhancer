# Video Enhancer for Android

A lightweight, offline-first Android video enhancement app built with Kotlin, AndroidX Media3, and an OpenGL ES GPU pipeline.

## Goals
- Fast GPU-based enhancement without per-frame CPU bitmap processing.
- Preserve source timestamps, audio, and duration during export.
- Support original resolution first, with optional upscaling as a later module.
- Keep memory use and thermal load low on mid-range Android devices.

## Initial development plan
1. Establish a buildable Android application and GitHub Actions APK build.
2. Implement video import and preview.
3. Add GPU effects (exposure, contrast, saturation, sharpening) through Media3 `GlEffect` / GLES.
4. Export MP4 while preserving source timing and audio.
5. Add optional lightweight on-device AI upscaling only after the GPU baseline is stable.

## Build
Use JDK 17 and Android SDK. Open the project in Android Studio or a compatible Android Gradle editor, then run:

```bash
./gradlew assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

## Engineering constraints
- No `glReadPixels` or per-frame CPU pixel loops.
- No per-frame `Bitmap` conversion.
- Keep frame timestamps and source frame cadence accurate.
- AI models must be mobile-sized and optional.
