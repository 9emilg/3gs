# 3GS

A minimal film-look camera for the Xiaomi 17T Pro. Pick a look, see it live in the viewfinder, and every photo comes out graded with grain. Photos only.

## How it works

- Camera2, no CameraX. Xiaomi only lists the logical back camera (0) and the front camera (1), but the physical rear lenses behind camera 0 (2 = main, 3 = ultrawide, 4 = tele) can be opened directly by id. 3GS opens them directly, so 0.6, 1 and 5 are real sensors. If a direct open is ever refused, the lens falls back to camera 0 at the matching zoom ratio.
- Still requests use minimal noise reduction and no edge sharpening.
- `LookProgram` is one GLSL shader used twice: on the live camera texture (`ViewfinderView`) and on the full-resolution JPEG in an offscreen EGL context (`PhotoProcessor`). It applies a grade, halation, vignette and luminance-dependent grain.
- Output goes to `DCIM/3GS` as a JPEG (quality 95), with the camera's EXIF copied over. With RAW on, an untouched DNG is saved next to it.

## Controls

- Swipe left/right on the viewfinder: change look (Noir, Ember, Tide, Flash, Clean). Tapping the look name does the same.
- Tap: focus and meter. Double tap: back to auto.
- Drag up/down: exposure compensation.
- Pinch: zoom within the current lens.
- Volume keys: shutter.
- Top bar: flash (off/auto/on), frame (3:2 or 4:3), look, RAW.

## Build

```
JAVA_HOME="C:\Program Files\Microsoft\jdk-21.0.12.101-hotspot" ./gradlew.bat assembleDebug
adb install -r app/build/outputs/apk/debug/3GS-0.1.0-debug.apk
```

Looks are defined in `Looks.kt`.
