# Rill for Android

A native Android client for Zulip. Kotlin, Jetpack Compose and Material 3 Expressive, following the [OpenCode Android](https://github.com/anomalyco/opencode-mobile/tree/dev/android) design system. The app follows the device's light or dark appearance.

## Build

Use JDK 17 and Android SDK Platform 37.1 with Build Tools 36.0.0. Set `ANDROID_HOME` to your SDK directory or set `sdk.dir` in `local.properties`.

```sh
scripts/check.sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Requires Android 13 (API 33) or newer.

## Delivery

POST bodies are single-use, including when a server asks for an immediate retry. If sending fails, check the thread with Refresh before resending. Drafts are held in memory per conversation until sent or signed out.

## Design sources

The palette, type ramp, controls, rounded Material Symbols and OpenMono follow
[OpenCode Mobile at 4336aa0](https://github.com/anomalyco/opencode-mobile/tree/4336aa02e4174c05d1c0fdbc519bc9d23b1c8f4e/android/core/src/main).
Inter comes from Google Fonts. License notices ship in `app/src/main/assets/licenses/`.
