# Zurill

Zurill is an independent native Android client for [Zulip](https://zulip.com/). It aims to support every feature of the Zulip server API and web app, plus extras like inline Mermaid diagrams and [OpenCode](https://opencode.ai/) drafts.

It's feature complete as far as i know.

## Screenshots

| Server setup | Topics and media | Code and tables |
| :---: | :---: | :---: |
| [![Zulip organization URL on the welcome screen](android/docs/chat-setup.png)](android/docs/chat-setup.png) | [![Topic replies, video and reactions](android/docs/chat-topic.png)](android/docs/chat-topic.png) | [![Highlighted Bash and benchmark results](android/docs/chat-code.png)](android/docs/chat-code.png) |

| Task lists (`/todo`) | Charts | Flowcharts |
| :---: | :---: | :---: |
| [![Shared checklist with completed and open tasks](android/docs/chat-todo.png)](android/docs/chat-todo.png) | [![Daily installs versus forecast and traffic sources](android/docs/chat-charts.png)](android/docs/chat-charts.png) | [![Release pipeline with parallel tests](android/docs/chat-pipeline.png)](android/docs/chat-pipeline.png) |

## Stack

Kotlin, Jetpack Compose, Material 3, coroutines, OkHttp, kotlinx.serialization, and DataStore.

## Requirements

- **Device:** Android 13 (API 33) or later.
- **Build:** JDK 17, Android SDK Platform 37.1, and Build Tools 36.0.0.

## Setup

Install the [Android APK from Tangled](https://tangled.org/siroguh.tngl.sh/zulip_mobile/tags/v0.1.22). Enter your Zulip organization’s HTTPS address and sign in.

Point your AI agent to this repository and ask it to walk you through Zurill’s setup and settings.

### Build from source

Set `ANDROID_HOME` to the SDK directory. Connect a device or start an emulator.

```sh
android/gradlew -p android :app:installDebug
```

Debug builds include **Try Demo Workspace**. [Android guide](android/README.md)

## Zulip bots

Build your own bot with OpenCode, Pi, OpenClaw, or Hermes Agent. [Official Zulip integrations](https://zulip.com/integrations/) and community integrations are also available.

Open **Account → Organization users → Show → My bots → Add a bot**. Choose a type, name, and username. For outgoing webhooks, enter the service’s HTTPS URL and select **Zulip** or **Slack-compatible**. Tap **Add a bot → View bot**.

- **Generic bot:** Choose **⋮ → Export zuliprc**. Load the file in your [Zulip API client](https://zulip.com/api/) and run your bot.
- **Incoming webhook:** Choose **⋮ → Integration URL**. Select the integration and destination. Tap **Copy URL**, paste it into the service’s webhook settings, and trigger a test event.
- **Outgoing webhook:** Validate requests with the token from **⋮ → Webhook settings**. Mention the bot in a channel or send it a direct message.

Keep configuration files, webhook URLs, and tokens private.

## Write with OpenCode

OpenCode drafts messages without a Zulip bot. Zurill sends your instructions and selected files. It excludes chat history and existing drafts.

1. On an isolated OpenCode V2 server, create `/home/<username>/zulip-opencode`. Restrict writes to that directory, including shell commands and tools. Keep secrets and privileged sockets out of reach.
2. Run `opencode pair --url https://your-server` on the server. Use an HTTPS address your phone can reach.
3. In a conversation, open **Message tools → Write with OpenCode → +**. Choose **Scan QR code** or **Paste link** within five minutes.
4. Enter the **Remote Linux username**. Verify the server and workspace, tap **✓**, then **Test connection**.
5. Enter instructions, attach any files, and tap **Generate draft**. Open **Review OpenCode reply**, then choose **Insert** or **Append to draft**. Review the message and tap **Send**.

## License

[PolyForm Noncommercial 1.0.0 with the Zurill rider](LICENSE). Personal and noncommercial use is free. For-profit companies with fewer than 10 employees may use Zurill internally for free. Those with 10 or more must buy a license before use. No commercial distribution or monetization of Zurill or its derivatives.
