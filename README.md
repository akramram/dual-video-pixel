# Dual Video Pixel

Record the **back and front cameras at the same time** on a Pixel phone, as one composited video or as two separate files. A from-scratch Android app (Kotlin, Camera2 + OpenGL ES, no third-party dependencies except the AI model for the floating-head cutout) that reproduces the *Dual Video* feature of the Xiaomi camera app.

- Package: `com.kurulabs.dualvideopixel`
- Min SDK 30, target/compile SDK 36
- Tested on a **Pixel 6 Pro (Android 17)**, a **Pixel 5 (Android 14)** and a **Pixel 8 (Android 17)**, see [Tested](#tested). Other devices must expose a concurrent back + front camera pair (`CameraManager.getConcurrentCameraIds`).

## Screenshots

| PiP with frame and shadow | Circle, ultra-wide (0.6x) | Square, back zoom 3x | Settings | PiP options |
|---|---|---|---|---|
| <img src="docs/screenshots/pip.jpg" width="160" alt="PiP with frame and shadow"> | <img src="docs/screenshots/pip-circle-ultrawide.jpg" width="160" alt="Circle PiP over the ultra-wide picture"> | <img src="docs/screenshots/pip-square-zoom.jpg" width="160" alt="Square PiP, back camera at 3x"> | <img src="docs/screenshots/settings-stabilization.jpg" width="160" alt="Settings dialog with stabilization"> | <img src="docs/screenshots/pip-options.jpg" width="160" alt="PiP options dialog"> |

Taken on a Pixel 8 with two still photos instead of the camera feed: [Bear Lake, August 2024](https://commons.wikimedia.org/wiki/File:Bear_Lake,_August_2024.jpg) and [A pure and female Boxer dog in Iran 11](https://commons.wikimedia.org/wiki/File:A_pure_and_female_Boxer_dog_in_Iran_11.jpg), both CC0, from Wikimedia Commons.

## Features

- Three layouts: **Split** (Bagi), **Stack** (Tumpuk), **PiP** (default; drag the small window, pinch it to resize, throw it to snap to a corner, tap it to swap, double tap to restore its size)
- Swap which camera is the main one
- PiP look, also in the recording: frame, shadow, rectangle / square / circle, background removal, snap to corners on or off, mirrored front camera. Tap the selected PiP chip to change it
- Cutout PiP (floating head), a switch in the PiP options that works with every shape: the background around the person is removed, live and in the recording. The frame becomes an outline around the person and the shadow a halo, kept inside the window. On screen only (never recorded), a dashed line shows where the person can be seen: the window, down to where the body fades out at the bottom. Segmentation runs on the phone with Google's [MediaPipe](https://ai.google.dev/edge/mediapipe/solutions/vision/image_segmenter) selfie segmenter (Apache 2.0, model in `app/src/main/assets`), the app's only third-party dependency. The cut-out picture keeps every frame and runs one frame behind the other camera, so its own mask is usually ready; a frame the segmenter skipped uses the latest mask before it
- **1 file**: one 9:16 MP4 with the composed layout. **2 files**: one MP4 per camera (`_back`, `_front`)
- Pause / resume without timestamp gaps
- Resolution **720p / 1080p**, frame rate **24 / 30 / 60** (settings chip, top right)
  - 60 fps = back camera at 60, front camera at 30 (its HAL maximum); the front picture is redrawn at 60
  - 24 fps = 30 fps stream with frames dropped on a fixed schedule (average exact, spacing uneven)
  - Only rates the device actually offers are shown
- Video stabilization on both cameras (on by default, in the settings dialog): preview stabilization where the camera offers it, else standard video stabilization, else the optical stabilizer. The settings chip shows `EIS`, or `EIS ✕` when the back camera reports it off
- One smooth zoom slider per camera. The back one runs from the ultra-wide to the top of the camera's zoom range and changes lens on the way; the front one uses the front camera's own range. The camera eases to each new value, so dragging or tapping the track zooms without jumps
  - Phones with a telephoto lens also get a separate **Tele** mode: it turns the front camera off and binds the stream to the telephoto lens so zooming out never falls back to the main lens (the HAL does not allow the tele lens while the front camera is open)
  - A crop mode of the main sensor (the Pixel 8 lists one as a third back camera) is not a telephoto lens and gets no Tele button
- Videos are saved to `Movies/DualVideo` through MediaStore; the last video appears as a thumbnail
- Follows the system language: English (default) and Indonesian (`values-in`). Strings live in `res/values*/strings.xml`

## Build

Requires JDK 17 and the Android SDK (platform 36).

```sh
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=$HOME/Library/Android/sdk
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Grant the camera and microphone permissions on first launch.

## How it works

Two independent Camera2 devices (back, front) stream into SurfaceTextures. One GL thread composes them and draws into the preview surface and into the recorder input surfaces (`MediaRecorder` with persistent input surfaces). Camera timestamps are rebased to the recorder clock so audio and video stay in sync, including across pause and the Tele switch.

Source files are in `app/src/main/java/com/kurulabs/dualvideopixel/`: `DualCamera` (devices and sessions), `GlCompositor` (EGL, composition, frame pacing), `Recorders` (MediaRecorder, MediaStore), `Scene` (layouts and settings), `Ui` and `MainActivity` (views and controls).

## Origin and scope

The feature set was derived by analysing the public Xiaomi camera APK (`com.android.camera` 4.5.002570.0) with [REA](https://github.com/morluto/rea). Findings, what was observed versus inferred, and what was **not** reproduced are in [`docs/REA-FINDINGS.md`](docs/REA-FINDINGS.md). No Xiaomi code or assets are included; this is an independent implementation.

Not reproduced: Xiaomi vendor session modes, snapshot while recording, grid, remote camera, H.265.

## Tested

| Device | Android | Checked |
|---|---|---|
| Pixel 6 Pro | 17 | Seen on screen in earlier builds: dual camera, Split / Stack / PiP preview, swap, pause/resume, 720p/1080p, 24/30/60 fps, zoom slider, Tele mode, English and Indonesian UI. Recorded output checked: 1 file in PiP (latest build, with audio), and 2 files in an earlier build. With the latest build only dual camera, Tele on/off and that 1-file PiP recording were repeated |
| Pixel 8 | 17 | Stabilization: dual camera with stabilization on (both cameras report preview stabilization), 1-file recording. PiP gestures and every PiP look option, on screen. In 1-file recordings at 30 and 60 fps: square shape with rounded corners, and the window moving in even steps while recording. Cutout PiP on the front camera, on screen, in step with the picture when the phone moves fast, and in a 1-file recording. At 30 fps every frame is shown and about 80% have their own mask (the model takes about 20 ms a frame on the CPU; the GPU was slower, so the CPU is used). Back zoom over the whole range (ultra-wide to 8x, lens change with the front camera open) and front zoom |
| Pixel 5 | 14 | Dual camera (PiP), 1-file recording at 1080p, ultra-wide below 1x (back stream bound to the physical lens), thermal warning |

Not tested on any other device. The recorded frames of Split and Stack in 1-file mode have not been checked. A Pixel 5 has no telephoto lens, so the Tele button does not appear there.

## Known limitations

- Portrait only
- Tele mode pauses the stream for about 0.5 to 1 s while the cameras are reopened, so a recording made across the switch has a short gap
- Tele mode at 24/60 fps, 2-file mode at 720p and at 24/60 fps, switching lens while recording, long recordings, landscape and TalkBack have not been tested
- Cutout PiP: segmentation takes about 20 ms a frame on a Pixel 8, so not every frame gets its own mask (about 80% at 30 fps, fewer at 60); the others reuse the latest one, which can trail fast movement a little. MediaPipe makes the APK much bigger: about 37 MB instead of 7 MB (debug build), even with its native libraries for 64-bit ARM only. Because of that, the app no longer installs on 32-bit ARM or x86 (emulators)
- At 1080p60 some frames are dropped (measured about 55 to 60 fps)
- On a hot phone (Pixel 5 at thermal status 2 or higher) the audio track can come out shorter than the video; the app shows a warning from status 2. Correlation measured, cause not proven

## License

MIT, see [`LICENSE`](LICENSE).
