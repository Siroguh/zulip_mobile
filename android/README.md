# Rill for Android

A native Android client for Zulip. Kotlin, Jetpack Compose and Material 3, following the [OpenCode Android](https://github.com/anomalyco/opencode-mobile/tree/dev/android) design system.

## Build

Use JDK 17 and Android SDK Platform 37.1 with Build Tools 36.0.0. Set `ANDROID_HOME` to your SDK directory or set `sdk.dir` in `local.properties`.

```sh
scripts/check.sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Requires Android 13 (API 33) or newer.
