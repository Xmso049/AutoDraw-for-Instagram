# AutoDraw

An Android app that draws an image for you on Instagram's draw screen. Pick a picture, place the draw box, tap **DRAW**, and the app traces it by sending touch gestures, as if you were drawing with your finger.

Modes: **Lines**, **Shading**, **Mixed** and **Color** (picks colors from Instagram's palette). Available in English, Türkçe and Français.

Just install the APK on your phone. No computer, cable or ADB needed.

> **Experimental.** The app reads Instagram's screen to find its palette and tools, so an Instagram update can break parts of it. If something stops working, please open an issue.

> Not affiliated with, endorsed by or sponsored by Instagram or Meta. Use at your own risk. Automating the app may go against Instagram's terms.

## Download

Get the latest APK from the [Releases](../../releases) page. Only download APKs from this repository's Releases page. Two versions are published:

- `AutoDraw-with-logs.apk`: writes a debug log file while drawing (see [Debug logs](#debug-logs)). Pick this one if you want to report drawing problems.
- `AutoDraw-no-logs.apk`: identical, but never writes any log file.

Both use the same app ID, so install only one of them at a time. When updating, install the new APK over the old one. Your settings are kept.

## Requirements

- Android 8.0 (API 26) or newer
- Android 11 or newer for brush measuring and automatic palette scanning (they use screenshots)

## Install and set up

1. Download the APK and open it. Android will ask you to allow installing from your browser or file manager. 
   Play Protect may show a warning because the APK is not from the Play Store and uses an accessibility service. Tap **More details › Install anyway**. If it blocks the install completely, open Play Store › profile icon › **Play Protect** › ⚙ and turn off **Scan apps with Play Protect** while installing, then turn it back on.
2. Open AutoDraw. In the **Setup** card:
   - On Android 13+, Android blocks accessibility for apps installed outside the Play Store. To allow it:
     1. First try to turn on **AutoDraw** in Accessibility settings. Android will show a "Restricted setting" message. Tap **OK**.
     2. Without closing Settings, go back and open **Apps** (or use the Settings search bar and look for **Apps**), find **AutoDraw**, tap **⋮** at the top right and choose **Allow restricted settings**.
     3. If the **⋮** menu or the option is missing, repeat step 1 first, then try again right away. The menu can differ by phone brand.
     4. Go back to Accessibility settings and turn on **AutoDraw**.
   - On Android 12 or older, just turn on **AutoDraw** in Accessibility settings.
3. Choose an image.
4. Tap the bottom button to show the draw area and open Instagram.
5. Open Instagram's draw screen, pick a pen, adjust the box and tap **DRAW**.

Press **volume down** at any time to stop, or use the on-screen **Pause** button to hold the drawing and resume it later. Drawing also pauses automatically when a call or alarm comes to the front.

For best results in color mode, pick the pen size in Instagram and tap **MEASURE** in the draw box once, so the app knows the real brush thickness.

## How it draws (color mode)

- **Hybrid labelling:** the image is reduced to a palette and every pixel is labelled with an edge-aware, spatially coherent solver. Flat gradients merge into clean areas while real edges and thin lines are kept, which means fewer strokes for the same look.
- **Face and detail passes:** an anime face is found on the device (no network, no ML download) and drawn a second time at screen resolution with its own palette. The areas where the first pass lost the most detail (fingers, cords, text) get the same treatment. The number of extra detail areas can be changed in **Advanced** (Off / 1 / 2 / 3).
- **Adaptive speed:** after every group of strokes the app checks the screen. If the phone cancelled strokes it slows down by itself, and it speeds up again after clean groups. Turbo only applies where it is safe.
- **Retry:** strokes that did not register are retried with slightly shifted geometry.

## Privacy

- The app has no internet permission. Your images never leave your phone.
- The accessibility service only sends touches when you tap **DRAW**. It takes screenshots only to find Instagram's palette, measure the brush and check what was drawn.

## Debug logs

While drawing, AutoDraw writes a text log to your **Downloads** folder (`AutoDraw-log-<date>.txt`) and shows a short notice with its path. It helps find crashes and drawing problems. It contains your phone's model and Android version, battery / heat / memory values, the app settings and stroke timings. It does not contain your images. Nothing is uploaded, you can delete the files whenever you like.

If you don't want logs, install the `AutoDraw-no-logs.apk` version. It is the same app with logging switched off at build time.

## Build from source

Requirements: JDK 17 and Gradle 8.7 (the Gradle wrapper is not included).

```bash
gradle assembleLogsRelease     # with debug logs
gradle assembleNologsRelease   # without debug logs
```

The APKs are created under `app/build/outputs/apk/`.

You can also fork the repository and run the **Build APK** workflow in the **Actions** tab. Both APKs appear under **Artifacts**.

Release APKs are signed with the maintainer's key through GitHub secrets. Your own builds use the default debug key, so they cannot be installed over the official APK: uninstall one before installing the other.

## Credits

- Anime face detection uses the `lbpcascade_animeface` cascade by nagadomi (the repository states no licence), converted to a plain text format and evaluated in Kotlin.
- The labelling solver is inspired by Potts-model / semi-global matching ideas.

## Bugs and feedback

Open an issue on the **Issues** tab. If it is a drawing problem, attaching the log file from your Downloads folder helps a lot.

## License

[Apache License 2.0](LICENSE)
