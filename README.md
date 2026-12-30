# Stereo Viewer

Stereo photograph viewer for the Samsung Gear VR, made for phones where
[Hellmet](https://github.com/Steklorez/Hellmet) takes the place of the Samsung / Oculus software.

It has two faces that share folder, corrections and position:

- **Phone icon** (`MainActivity`): choose the photo folder and look through it on the phone.
- **In the headset** (`VrActivity`): a native Gear VR app using Oculus' VrApi 1.9. Photos hang in space,
  VR180 pictures surround you, head tracking and lens correction come from the driver.

## Use
1. Open Stereo Viewer on the phone once and allow access to photos and files.
2. Put the phone in the headset and start Stereo Viewer from Hellmet.
3. Hold the touchpad or press Back for the menu, and choose "Browse folders".

| Touchpad | Photo | Menu | Folder browser |
|---|---|---|---|
| Look and tap | next photo (wherever you look) | select; `<` and `>` lower and raise a value | open folder or photo |
| Swipe left / right | next / previous | change value | next / previous page |
| Swipe up / down | zoom in / out | move the highlight | next / previous page |
| Hold | open menu | same as tap | same as tap |
| Back | open menu | close menu | one folder up |

With the Gear VR Controller, a beam does the pointing; trigger or touchpad click selects.
While viewing photos, that click shows the next one, and holding it opens the menu. Swipes and Back work as on the headset.
Beam or line of sight: whichever was used last does the pointing.

A filmstrip below the photo shows two neighbours on either side; the menu turns it off.
On the phone's own screen, tap a frame to go there.

Showing a folder includes its subfolders. The menu's bottom line names the last input received.

## Formats
MPO, JPS, PNS, side by side and over/under (full or squeezed), L/R file pairs (`name_L.jpg`, `name_R.jpg`),
VR180 / Cardboard Camera, red/cyan (shown in grey), and ordinary 2D photos.
Unlabelled files are recognised by content; words such as `sbs`, `hsbs`, `ou`, `cross`, `anaglyph` in the name win.
Not supported: iPhone spatial HEIC (opens as 2D).

## Build
Needs JDK 17, Android SDK 34 and NDK 26.3.11579264.

```
./fetch-vrapi.sh            # once: downloads the Oculus SDK files, see below
./gradlew assembleDebug
```

The app is then in `app/build/outputs/apk/debug`. To install it over a copy that was built elsewhere, put that
copy's signing key at `app/debug.keystore`; with another key, uninstall the old copy first.
Tests need sample photos: `STEREO_SAMPLES=<folder> ./gradlew testDebugUnitTest`; without them some are skipped.

## Oculus files
The app links against headers and loader libraries of the Oculus Mobile SDK 1.9, copyright Oculus VR, LLC, under
Oculus' SDK licence. They are not part of this repository: `fetch-vrapi.sh` gets them from
[ovr-mobile-sys](https://github.com/MortimerGoro/ovr-mobile-sys). A built app contains the loader library, so read
that licence before passing the app on to others.
