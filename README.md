<div align="center">
  <img src="docs/icon.svg" width="84" height="84" alt="tiny-cam icon" />
  <h1>tiny-cam</h1>
  <p><b>A tiny, fast Android camera app (photo + video) with a real-time 33³ natural-look 3D LUT built on Camera2 + OpenGL ES 3.0.</b></p>
  <blockquote><b>1.11 MB.</b> Smaller than one JPEG it takes. #1 smallest FOSS camera (~4x smaller than Open Camera).</blockquote>
</div>

## Screenshot

<p align="center">
  <img src="docs/screenshot.jpg" width="240" alt="tiny-cam app screenshot" />
</p>

## Why tiny-cam?

- **Real-time 3D LUT pipeline:** tetrahedral `33³` `.cube` LUT on live preview, photos, and video with gentle Camera2 defaults (`-0.3 EV` highlight protection, reduced sharpening/NR where supported). Built on the natural-color research and LUT generator in [**tiny-color**](https://github.com/cutbypham/tiny-color).
  *(Why did the photographer break up with the shutter? They just couldn't focus.)*
- **RAW GPU developer:** custom OpenGL ES 3.0 RAW pipeline with lens shading correction (LSC) and native 1:1 zoomed RAW crop after denoise (no blocky upscaling).
- **Manual focus & peaking:** `AF`/`MF` toggle with a diopter slider, fast PDAF tap-to-focus, and live neon-green GPU focus peaking on the preview only (never baked into your photos).
- **Everyday tools:** ultrawide auto-detect, 3x3 framing grid, built-in QR scanner, and feather-light haptic feedback on the zoom slider.
- **Clean video:** HEVC recording with `UNPROCESSED` audio and locked A/V sync, saving JPEGs and MP4s directly to `DCIM/TinyCam`.
  *(Zero beauty filters. We believe in natural color and questionable decisions.)*
- **Tiny footprint:** pure Kotlin + Android Views, zero Compose, zero bloat.

## Build

Requires JDK 17, Gradle 8.10+, and Android SDK 35.

```bash
gradle assembleDebug
```

## License

MIT
