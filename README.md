# Rill · Zulip Mobile

Rill is a native Android client for Zulip, inspired by [OpenCode Mobile](https://github.com/anomalyco/opencode-mobile). Browse recent conversations, start topics, and reply in channels or direct messages.

**[Implementation status and screenshots](IMPLEMENTATION.md)** · What works, what’s partial, what’s left, and how to verify it.

![Sign-in, the demo inbox, and a topic in dark mode on Android 15](android/docs/demo.png)

## Try it

Open `android/` in Android Studio or follow the [build instructions](android/README.md). Select **Try Demo Workspace** to explore the app offline. Demo messages stay in memory and reset when you leave. To use your organization, enter its HTTPS URL and choose an available sign-in method: password, browser sign-in, or a [personal Zulip API key](https://zulip.com/api/api-keys).

## Repository map

| Directory | Responsibility |
| --- | --- |
| [android/app](android/app/) | Compose screens, design tokens, lifecycle, and device-bound account storage |
| [android/core](android/core/) | Kotlin conversation model, navigation, drafts, pagination, and refresh |
| [android/server](android/server/) | Zulip REST transport, wire types, and the in-memory demo |
| [shared](shared/) | Synthetic API responses, behavior contract, and acceptance paths for native clients |

Android is the only implemented platform. A future SwiftUI client can use the fixtures and behavior contract independently of Gradle and Compose.

Run `android/scripts/check.sh` for the debug build, tests, and Android lint. For a JDK-only checkout, the [Tangled workflow](.tangled/workflows/android.yml) runs the core and server suites without an Android SDK.
