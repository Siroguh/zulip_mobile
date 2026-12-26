# Zurill

Zurill is a native mobile client for [Zulip](https://zulip.com/) that aims to support every feature of the Zulip server and web app. On Android 13 and later, you can switch between organizations, follow topics, and read saved conversations offline.

**Write with [OpenCode](https://opencode.ai/).** Pair your OpenCode server by QR code and describe the message you want to write. Zurill leaves your chat history and existing draft out of the request. You review, edit, and send the message yourself.

**Android stack:** Kotlin, Jetpack Compose, Material 3, coroutines, OkHttp, and kotlinx.serialization. Zurill stores encrypted account data in DataStore using keys from Android Keystore. The interface draws on [OpenCode Mobile](https://github.com/anomalyco/opencode-mobile) for typography, colors, and controls.

Zurill is an independent client, unaffiliated with Zulip or Anomaly. Its original software is [proprietary](LICENSE). Third-party components retain their own licenses. Open **Terms & privacy** in the app to read the notices and save the covered source files offline.
