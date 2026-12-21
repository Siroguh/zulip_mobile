# Rill to-do

## High priority

**Partially implemented**

- [ ] Register Android devices for real-time, end-to-end encrypted push notifications and unregister them on sign-out.
  - [ ] Register the device and rotate its key and delivery token independently.
  - [ ] Receive encrypted alerts, verify the account and clear read notifications.
  - [ ] Remove the device on sign-out and erase its local keys even when offline.
  - [ ] Verify live delivery through Firebase on a supported Android device.

<details>
<summary>Completed</summary>

- [x] Restore encrypted messages, channels, topics and reading positions on launch, then sync changes in the background.
- [x] Keep unread counts up to date across signed-in accounts.
- [x] Reopen server drafts, snippets, scheduled messages, reminders and uploads without waiting for another download.
- [x] Reuse people and group lists while connected. Recheck permissions before saving changes.
- [x] Keep the current conversation and scroll position visible during reconnection.
- [x] Let users save selected attachments alongside offline messages.

</details>

## Medium priority

**To do**

- [ ] Add native passkey sign-in.

<details>
<summary>Completed</summary>

- [x] Translate Rill’s menus, dialogs and accessibility labels into Spanish.
- [x] Support JWT authentication.
- [x] Show Zulip topic summaries when the server and permissions allow them.
- [x] Let administrators upload an organization icon and separate logos for light and dark themes.
- [x] Show organization usage statistics.
- [x] Let owners review and deactivate their organization.
- [x] Let administrators create accounts directly where permitted.
- [x] Subscribe people to a channel in bulk from another channel or a group.
- [x] Add a channel’s subscribers to a group.
- [x] Support more combinations of web search filters.
- [x] Share saved views that follow moved messages.
- [x] Update link previews as website details arrive while composing.
- [x] Add guest indicators and warnings before messaging guests.
- [x] Reset existing users’ preferences to organization defaults, with an option to preserve personal choices.
- [x] Set the day for weekly organization digests.
- [x] Let administrators hide message content in notification emails.
- [x] Let organizations require encrypted push notifications.

</details>

## Lower priority

**To do**

- [ ] Build a native iPhone and iPad client.

<details>
<summary>Completed</summary>

- [x] Add storage management for bot accounts.
- [x] Render numbered equations and additional LaTeX layouts.
- [x] Preserve rich formatting and include image previews when printing messages.
- [x] Allow authorized users to edit workplace billing group membership.
- [x] Support call provider settings on older Zulip servers.

</details>
