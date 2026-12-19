# AllLensCam v2

Camera2 app for the CMF Phone 2 Pro (and other multi-camera Android phones) with every lens:
0.6x ultra-wide, 1x main, 2x telephoto and the front camera.

## Modes
- **Photo**: HDR+-style burst (6 frames, or 9 with "HDR+ enhanced").
- **Portrait**: 4-frame HDR+ burst, then on-device person segmentation (ML Kit) and a
  depth-style background blur with bokeh highlights. Switches to the telephoto lens automatically.
- **Night Sight**: 10 longer, low-ISO frames stacked, strong shadow lift.

## Controls
Flash (off/auto/on), HDR+ (off/on/enhanced), timer (3 s/10 s), aspect (4:3, 16:9, 1:1),
grid, 8 MP / 12 MP capture, tap to focus + meter, exposure slider, pinch zoom,
front/rear flip, last-photo thumbnail, volume keys as shutter.

## How the HDR+-style pipeline works (BurstMerger.kt)
1. Burst frames are deliberately under-exposed (-0.5 to -1 EV) to protect highlights.
2. Frames are aligned globally, then per 32x32 tile (handles parallax and small rotation).
3. Robust per-pixel merge: the noise threshold is measured from the data, so moving subjects are
   rejected instead of ghosting.
4. Local tone mapping: a smooth base layer drives a per-pixel gain that lifts shadows while keeping
   local detail; the extra gain from under-exposure is rolled off in the highlights so nothing clips.
5. Saturation and sharpening.

## Build
Push this folder to GitHub; the "Build APK" workflow produces `app-debug.apk`
(Actions -> latest run -> Artifacts). Or open in Android Studio (JDK 17, SDK 35).

## Honest limits
- Not Google's HDR+ / Night Sight / Portrait (proprietary, tuned to Pixel hardware and
  dual-pixel depth). These are open approximations.
- Portrait works for people only (no depth sensor): pets and objects are not blurred around.
- Pinch zoom may be ignored on lenses opened through physical-camera routing.
- No video, panorama, Top Shot, RAW or Lens.
