# TinyCam

TinyCam is a small Android camera app built with Camera2, Kotlin, and OpenGL ES. It captures photos and records SDR video to `DCIM/TinyCam`.

## Photos

- Captures JPEG directly from the Camera2 HAL at the largest available 4:3 stream and requests `JPEG_QUALITY=100`.
- Saves the JPEG bytes from the camera unchanged. There is no RAW capture or app-side RAW-to-JPEG conversion.
- Requests Camera2 edge enhancement and noise reduction **OFF** for the preview, photos, and video feed when the camera advertises those modes. A device vendor can still apply processing in its HAL.
- Supports rear hardware flash and a front-camera screen flash that fills the display with white at maximum window brightness for the capture.

## Video

- Records MP4 with the device's HEVC encoder and AAC audio. The bitrate is set from the encoder's advertised maximum.
- Records at 30 fps when the camera advertises it, otherwise uses the camera's highest fixed rate. The in-video FPS control was removed.
- Tries same-ratio encoder output sizes from largest to smallest and falls back when the encoder rejects a size. The Camera2 input size and encoded file size can differ.
- Requests SDR BT.709 primaries, transfer, and limited range.
- The live camera feed passes through an OpenGL surface. TinyCam applies no creative 3D LUT. The video transfer conversion assumes sRGB input; some phones report the input dataspace as unknown, so exact still/video color matching is not guaranteed.

## Camera controls

- Tap-to-focus and manual focus when supported by the lens
- Zoom, framing grid, and front/rear camera switching
- Auto or daylight white balance
- QR scanning in photo mode
- Volume buttons can trigger the shutter

## Color and processing limits

Camera2 still images and video use the phone's ISP for white balance, tone mapping, and sensor processing. TinyCam requests Camera2 edge enhancement and noise reduction OFF for preview, photo, and video when the camera advertises those modes. That can remove some phone sharpening and denoising, but the vendor HAL can still apply processing. With noise reduction off, sensor grain is more visible and takes more video bitrate to encode.

TinyCam has not been calibrated to a ColorChecker or a known neutral target. On the tested vivo V2116, the HAL JPEG's EXIF color-space tag says sRGB while its embedded ICC profile describes Display P3. The camera preview's `SurfaceTexture` dataspace reports unknown. Those facts prevent a claim that output colors match human vision or that stills and video are colorimetrically identical.

On the vivo V2116, Camera2 advertises fixed video rates of 10, 15, 20, and 30 fps. It can supply a 3264×2448 4:3 camera input at 30 fps, or 4608×3456 at 20 fps. The HEVC encoder reports a 50 Mb/s ceiling, but the tested clips encoded at 1440×1920 before orientation metadata, about 2.76 MP per frame. A 4608×3456 HAL still is about 15.93 MP. The larger camera input does not guarantee a larger encoded frame.

The V2116 H.264 encoder reports a 168.75 Mb/s ceiling, but its advertised supported-size checks did not show a larger 4:3 output than 1440×1920. A short H.264 test at 20 fps also produced 1440×1920, about 61.7 Mb/s. That clip was not a matched visual quality test against HEVC, so the higher average bitrate alone does not establish better image quality. A short recording also does not establish long-recording thermal stability.

In two repeated indoor still/video pairs on v0.9.25, transfer-decoded midtone Y50 was 0.138–0.139 for both outputs. Linear midtone R/G and B/G were about 0.04 EV lower in video. This is a cross-pipeline consistency check, not an accuracy result: the scene had no color target, and the HAL JPEG reports sRGB in EXIF but embeds a Display P3 ICC profile.

## Build

Requires JDK 17, Gradle 8.10+, and Android SDK 35.

```bash
gradle assembleDebug
```

## License

MIT
