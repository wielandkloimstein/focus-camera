# Focus

A simple camera app for Android that gives you the full view of your frame and a calm, thumb-friendly interface. Inspired by the first Canon EOS 5D: a clean viewfinder on top, controls below, honest feedback, nothing in the way.

Built for one device only: **Google Pixel 10 Pro XL** (Android 17). It is a portfolio project, not a store app.

## What it does

- **Full frame, uncropped.** The viewfinder shows exactly what the photo will contain.
- **RAW + JPEG** for every shot (DNG with the full sensor of the lens used, JPEG with minimal processing: low noise reduction and sharpening, no scene modes, no beauty filters).
- **Zoom scale 12–730 mm** (full-frame equivalent) with the real lenses at 12, 24 and 110 mm. The photo size in megapixels is always shown, so you see at a glance whether you shoot with a real lens or a crop.
- **2× sensor crops** at 49–109 mm and from 220 mm: when the zoom rests for 0.5 s, the app switches to the 2× crop of the main or tele sensor for more real pixels.
- **Shake warning** before you shoot: a warning triangle and red marks on the zoom scale where the shutter speed is too long for the focal length.
- **Sharpness feedback:** after tap-to-focus, violet sparkles appear on the edges that are actually in focus (the app measures sharpness itself instead of trusting the AF state).
- **AF-Lock**, exposure compensation (±4 EV in thirds), live RGB histogram with clipping sparkle, optional shutter sound that makes the exposure time audible.
- **TalkBack** support for the camera screen.

## Known limits

These come from the hardware and from what Android's Camera2 API allows third-party apps to do on this phone:

- **No 50 MP.** Third-party apps get at most 12.5 MP (main) and 12.2 MP (ultra-wide, tele).
- **No Display P3.** The phone offers only sRGB to third-party apps.
- **No HDR+, Night Sight or Super Res Zoom.** That processing is reserved for the Google Camera app.
- **Close focus is worse than reported.** Main lens: reported 10.5 cm, real about 20 cm (about 9 cm in 2× mode). Tele: reported 30 cm, real about 60 cm. Below 60 cm at 110 mm and longer, Focus keeps the viewfinder on the main sensor's 2× crop so the view does not jump between lenses.
- **Black border when zooming out of 2× mode.** For 0.5–1.5 s the frozen image shrinks inside the viewfinder until the live view is back.
- **White balance is held in 2× mode.** When switching into the 2× crop, Focus keeps the colours of the previous view; if the light changes while you rest there, colours adapt after the next zoom.
- **Short half-life.** The app depends on how this phone's camera behaves today. A system update can change that.

## Install

Download the APK from [Releases](../../releases/latest) on the phone and open it. Android (Play Protect) will warn that the app comes from an unknown source; that is expected for apps outside the Play Store.

## Build

Android Gradle project, Kotlin, Camera2 only, no third-party libraries except for tests. GitHub Actions runs unit tests and Android Lint and builds the APK on every push; tags `v*` publish a release.

Release signing uses repository secrets (`FOCUS_KEYSTORE_BASE64`, `FOCUS_KEYSTORE_PASSWORD`, `FOCUS_KEY_ALIAS`, `FOCUS_KEY_PASSWORD`). Without them the release build is unsigned.

Code comments are mostly in German.

## Author

Wieland Kloimstein, product builder with a strong UX focus. [wieland-kloimstein.com](https://wieland-kloimstein.com)

## License

[Apache License 2.0](LICENSE)
