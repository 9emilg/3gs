<p align="center"><img src="docs/banner.jpg" alt="3GS: the same frame in six looks" width="100%"></p>

<p align="center">
A camera for Android that picks a look before the shot, not after.<br>
You see it in the viewfinder, you press the button, that is the photo.
</p>

<p align="center"><b><a href="https://github.com/9emilg/3gs/releases/latest/download/3GS.apk">Download the latest APK</a></b> · Android 11+ · <a href="https://github.com/9emilg/3gs/releases">all releases</a></p>

<p align="center"><img src="docs/screens.png" alt="Viewfinder and the look list" width="560"></p>

## Looks

Hold the name of the look for the list. Tap it to go back to Clean.

<table>
<tr>
<td width="25%"><img src="docs/look-clean.jpg" alt="Clean"><br><b>Clean</b><br>Nothing added. What the sensor saw.</td>
<td width="25%"><img src="docs/look-noir.jpg" alt="Noir"><br><b>Noir</b><br>Black and white with weight. Dark corners, coarse grain.</td>
<td width="25%"><img src="docs/look-ember.jpg" alt="Ember"><br><b>Ember</b><br>Warm and a little faded. Lights glow. Evenings indoors.</td>
<td width="25%"><img src="docs/look-tide.jpg" alt="Tide"><br><b>Tide</b><br>Cool shadows, warm highlights, quiet colour. Grey days, the sea.</td>
</tr>
<tr>
<td><img src="docs/look-flash.jpg" alt="Flash"><br><b>Flash</b><br>The party compact. Lifted blacks, loud colour, bloom.</td>
<td><img src="docs/look-film.jpg" alt="Film"><br><b>Film</b><br>A drugstore 400 roll, golden and saturated. Saved as a strip with its frame number.</td>
<td><img src="docs/look-polaroid.jpg" alt="Polaroid"><br><b>Polaroid</b><br>Square and pale, green in the shadows, on an instant mount.</td>
<td><img src="docs/look-keva.jpg" alt="Keva"><br><b>Keva</b><br>A bar terrace under sodium lamps. Amber and red, and the dark goes to black.</td>
</tr>
</table>

## Using it

- **Photo, Video, Pro.** Pro gives you ISO, shutter, white balance, focus and exposure.
- **Tap** to focus, **double tap** to let go of it. **Hold and drag** on the picture for brightness.
- **Drag the lens bar** to zoom across lenses. Volume keys are the shutter.
- **RAW / DNG / JPEG** in the top bar. RAW is the default: the sensor frame is developed in the app, with none of the phone's sharpening or smoothing, and saved as one JPEG. DNG keeps the untouched frame. One press, one file, in `DCIM/3GS`.

## Phones

Made for the Xiaomi 17T Pro and used on it every day. On other phones it has only been run on the Android emulator so far.

- Every rear lens the phone lets other apps use shows up in the lens bar. Some phones keep the tele or ultrawide for their own camera.
- Where a lens gives no RAW, the phone's JPEG gets the look and the format label says JPEG.

## Build

```
./gradlew assembleDebug
```

Needs JDK 21. Looks live in [`Looks.kt`](app/src/main/java/com/emilgigov/threegs/Looks.kt), the shader in `LookProgram.kt`, RAW development in `RawDeveloper.kt`. `assembleRelease` signs with the key named in `keystore.properties`, which is not in the repository. `tools/` has a helper for the HyperOS lock-screen camera button.
