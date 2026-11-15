# 3GS

A minimal film-look camera for the Xiaomi 17T Pro. Pick a look, see it live in the viewfinder, and every photo comes out graded. Photo, video and a Pro mode with manual controls.

## Install

Download the APK from the [latest release](https://github.com/9emilg/3gs/releases/latest) and open it on the phone. Android 11 or newer.

Built for and used daily on the Xiaomi 17T Pro. On other phones it has only been run on the Android emulator so far:

- Lenses: every rear lens the phone exposes to third-party apps shows up in the lens row. Some phones keep the tele or ultrawide to their own camera app.
- RAW: where a lens gives no sensor frames, or the frame cannot be developed, the camera's own JPEG gets the look instead and the format label says JPEG.
- The lock-screen shortcut helper in `tools/` is for HyperOS only.

## How it works

- Camera2, no CameraX. Xiaomi only lists the logical back camera (0) and the front camera (1), but the physical rear lenses behind camera 0 (2 = main, 3 = ultrawide, 4 = tele) can be opened directly by id. 3GS opens them directly, so 0.6, 1 and 5 are real sensors. If a direct open is ever refused, the lens falls back to camera 0 at the matching zoom ratio.
- Still requests use minimal noise reduction and no edge sharpening.
- `LookProgram` is one GLSL shader used twice: on the live camera texture (`ViewfinderView`) and on the full-resolution picture in an offscreen EGL context (`PhotoProcessor`). It applies a grade, halation, vignette and luminance-dependent grain.
- The format button picks what one press saves, always exactly one file in `DCIM/3GS`:
  - RAW (default): `RawDeveloper` demosaics the sensor frame on the GPU, then the look is applied and a JPEG (quality 95) is saved. The camera's own JPEG of the same exposure is taken alongside and used only to set the brightness, so the result is as bright as the viewfinder showed.
  - DNG: the untouched sensor frame, no look.
  - JPEG: the camera's JPEG with the look.

## Controls

- Looks: Clean, Noir, Ember, Tide, Flash, Film, Polaroid, Keva. Hold the look name for the list, slide onto a look and let go. Tapping the name goes back to Clean. Swiping left/right on the viewfinder steps through the looks.
- Photo / Video / Pro under the viewfinder.
- Tap: focus and meter. Double tap: back to auto.
- Drag up/down: exposure compensation.
- Pinch: zoom within the current lens.
- Volume keys: shutter.
- Top bar: flash (off/auto/on), frame (3:2 or 4:3), look, format (RAW / DNG / JPEG).

## Build

```
JAVA_HOME="C:\Program Files\Microsoft\jdk-21.0.12.101-hotspot" ./gradlew.bat assembleDebug
adb install -r app/build/outputs/apk/debug/3GS-0.6.1-debug.apk
```

`assembleRelease` signs with the key named in `keystore.properties` (not in the repository: `storeFile`, `storePassword`, `keyAlias`, `keyPassword`). Without that file the release build is unsigned.

Looks are defined in `Looks.kt`.
