# Listen to YouTube

Android app that plays only the sound of a YouTube link, also with the screen off. Share a video, playlist or
livestream from YouTube to the app, or copy the link and press **Paste link**. No account, no server, no API key.

Kotlin, Jetpack Compose, Media3 and [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor).
Requires Android 13 or newer. The full specification (in Danish) is in [docs/SPEC.md](docs/SPEC.md).

## Build and install

`local.properties` must point at the Android SDK (`sdk.dir=C\:/Android/Sdk`). With the phone connected and USB debugging on:

```
gradlew installRelease
```

or install a built APK with `adb install -r app/build/outputs/apk/release/app-release.apk`. Both update the app and keep
the recent links.

**Back up `keystore/release.jks` and `keystore.properties` somewhere outside this folder.** They are kept out of git.
Without them no new version can be installed over the old one, and the recent links are lost with the reinstall.

## When YouTube changes something

The app then says "YouTube changed something – the app needs an update", and **Copy details** gives the technical error.

1. Set `newpipeExtractor` in `gradle/libs.versions.toml` to the
   [newest release](https://github.com/TeamNewPipe/NewPipeExtractor/releases).
2. Check it against the real YouTube: `gradlew testDebugUnitTest -Plive --tests "*LiveExtractionTest"`
3. Raise `versionCode` and `versionName` in `app/build.gradle.kts`, then `gradlew installRelease`.

`NewPipeResolver` is the only class that knows the library, so another engine only has to implement `AudioResolver`.

## Tests

| Command | What it covers |
| --- | --- |
| `gradlew testDebugUnitTest` | Link types and the rules for the recent links. Works offline. |
| `gradlew testDebugUnitTest -Plive` | The same, plus the engine against the real YouTube. |
| `gradlew connectedDebugAndroidTest` | The error table in the spec, played by the real service from a fake YouTube. Uninstalls the debug app afterwards, but not the release app. |

## Good to know

- YouTube sends a file slower than it plays (8 kB/s) unless each request asks for a limited range. `ChunkedDataSource` therefore
  fetches 1 MB at a time. If playback keeps stopping to load, look there first.
- YouTube's terms do not allow playback outside its own players. The app is meant for private use.
- NewPipeExtractor is GPL-3.0. If the APK is given to others, the source must follow under the same licence.
