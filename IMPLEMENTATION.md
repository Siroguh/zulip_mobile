# Rill implementation status

**Android 13+ · 20 December 2026** · [Try the demo](android/README.md#first-run) · [Implementation](#how-it-works) · [Partial features](#partially-implemented) · [Remaining work](#still-to-build) · [Verification](#verification)

Rill is a native Zulip client for Android. You can connect multiple accounts, read and send messages, manage conversations and administer parts of an organization. Real accounts can keep an encrypted, read-only copy of Recent across restarts. **The biggest gap for daily use is background push delivery.** The iOS client has not started.

The images below are captures of **Northstar · Demo** and a local HTTPS test organization on the original Pixel 8 emulator running Android 15. They show separate test sessions. All people, messages and attachments are synthetic.

![Light Recent list with four unreads, dark Inbox grouped by channel, and a search hit opened in context with automatic reading paused](android/docs/reading.png)

*Left to right: Recent, Inbox, and a message opened without marking the conversation as read. Resume opts back into the device’s reading policy.*

## Implemented and exercised

These are specific working flows. Related web options that still need work are listed below. The [Android guide](android/README.md) has the full interaction paths and server-version requirements.

| Area | What you can do | Where to start |
| --- | --- | --- |
| Accounts | Discover a server over HTTPS, sign in with a password, LDAP username, personal API key or advertised browser provider. Switch users and organizations, edit account details and sign out individually. | Sign-in screen; **Account → Switch account** |
| Reading | Use Recent, Inbox, Combined feed, channel feeds, topics and DMs. Filter and fold rows, jump to an unread conversation, a date or either end of history. Review the scope before bulk read changes, or mark unread from a message. | **Recent → Inbox**, **View actions**, unread counters |
| Search and navigation | Search by conversation, person, flags, text or message ID. Open a hit in context, return to that hit, share supported searches and copy links to topics, DMs and individual messages. | Search icon; long-press a conversation or open **⋮** |
| Replies | Start topics, one-to-one and group DMs. Reply privately, mention the sender, quote or forward selected messages, expand the composer and look up another conversation without changing the destination. | **Channels**, **Direct**, message **⋮** |
| Composition | Format Markdown, continue lists, insert mentions, emoji, links, snippets and calls. Preview, schedule, set reminders and restore displaced drafts. Drafts are separate by account and destination. | **+** beside the message field; **Account → Local drafts** |
| Message actions | Star, react, inspect receipts and history, compare edits, remove content, delete or report. Participate in polls and to-do lists. Move messages or whole topics, resolve, follow and mute where allowed. | Message **⋮**, sender long-press, **Topic actions** |
| Attachments | Review photos, camera captures, files, Android shares, clipboard content and drops. Stop and resume eligible large uploads. Browse thumbnails, open full media and remove your uploads. | **Message tools**, **Account → My uploads** |
| Channels | Browse, create, join, leave, archive and restore. Manage folders, membership, private history, default subscriptions, retention, pinning, colors and notification overrides. | **Channels → +**, **Channel information**, **Channel preferences** |
| People | View profiles, edit profile values and pictures, set status, mute users, inspect and manage groups, and review role and activation changes. | Tap a sender; **Account → Organization users** |
| Administration | Manage invitations, bots, webhook configuration, custom emoji, linkifiers, onboarding, retention, read receipts, organization language and many new-user defaults. | **Account → Invitations**, **Organization users**, **Organization settings** |
| Appearance and input | Switch device theme, adjust separate web preferences, choose emoji artwork, set the clock and time zone, configure send keys and navigate with a physical keyboard. | **Account → Appearance**, **Navigation**, **Keyboard shortcuts** or `?` |

![Silent mention completion by profile alias, an ordered image and video upload review, and two local drafts for the same topic](android/docs/composing.png)

*The alias finds the person but is not inserted into the message. Uploads add links to the draft. Opening another draft keeps the current text.*

### Reading and writing code

Open **#engineering → Faster local builds**. **Wrap** fits the Bash example to the screen. **Copy code** preserves the original four lines, including the indentation before `echo`. Search for `install` to see matches inside both a comment and a string.

![Light theme with wrapped Bash copied into the composer, dark search results highlighting two matches, and Python language suggestions in the message editor](android/docs/code.png)

*In a reply or edit, use **Format text → Code** or **Ctrl + Shift + C**. A single selected line becomes inline code. Multiple lines or an empty selection create a block. Choose **Code language** to search the [offline catalog](shared/code/pygments.tsv) of 600 languages and 925 tags. Choosing Python after typing `py3` keeps that exact alias.*

If the organization has configured a playground, open it from the block. When several sites support the language, choose one first. The review shows where the code will go. Cancelling leaves the code in Rill. On the Pixel 8, the browser received all four lines; the demo’s fictional host does not run code.

![Review before opening Shell lab, the organization’s code language and playgrounds, and a removal warning that also resets the default](android/docs/playgrounds.png)

*In **Account → Organization settings → Code blocks**, administrators can set or clear a default, add a provider and remove one. In the demo I added Sandbox for `northquery`, set that default and removed Sandbox. Zulip resets a matching organization default even when Query editor still supports the same language.*

On servers at feature level 530 or later, open a channel’s topic list and choose **View actions → Channel information → Default code language**. Channel administrators can override the organization default or switch back to it. Explicit language tags still take priority. You can also choose the default when creating a channel.

![Reviewing py3 for the design channel, previewing a code block with no tag, and the same block labeled Python after sending](android/docs/channel-code.png)

*The draft in the middle image has no language after the opening backticks. The preview and sent message both use Python. Resetting the channel to **Organization default** affects subsequent renders.*

### Read Recent without a connection

Choose **Account → Offline messages → Save recent messages** for each account you want to use offline. The encrypted copy includes up to 75 recent messages for 24 hours. It excludes muted conversations, muted authors, collapsed messages, spoiler bodies and media. Use **Turn off and delete copy** to remove it.

![Read offline after a failed connection, local search for heavier with the keyboard open, and the saved Inbox layout thread with two unread labels](android/docs/offline.png)

*Left and right: I stopped the app, disconnected the test server and reopened the saved thread from **Read offline**. Center: searching `heavier` in the demo finds an earlier reply. Back preserves the search. Both unread replies stayed unread after exiting.*

In the HTTPS test, reconnecting replaced an edited message and removed a deleted one. A second offline restart showed the revised copy. A rejected login invalidated it, even after disconnecting again. Two test organizations with the same user ID retained distinct messages when switching offline. The DataStore file contained none of the plaintext test markers; signing out removed the two copies one at a time and left the session file empty.

## Partially implemented

| Area | Working boundary | What is missing or still needs verification |
| --- | --- | --- |
| Notifications | Account, channel and new-subscriber delivery settings sync with Zulip. Live events refresh the visible workspace. | Register this installation, receive notifications when Rill is closed, route taps to the right account and withdraw stale notifications. |
| Offline use | Accounts and local compositions survive process death. An opt-in copy of Recent preserves text and unread labels for 24 hours. | Older history, attachments and composing from a saved conversation. Edits, deletions and access changes made elsewhere can be missing until reconnection. |
| Authentication | Native credential exchange and browser callback handling are implemented and tested against synthetic HTTPS. | Verify real configured providers and enterprise deployments. Browser-mediated passkeys depend on the provider; there is no native passkey flow. |
| Search and navigation | Interactive results, saved views, native conversation links and supported search links work. | Cover remaining web filter combinations and saved-view fragments. Unsupported links must never silently lose filters or change the DM audience. |
| Rich messages | Native paragraphs, quotes, lists, tables, spoilers, syntax highlighting, code defaults, playground links, emoji, timestamps, previews, files and media work. | Render math, integrate an animated GIF picker and verify code execution with configured external providers. |
| Language and display | Personal language changes Zulip web, desktop and personal notifications. Admins can independently set automated notices and invitation language. Web font and spacing controls sync separately from device theme. | Translate Rill’s English menus. The server validates the offline language choices; availability can vary by version. Web typography settings do not resize native text. |
| Channels and permissions | The client evaluates current role, group membership, policy, destination and deadlines for supported actions. | Expose the remaining channel and organization permission editors, including who may post, start topics, invite, move, edit and delete. |
| Users and defaults | People can edit permitted profile values. Admins can configure many starting preferences, welcome messages and default channels. | Create, reorder and remove profile field definitions; finish default settings and reset existing users to defaults. |
| Calls and integrations | Create an editable call link through configured providers. Manage supported bots, credentials and webhook URLs. | Organization provider configuration, live provider verification, remaining bot storage and integration workflows. |
| Accessibility | Native text selection, labeled controls, keyboard navigation, focus handling and alternate touch paths exist for many flows. | Complete a TalkBack, large-text, landscape, switch-access and hardware-keyboard pass across the whole app. |

![Draft synchronization deletion warning, personal language search for español with keyboard visible, and the organization’s English to Deutsch review](android/docs/settings.png)

*Scope matters. Disabling server draft sync deletes this account’s server copies. Personal language applies to one account. Organization language controls automated channel notices and invitation emails, leaving existing preferences alone.*

## Still to build

1. **Android push delivery.** Add registration, renewal, removal on sign-out, notification permission and channels, privacy-aware previews and account-bound deep links. Verify a locked device, two accounts and revoked access.
2. **Deeper offline history.** Let people choose conversations for longer offline reading within storage and retention limits. Recheck access and the exact destination before handing an offline draft to the live composer.
3. **Joining and creating accounts.** Support joining from invitations, account setup, organization creation and first-run guidance. Admin welcome settings are already available to existing users.
4. **Account and organization management.** Add personal API-key rotation, organization profile and branding, domains, authentication methods, access restrictions, exports and consent, analytics and deactivation. Review server-only and hosting-specific actions for appropriate native or browser entry points.
5. **Native iOS.** Implement SwiftUI screens, secure account storage, networking, notifications and platform sharing. Run the same synthetic scenarios and compare behavior with Android.

## How it works

| Layer | Responsibility and entry points |
| --- | --- |
| [Android app](android/app/src/main/java/chat/rill/android/) | Kotlin and Compose with Material 3 Expressive. [Theme](android/app/src/main/java/chat/rill/android/ui/Theme.kt) and shared controls use the OpenCode-inspired palette, Inter, OpenMono, small corners and hairline borders. [WorkspaceView](android/app/src/main/java/chat/rill/android/workspace/WorkspaceView.kt) connects screens to lifecycle-aware state. |
| [Core](android/core/src/main/kotlin/chat/rill/core/) | Platform-independent Kotlin. [Workspace](android/core/src/main/kotlin/chat/rill/core/Workspace.kt) owns navigation and actions. Coroutines and state flows coordinate immutable screen snapshots, account isolation, permissions, history, draft recovery and cancellation. [Chat](android/core/src/main/kotlin/chat/rill/core/Chat.kt) defines the client boundary. |
| [Server](android/server/src/main/kotlin/chat/rill/server/) | [Zulip](android/server/src/main/kotlin/chat/rill/server/Zulip.kt) uses OkHttp and kotlinx.serialization. [Events](android/server/src/main/kotlin/chat/rill/server/Events.kt) registers and renews the foreground queue. [DemoClient](android/server/src/main/kotlin/chat/rill/server/DemoClient.kt) implements the client against in-memory fixtures. |
| [Shared contract](shared/README.md) | [Synthetic responses](shared/fixtures/), wire-format examples, acceptance scenarios and offline emoji data. A second native client can use the same examples without importing Android UI or storage code. |

### Behavior worth preserving

- **Identity:** verify the user at the entered HTTPS origin. [AccountVault](android/app/src/main/java/chat/rill/android/account/AccountVault.kt) stores encrypted account material, drafts and optional [Recent snapshots](android/core/src/main/kotlin/chat/rill/core/OfflineHistory.kt) using Android Keystore and DataStore. Never persist passwords, temporary download URLs or the demo session.
- **Reading:** [UnreadIndex](android/server/src/main/kotlin/chat/rill/server/UnreadIndex.kt) tracks a server queue, independently of loaded history pages. Filters and folds do not change totals. Search and paused context views do not mark messages read.
- **Sending:** a send belongs to its destination. Never resend automatically. An unchanged manual retry can reuse its idempotency key. For uncertain delivery outside the server’s deduplication guarantee, require review. [Delivery details](android/README.md#delivery).
- **Drafts:** local autosave and explicit server saves are separate. A sync-off event invalidates old server IDs even if sync returns in the same event batch. Preserve unsaved editor text and local replies.
- **Uploads:** [UploadBatch](android/core/src/main/kotlin/chat/rill/core/UploadBatch.kt) retains completed files across manual retries. [TusUpload](android/server/src/main/kotlin/chat/rill/server/TusUpload.kt) checks the server offset and previously attempted bytes before resuming eligible files. Checkpoints last for the current review.
- **Administration:** [OrganizationSettings](android/core/src/main/kotlin/chat/rill/core/OrganizationSettings.kt) checks role and reviewed values again, writes only the selected setting, then reads it back even after an uncertain response. Never replay a destructive write automatically.

## Verification

The Android check at `cb95ac4` passed **490 tests** with zero failures, errors or skips, plus debug assembly and lint. Tests include [workspace behavior](android/core/src/test/kotlin/chat/rill/core/WorkspaceTest.kt), [Zulip requests and events](android/server/src/test/kotlin/chat/rill/server/ZulipTest.kt), [login](android/server/src/test/kotlin/chat/rill/server/LoginTest.kt) and [resumable transfers](android/server/src/test/kotlin/chat/rill/server/TusUploadTest.kt). Synthetic HTTPS and emulator tests complement these suites. Live provider and production-organization behavior still needs separate verification.

| Reviewed inventory | Indexed | Covered | Partial | Unreviewed |
| --- | ---: | ---: | ---: | ---: |
| Zulip API operations | 164 | 83 | 38 | 43 |
| Zulip help articles | 256 | 52 | 105 | 99 |

The [coverage file](shared/android-coverage.json) records individual operations and articles. **Unreviewed means no assessment yet.** The lists overlap, and some entries concern legacy APIs, hosting or other platforms. Adding the rows together would not measure overall product completion.

Run from the repository root with [Android prerequisites](android/README.md#build) and PyYAML installed:

```sh
android/scripts/check.sh
python shared/parity.py --missing
```

The [comparison script](shared/parity.py) uses a pinned OpenAPI revision and the live help index. For a repeatable comparison, pass `--spec path/to/zulip.yaml --help-index path/to/help.html`. It checks inventory membership, not behavior.

**Reproduce the screenshots:** install the debug APK, choose **Try Demo Workspace**, and follow the [demo acceptance path](shared/README.md#demo-acceptance-path). Try `id:113` in search and open context with reading paused. In **#design → Inbox layout**, enter `@_pixel` to find Maya. In **Account → Language**, search `espan`, cancel, then save. Set **Organization settings → Organization language** to German and reopen both pickers: the account should still show **español** and the organization **Deutsch**.
