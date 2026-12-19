# AllLensCam

A Camera2 app for the CMF Phone 2 Pro (and other multi-camera Android phones) that lets you pick
**every** camera: 0.6x ultra-wide (8 MP), 1x main (50 MP), 2x telephoto (50 MP) and the front camera.

## Build (no Android Studio needed)
1. Create a GitHub repo and push this folder.
2. Open the **Actions** tab -> "Build APK" -> download the `AllLensCam-debug-apk` artifact.
3. Unzip, copy `app-debug.apk` to the phone, install (allow "unknown sources").

Or open the folder in Android Studio and press Run (JDK 17, Android SDK 35).

## How it works
- `Lens.kt` lists every camera, including the physical sensors hidden behind the logical rear camera.
- `CameraController.kt` opens a lens in three fallback steps: (1) logical camera + physical-stream
  routing, (2) direct physical id, (3) logical camera + zoom ratio.
  The status line under the preview shows which path worked.
- `BurstMerger.kt` captures a burst (1/4/6/8 frames), aligns it, merges with ghost rejection,
  then applies shadow lift, saturation and sharpening. Photos go to `DCIM/AllLensCam`.

## Honest limits
- This is **not** Google's HDR+ / Night Sight. Those are proprietary and tuned to Pixel sensors.
  This is an open, HDR+-style multi-frame merge: good noise reduction, no ghosting, but no
  learned tone mapping, no raw-domain merge, no Night Sight.
- If Nothing OS does not expose the physical ids to third-party apps, the telephoto/ultra-wide
  buttons fall back to step 3 (the phone's own camera software picks the lens for that zoom).
  Check with: `adb shell dumpsys media.camera | grep -i physical`
- Capture is capped at about 12 MP (the binned size); the 50 MP full-resolution mode is not used.
- Not tested on a real device (written and unit-tested for the merge maths only).
