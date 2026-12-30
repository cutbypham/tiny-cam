# tiny-cam

Tiny, fast Android camera app (photo + video) with a real-time `33³` natural look 3D LUT built on Camera2 + OpenGL ES 3.0.

> **1.11 MB.** Smaller than one JPEG it takes. #1 smallest FOSS camera (~4x smaller than Open Camera).

## Goals
- Minimal dependencies and small APK (pure Views, no Compose, no heavy SDKs)
- Real-time tetrahedral `33³` `.cube` LUT on preview, photos, and video
- Gentle Camera2 defaults (`-0.3 EV` highlight protection, reduced sharpening/NR where supported)
- Saves JPEGs and MP4s directly to `DCIM/TinyCam`

## Build
Requires JDK 17, Gradle 8.10+, and Android SDK 35.

```bash
gradle assembleDebug
```

## License
MIT
