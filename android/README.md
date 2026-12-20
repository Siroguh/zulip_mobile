# Rill for Android

A native Android client for Zulip. Kotlin, Jetpack Compose and Material 3 Expressive, following the [OpenCode Android](https://github.com/anomalyco/opencode-mobile/tree/dev/android) design system. The app follows the device's light or dark appearance.

## Build

Use JDK 17 and Android SDK Platform 37.1 with Build Tools 36.0.0. Set `ANDROID_HOME` to your SDK directory or set `sdk.dir` in `local.properties`.

```sh
scripts/check.sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Requires Android 13 (API 33) or newer.

## First run

Choose **Try Demo Workspace** for a local session using [the shared fixtures](../shared/README.md). For a real account, enter the HTTPS address of your organization and tap **Continue**. Choose one of the sign-in methods offered by your organization. Password sign-in accepts an email address, or a username with LDAP. **Use an API key** accepts your account email and personal API key. Use Back to change the address. Rill uses the `channel` send type introduced in Zulip 9.0.

**Sign in with …** opens the selected single sign-on provider in your browser. Finish there and choose Rill if Android asks which app to open. Back in Rill, **Cancel browser sign-in** lets you start over or switch methods. Rill holds the one-time pad for Zulip’s mobile flow in memory for up to 10 minutes. It starts the browser on the entered HTTPS origin, accepts one `zulip://login` callback for that organization, and checks the returned user ID with `users/me` before adding or replacing an account. Restart the flow if the app process was closed.

Rill exchanges passwords for an API key only at the entered origin, without following redirects. It verifies the profile before encrypting the account email, server and key in DataStore with an Android Keystore key. Passwords are never saved. The session is excluded from backup and device transfer. Sign out from the account button at the top left.

**Account → Switch account → Add account** connects another organization or user. Tap an account to switch. Back cancels adding an account and returns to your workspace. Only the visible account runs a live event queue. Each account keeps separate local drafts, navigation and messages. On restart Rill opens the most recently selected account; if it cannot reconnect, **Switch account** is available on the retry screen. Sign out of the current account from Account, or use the × beside another account in the switcher. Signing out discards that account’s local drafts. The demo is separate and never saved.

Recent and Direct group the newest 75 messages by conversation. Load older pages at the end of the list. If the organization’s plan limits message history, Rill shows the server’s notice at the oldest available page of the conversation, feed or search results. Use the compose icon on a channel’s topic list or on Direct to start a conversation. Only visible unread messages in a foreground transcript are marked read.

**Account → Navigation → Home view** chooses Recent, Inbox or Combined feed for this account in Rill and Zulip on the web. Select **Go to home view** to open it now. Keyboard users can press **Ctrl + [** or enable **Esc goes to the home view**. Back from Inbox or Combined feed returns to Recent. Rill applies the startup choice once when the account first connects, unless you’ve already started interacting. Reconnecting and changing preferences on another device leave your current conversation in place.

**Account → Navigation → When I tap a channel** syncs with the Zulip web sidebar. Choose the top topic or channel feed (feature level 269), topic list (383) or top unread topic (401). Top unread opens the first topic with unread messages in your chosen order, falling back to the top topic. Both skip muted topics and open the feed if there are no eligible topics. General chat channels open their single conversation. To see the full list and channel settings, choose **Topics** from the topic or feed menu.

**Account → Navigation → Topic order** (feature level 525+) sorts by **Recent activity** or places **Resolved topics last**. In **Channel preferences**, choose a different order for that channel or restore **Account default**. Both settings sync with the web sidebar. Muted topics stay below other topics; within each section, the most recently active topics come first.

On a topic list, use **All topics** to switch to **Standard view** (exclude explicitly muted topics, even in muted channels), **Followed**, **Not followed** or **Muted topics**. Combine this with **Any status → Resolved** or **Unresolved** and the **Filter** button to match words in any order. Back from a conversation restores the channel’s filters. Clearing the keyword keeps the selected view and status.

**Account → Navigation → Open message feeds at** sets the starting point on this device: newest message (default), first unread, or first unread only in topics and DMs. Explicit message links and search hits take priority. Use **Jump to…** in a topic, DM, channel or Combined feed to go to the first unread or newest message. On feature level 445 and later you can also jump by date here and in search results. Choose a suggested day or use the calendar. The day starts at midnight in the device time zone. If nothing matches on or after that day, Zulip returns the newest messages.

Under **Direct → New direct message**, tap one person or choose **New group message** and select at least two people. Search without losing selections; tap a selected chip to remove it. **Continue** opens the conversation for that exact set of recipients. In an existing DM, **View actions → Start a group with these people** preselects the participants. Changing the group does not transfer messages or unsent text.

**Recent → Filters** combines Standard view, All topics or Followed topics with Include DMs, Unread and Participated. Choosing a folder (including No folder) hides DMs. Participation means you sent a message in the loaded history; load older messages to expand it. Unread uses the account index, including muted topics in All topics. Tap the active filter summary to change or reset these choices. Filters and keywords survive Back and tab switches within this workspace. Mark all as read still applies to the whole organization.

Search on Recent or Direct filters loaded conversations as you type. Recent matches channel and topic words in any order, DM participants, visible senders and message previews. Submit with the keyboard or **Search all messages** to search the organization. Tap Starred, Mentions, Unread, Sent by me or Files for a shortcut. Combine terms such as `channel:design topic:"Inbox layout" -has:image` or `sender:me is:starred`; use IDs or emails for people. Results are individual messages. Opening a hit loads its context with paging in both directions. Demo search is a local approximation, without full-text indexing.

In a topic or DM, **Search this conversation** keeps the exact topic or recipients while you search and refine results. Choose **Search all messages** to expand the scope. Back restores your unsent reply. **Add filter** shows examples: `id:109` finds one message; `near:109` and `date:2025-01-31` (445+) start around a message or local calendar day. Combine one starting point with filters and page in either direction. Starting points do not restrict which messages match, so searches containing one omit bulk read actions and Save as view.

**Add filter → Conversation containing a message** (`with:109`, feature level 271+) finds the whole conversation that currently contains that message. It follows moves even in saved views. Combine it with keywords or sender filters. A channel and topic together, or a DM, serve as a fallback if the message becomes unavailable. Bulk read actions are hidden because the destination can change.

Choose **Add filter** or type `channel:`, `topic:`, `sender:`, `dm:`, `dm-including:` or `mentions:` (446+) and pick a suggestion. Channels come from your subscriptions. Topics come from the selected channel or, without one, from loaded messages. People are shown by name and ID; muted people are omitted. For a group DM tap **+** beside each person except the last, then tap the last name. `dm:` matches the exact conversation; `dm-including:` finds every DM with that person. Submit to search. Partial names are filtered locally.

**Add filter → Channel type** searches shared history in public or web-public channels, including channels you haven’t joined. **Archived channels** searches messages you received in archived channels (489+). Use **Message contains** for links, images, files or reactions, **Message type or status** for filters like `is:resolved`, and **Message feed** to exclude muted conversations with `in:home`. Type `-` before a filter to exclude matching messages. Choices and pinned views reflect the connected server’s capabilities. Unsupported filters stay visible for correction instead of being dropped.

Search shows full messages newest first, with matching words highlighted in topics and message text. Tap the conversation heading to open a hit in context, or use its message menu for reactions, stars, reminders, Markdown, moderation and manual reads. Scrolling results never marks messages read. **Mark as read** refreshes an unread search, and Back from the conversation returns to the selected hit.

**Recent → Views** lists pinned and additional destinations. Combined feed lists individual unmuted messages. On Zulip 11.0 feature level 390 or newer, choose **View actions → Save as view** from a search, give it a name and optionally pin it. Use IDs for people and IDs or subscribed names for channels. Edit a view in the list to rename, unpin, remove it or restore a built-in default. Changes sync with Zulip. Unsupported web filters are labeled rather than opened as broader searches.

**Inbox** lists unread, unmuted conversations, even those outside the latest page of previews. Counts on Recent, Direct, Channels and topic lists come from the same account-wide unread snapshot. An @ beside a count indicates mentions. Tap an Inbox conversation to jump to its first unread message regardless of your usual landing preference. **Next unread conversation** in the Recent, Inbox or conversation menu opens the oldest outstanding unread outside the current conversation. Back returns to the previous view.

If Zulip truncates its unread snapshot, Inbox warns that counts may be incomplete and offers **Search all unread messages** for paged results. If the server omits the snapshot entirely, Inbox groups paged unread search results instead.

While the workspace is resumed, a Zulip event queue updates the visible feed, topics, channel list, or directory. The client reconciles the visible snapshot after registration and reconnects with backoff on network errors. Edits, deletions, flags and reactions refresh up to the latest 1,000 loaded messages; earlier pages can be loaded again. A banner indicates interrupted live updates. Use Refresh to request a snapshot manually. This build has no background notifications or persistent message cache.

## Profiles

**Account → Organization users** lists people visible to you. Search by name or user ID, filter by role, or choose **All bots** or **My bots**. **Administrators and owners** includes everyone with administrator access. **Show deactivated instead** switches to inactive accounts. Muted users are hidden. Open a row to see its profile; Back restores your filters.

**Account → Invitations** lists pending invitations you can manage. Filter by email, inviter, ID or “link”. Review the role, inviter, expiration and join notification before resending an email, copying a reusable link or revoking either type. Only owners can manage invitations to become an owner. Rill rechecks access before acting, copies links to the sensitive clipboard and closes this list on backgrounding. Resending in the demo is simulated.

Use **Invitations → +** to create a reusable link on servers at feature level 261 or higher. Choose the role, expiration, default channels and extra channels. Guests start without defaults. Select eligible groups from level 322; administrators can override or omit the custom Welcome Bot message from level 416. Review private history and administrative access before creating the link. **Review link** opens the matching pending invitation for explicit copying. If creation cannot be confirmed, check the list before trying again.

Choose **Invite by → Email** to send invitations with the same access and expiration choices. Enter addresses separated by commas or new lines and review the deduplicated recipient list. From feature level 267 you can turn off join notifications. Email and link permissions are independent. If the server accepts only some invitations, the results list the accepted and skipped addresses separately. A rejected batch stays editable; an uncertain result directs you to check pending invitations. The demo sends no email: try `maya@example.org` and a new address together to see partial success.

Bot rows show the bot type and owner. Bot owners and organization administrators can select **⋮ → Deactivate bot** to stop its integrations without deleting its messages. **Show deactivated instead → ⋮ → Reactivate bot** checks the current creation permissions for that type. If the owner is inactive, the acting user takes ownership. Zulip regenerates the key on transfer from feature level 516 and in the 501 backport. The demo’s inactive **Release notes** bot exercises this case.

Choose **⋮ → Profile picture** on a bot you manage to preview its current picture or select and crop a replacement. **Save** uploads the square crop at the server’s size limit. Opening the bot’s profile shows the saved picture read-only.

Select **⋮ → Bot API key** on an active bot. **Show API key** fetches its key on demand (feature level 463+). **Replace API key** needs confirmation and immediately invalidates the old key. Copy the replacement to your integration; the dialog blocks screenshots and clears its copy when you leave Rill. If replacement is interrupted, check the current key before trying again. The demo uses temporary synthetic values.

Search **All bots** or **My bots** by email, name or ID. Bot owners and administrators can change the name or, from feature level 447, edit the username and preview the new address. Administrators can change a bot’s role (130+) or **Change bot owner**. Select an active person and review the transfer. Manual transfers keep the key; replace it separately if the previous owner should lose access. From feature level 359 the bot retains all channel memberships on transfer, even in private channels.

From either active bot list choose **Add a bot** (feature level 30+). Pick **Incoming webhook** for notifications, **Generic bot** for automation, or **Outgoing webhook** for an HTTPS service that receives mentions and direct messages in Zulip or Slack-compatible format. Available types follow organization permissions. **View bot** finds the new account by ID in **My bots**. Use **Bot API key** to connect it. The demo creates local accounts and never contacts a webhook.

For an outgoing bot, **Webhook settings** lets its owner or an administrator view or copy the service’s verification token, change the destination or request format and review where messages will go. The token is separate from the API key and remains valid after changing the URL. Backgrounding closes this secure editor and discards unsaved changes. Conflicting updates require reopening it.

For an incoming webhook bot, choose **⋮ → Integration URL** (feature level 463+). Search the integrations installed on your server and choose a direct message to the bot owner or a subscribed channel. Set a single topic or let the integration choose. Depending on the service, you can filter events and branches, match Slack channels or configure other URL options. **Copy URL** retrieves the key and builds a sensitive clipboard entry locally. Leaving Rill closes the form. The demo has GitHub, Slack and dbt examples.

At feature level 463+, use **⋮ → Export zuliprc** to copy or save a configuration for a generic bot you manage or a webhook bot you own. **My bots → Export botserverrc** lists all your active outgoing webhook bots together, regardless of the current search. Review the list before choosing a destination. These files contain plaintext API keys and, for outgoing bots, verification tokens. Rill fetches credentials only after you choose where to export them.

Administrators can use the three-dot menu beside a person to change their name or role. Only owners can grant or remove ownership, and the last active owner cannot step down. Review the current and new roles before saving, particularly when changing your own access. Changes to the target account or your permissions can invalidate an open editor.

**Edit profile** in this menu also includes administrator-only fields, such as **Job title** in the demo. Only changed fields are sent. Unedited values follow live changes; if someone changes a field you’re editing, reopen the profile to review the conflict before saving. Personal edits under **My profile** use the organization’s self-service field permissions.

**Deactivate user** disables access for that person and their bots. Choose whether to email them (feature level 135+) and optionally enter a comment. On feature level 459+, you can also remove their name and picture. Deleting their sent messages by category requires the organization’s message deletion permission. Review the selections before confirming; deletions are permanent and apply to owned bots too. To restore access, select **Show deactivated instead → ⋮ → Reactivate user**. This retains the previous role, memberships and API key. Bots remain deactivated. The demo simulates these changes without sending email.

**Account → Account details** shows your full name, delivery email and Zulip server version. Tap your name to change it, or your email address to request a confirmation link. The existing address stays in use until you follow the link. If required, sign in again with your new address. Organization and server restrictions apply, with administrator and owner exceptions for name and email changes.

**Change password** appears when Zulip email authentication is enabled. Enter your current password and confirm a new one within the server’s length limits. The server checks its strength. Passwords are cleared when the app goes into the background. The demo accepts `demo-only` as its current password, discards the replacement and sends no email.

**Account → Account details → Deactivate account** asks for confirmation with the current organization and identity. Deactivation disables access across devices and disables your bots. Messages and files remain. Ask an administrator to reactivate the account. Rill signs out only that account after Zulip confirms success. If you’re the only owner or last active user, the dialog explains what to do. In the demo this ends the local session.

**Account → Time and time zone** changes the 12/24-hour clock and the local time shown to others on your profile. Search for a city or region, select a zone and choose **Save**. You can turn off suggestions to update the zone when you travel. Message times, global times and scheduled deliveries always use your device’s time zone. Open a message’s three-dot menu for its date, exact time in seconds and UTC offset.

Open **Profile picture** on a profile to load its picture. **Account → My profile → Profile picture** lets you choose an image, adjust the square crop, preview it and save, or reset to the organization default. Rill uploads just the cropped PNG, scaled down to fit the server limit. Organizations can reserve changes for owners and administrators. The demo keeps the picture in memory until you leave.

Open **Account → User groups** or tap a group mention. Search active or deactivated groups, follow subgroups and open members’ profiles. **Message members** opens a DM or preselects the recipients for review. It excludes yourself, counts each member once, and is unavailable if membership is incomplete or includes muted users. Zulip restricts the group directory for guests.

Open **User groups** on an active profile to search current memberships and groups you can add the person to. Each row distinguishes direct membership from membership via subgroups. Confirm one change at a time; removing a direct member preserves access through any subgroups. On your own profile these controls respect the group’s join and leave permissions.

Where permitted, use **+** in User groups to create a group with people and subgroups. **Group actions** offers editing, joining, leaving, deactivation and reactivation. **Manage members** edits direct membership only; a person removed here may still belong through a subgroup. Changes are applied on Save. Zulip 10.0 feature level 311 adds combined member and subgroup updates, and Zulip 11.0 feature level 386 adds reactivation.

In **Create group** or **Edit group**, open **Group permissions** to choose who can manage, add or remove members, join, leave or mention the group. Choices follow the server's permission metadata (feature level 326 or newer). **Done** returns to the editor; **Save** submits changed permissions with their previous values for conflict detection.

Tap a sender’s name, use **View profile** in the message menu, or tap the person icon beside a name in **New direct message**. Enter an email there for an explicit lookup. Profiles show the role, availability, local time, visible email address and custom fields. Use **Direct message** to open a conversation, **Messages sent** to search by user ID, or **Subscribed channels** for visible active channels (Zulip 12.0 feature level 440). Your own card is under **Account → My profile**.

**Subscribed channels** lets you filter by channel name and open a channel by tapping its name. For another active person or bot (bots require feature level 458), use **+** or **×** beside a channel to review a subscription change. Available actions depend on organization and channel permissions, private content access and bot ownership. The review identifies the person, channel, private history access and Notification Bot options. Back keeps the filter. Changes are checked again against the current account and subscription before saving.

**My profile → Edit profile** appears when your organization has editable custom fields. Choose dropdown values, dates and people or enter text, links and external account names. Clear an optional field to remove it. Only changed fields are sent on Save; Cancel discards the edits. Required fields must be filled in.

## Availability, typing and privacy

**Account → Notifications** updates Zulip’s delivery rules for direct messages and mentions, followed topics and channels. Changes sync immediately. Customize desktop sounds, unread badges, message previews, digest and login emails, and the interval for grouping email notifications (1 second to 7 days). **Automatic topic actions** controls when Zulip follows and unmutes topics, and whether resolution notices count as read. Available options depend on the organization and server. Mobile delivery settings apply to devices already registered for push; this Android build does not register a device yet.

Under **Channel notifications → Customize by channel**, search muted channels and those whose settings differ from your defaults. Turn on **Show all joined channels** to customize another one. **Reset notifications…** previews unmuting the channel and copying your current defaults to its overrides. Choose **Use current defaults**, review, then **Save**. You can also match one setting at a time. Zulip accepts On or Off for existing overrides, so they can differ again if you change your account defaults later. Untouched **Default** values continue to inherit automatically.

Under **Account → Alert words**, add one word or phrase at a time or remove an existing alert. The list syncs with your Zulip account. In messages Zulip flagged for an alert, matching words are highlighted without regard to capitalization. Notification delivery follows the server’s preferences.

Choose **Mute user** on a profile. Zulip marks the sender’s messages as read and stops their notifications. Rill hides one-to-one conversations, masks group recipients and replaces the sender’s channel and group messages with notices. Tap **Reveal** to read an individual message, then **Hide message** to collapse it. Search `dm:123` for a specific conversation by user ID. **Account → Muted users** lists muted accounts and lets you unmute them. The initial message list waits for the account’s mute settings.

Use **Account → Set status** to share a short message and an optional emoji. To remove both, select **Clear status → Save**. Status and online, idle or offline indicators appear in the direct message directory and one-to-one conversations. Foreground sessions use incremental presence updates (Zulip 9.0 feature level 263) and server timeouts. Zulip enforces invisible mode; switch off **Show when I’m online** under Privacy.

Changes from other clients can update the status text or emoji independently. Changing online visibility leaves both intact.

On Zulip 11.0 (feature level 407) or later, administrators can use **Organization users → ⋮ → Set status** for another active person. Check the name and ID before saving. Changing one field preserves the other. If another client updates the same field, reopen the editor to review the latest status.

**Account → Privacy** controls typing notifications for direct messages and channels, incoming typing indicators, read receipts and online visibility. From feature level 163, choose who can see your email address. Narrowing access applies immediately; widening access asks for confirmation. Changes sync across devices. The app waits for the server’s preferences before sending typing notifications. Message edits use the edit-specific endpoint from Zulip 10.0 feature level 361. The transcript shows typing above the composer and editing under the relevant message. Indicators expire on the server’s schedule and clear on backgrounding.

## Channels

Choose **Channel feed** from a topic’s actions, its channel’s topic list or the information panel of an accessible public channel. The feed skips muted topics, even when you deliberately open a muted channel. **Recent → Combined feed** shows full messages across unmuted conversations. Tap a heading or choose **Open conversation** on an individual message to reply in context. Back returns to the selected message. Search starts with the feed filter, which you can edit.

**Account → Navigation → Mark as read on scroll** has independent settings for this Android device (all accounts, retained across restarts) and the account’s web and desktop clients. **Always** marks visible messages read in foreground feeds and conversations. **Only in conversations** skips channel and combined feeds. **Never** leaves reading manual. A dot marks each unread message. Use **Mark as read** in its menu or **Mark all as read** in the header menu. Marking a message unread exits the open transcripts so it stays unread. Channel-wide actions include muted topics and older history; check the scope in the confirmation.

**Channels → Default channels** shows the channels new members join by default. Owners and administrators can search eligible public and web-public channels and confirm additions or removals. Changes take effect for new members, including pending invitations, without changing current subscriptions. The list refreshes when defaults, permissions or channels change.

**Channel information → Mobile push for new subscribers** (feature level 507+) lets administrators and owners enable mobile push by default for first-time subscribers. It’s also available during creation and from **Browse channels** before joining. Current and returning subscribers keep their preferences. This is a server setting, separate from your own **Channel preferences**.

**Channels → Channel folders** lists active and archived folders on Zulip 11.0 (feature level 389) and later. Organization owners and administrators can create, edit, archive empty folders, restore them and change their order (feature level 414). Choose a folder when creating or editing a channel, or **No folder** to remove the assignment. Tap a folder heading to collapse it. Searching by channel or folder name reveals matching channels even inside collapsed folders. Pinned channels stay at the top.

Use **Channels → +** to search available channels by name or description, inspect their visibility and join. **Create channel** requires feature level 417+. Available types and topic rules depend on organization permissions. Public channels can be announced; private channels can share earlier history with new subscribers. Where enabled, web-public channels are readable by anyone on the internet. Administrators can subscribe new members by default to public and web-public channels. Review either of these choices before creating. General chat only opens directly in the new conversation when you join.

**Initial subscribers** starts with you selected. Search by name or user ID to add people and bots. **Show selected only** narrows the list; **Done** applies the selection and **Cancel** discards picker changes. To create a channel for others, clear **Subscribe me** and select at least one other account. Review names, IDs, roles and access before creating. If you skip joining a private channel, you may need an invitation to access it later.

**Channel information → Message retention** shows how long messages are kept, including the current organization default for channels that inherit it. On eligible plans, owners can select **Organization default**, **Forever** or **Custom period** in days, including at channel creation. Review changes before saving. Shortening retention can delete existing messages for everyone during daily cleanup. The demo stores the policy for the session without running cleanup.

**Account → Organization settings → Message retention** shows the default for all direct messages and channels without an override. Eligible owners can review and change it. Rill checks the current default and ownership again before saving and reads the policy back, including after a lost response. If another owner changed the policy, review the new default before trying again.

In **Organization settings → Onboarding**, owners and administrators can change the introductory emails sent to new users. The initial sign-in email is independent. From feature level 416, enable a custom Welcome Bot message, write Markdown and use **Send me a test message → View message** to inspect the actual direct message. Back preserves your edits. Review and save the organization default separately. It applies when people join, including through pending invitations, unless the invitation overrides it.

**Organization settings → Custom linkifiers** shows the ordered rules for turning text into links in messages and topics (feature level 176+). Search by pattern, URL or example. Owners and administrators can start from an example, review additions and edits, confirm deletion and reorder the complete list (202+). The first matching pattern wins. From level 471, enter example text and a reverse template for pasted URLs; from level 478, add alternative URL templates one per line. The editor checks named groups and verifies that the reverse template reproduces your example. Zulip validates the rule when you save.

In a conversation, paste a matching URL or place the cursor in one. Tap **Replace URL with …** above the composer to use the organization's shorthand. **Undo** restores the original URL until you edit or move the cursor. Only the URL under the cursor changes; repeat for other links. Rill checks that the rule reproduces the full URL locally before suggesting it. In the demo, try `https://old.example.org/tasks/123` → `#123`, then preview the message to see its link to the current issue tracker.

In **Channel folders**, toggle grouping separately for the Channels tab (feature level 411) and Inbox (431). Each setting also changes your corresponding web view. Inbox keeps direct conversations separate from channel folders.

From a channel’s topic list, choose **View actions → Channel information** to see its description, history policy and subscribers, or to leave. Search subscribers to remove a person or choose **Add subscribers** to invite someone from the organization. Review access to private history and choose whether Notification Bot should send a direct message when adding (feature level 397+) or removing (515+) someone. Earlier servers notify only on addition. Membership changes are subject to server permissions. The demo keeps changes in memory and sends no notifications.

**View actions → Channel preferences** can pin, mute, set a personal hex color and override desktop, sound, push, email or wildcard notifications on the server. Default means the channel inherits your account setting. Only changed options are submitted. Pinned channels come first. Muted channels are hidden from Recent except for followed or explicitly unmuted topics. The notification preferences affect Zulip delivery settings; this Android build does not yet register for push delivery.

**Channel information → Edit channel** changes the name, description, visibility, private history and topic policy. Expanding access to history requires confirmation. Channel information also offers the channel email address and archiving. **Channels → + → Archived channels** lets you unarchive (Zulip 11.0 feature level 388). Archived history stays readable. The demo retains failed scheduled messages for rescheduling after unarchiving.

**Topics → New topic** opens general chat when the topic name is blank and the channel permits it. The organization supplies the display name, the default rule and the topic length limit. A channel can override that rule or allow only general chat. Existing history and unsent text stay available when a rule changes. Sending, scheduling and moving messages respect the updated destination rules. Filter topics or Recent by the displayed name, or use `topic:""` in a server search.

Channels can restrict posting and starting topics separately. The topic list explains restrictions and hides **New topic** when you can only reply or read. Existing drafts stay editable. If posting is blocked, Rill stops sending typing indicators and disables **Send** and **Send later**. **Retry** checks permissions again after a lookup fails. In the demo, try replying to **#random → Coffee spots**, then compare **#releases → Android beta**, where posting requires Design team membership. Sharing and forwarding check the destination before uploading files or adding a draft.

**Refresh** in a channel or topic also reloads posting permissions. If a link opens an empty page of history and you can only reply to existing topics, Rill checks the channel’s accessible topic list before deciding whether you can reply. This also applies to general chat.

In a read-only conversation, **Message tools** still lets you format and preview your draft and browse **My uploads**. Uploading new files, inserting stored files and creating calls require a writable draft. Rill checks again after Android’s file picker returns. When editing an existing message, the tools follow that message’s edit permission.

## Message actions

When composing, editing or scheduling a channel message, **Review** shows people who aren’t subscribed, groups without a subscribed member and links to private channels some readers may not be able to open. You can dismiss the notice and keep writing. If you have permission, choose **Subscribe** next to a person and confirm the channel and notification choice. This changes their access immediately and leaves your message unsent. In the demo, mention **Maya Chen** and **Design team** in **#support**, then link to **#releases**.

Type `#` or choose **Message tools → Link to a channel or topic**. Tap a subscribed channel to insert its link, or **Topics** to pick a conversation. Type `#design>lay` to find “Inbox layout” in design, or `#>` to search topics in the current channel. Topic words can be in any order. **Channel only** skips topic selection. Rill inserts Zulip Markdown at the cursor and uses a permalink for ambiguous names such as `Build@123`. General chat links require feature level 346.

Use **Copy link to message** beside a message, or the top-right menu to copy a channel, topic or DM conversation link. Quotes include a link back to the original. Tap a conversation link from the current organization in a message or preview to open it here, or paste it into message search and choose **Open conversation**. Rill looks up the current destination of linked messages, including moved topics, and highlights the target of a message link. Back returns to the previous conversation and its draft. Copying a link does not grant access.

From a browser or another app, share a single Zulip HTTPS conversation URL to Rill and choose **Open conversation**. You can also share the URL as plain text in a draft. Rill accepts explicit Android `ACTION_VIEW` intents addressed to `chat.rill.android/.MainActivity`; ordinary web links still use your browser. Choose a matching account or add one. Matching includes the HTTPS host, port and, for multi-person DM links, your participant ID. Signed-out links stay in memory while you sign in. The link never initiates sign-in or contacts its host by itself.

Messages and composer previews render headings, nested lists, quotes, inline formatting, Unicode emoji, tables and code blocks. Scroll wide tables and code sideways, or use **Copy code**. Tap a mention to open that person’s profile. Global times use the device time zone. Tap a spoiler heading to reveal or hide its content; conversation previews and local filters only see the heading.

Sending scrolls to the latest message once your post appears in the conversation. If you scroll up, **Jump to latest** returns to the bottom, even within a long message.

**Collapse message** hides the body, reactions and conversation preview for your account. Choose **Show more** under the sender’s name to restore it. Both changes sync with Zulip.

Website and embedded video cards show the host and server-provided details. **Hide link previews** and **Show link previews** change just your view of that message on Zulip 13.0 (feature level 510) or newer. The original links and uploaded images stay available. Rill doesn’t fetch third-party previews.

Where the organization enables moderation requests (Zulip 11.0 feature level 382 or newer), choose **Report message** from a message’s menu. Review the selected message, choose a reason and add up to 1,000 characters of context. **Other** requires a description. Moderators receive the selected message and report; reporting grants no additional access to the conversation. The demo simulates submission locally.

Open the three-dot menu beside a message to star it, mark it unread, quote it into the current draft, inspect its Markdown, check available read receipts or see its edit history. Marking a message unread exits the transcript to preserve the unread flag. Use Add reaction for quick emoji or enter an emoji name. Tap an existing reaction to add or remove your vote.

In **View Markdown**, use **Copy and close** or **Share** to pass the original text to the Android clipboard or share sheet. Long-press a word and adjust the handles to copy, share or quote just the selection. **Quote and reply** also works directly from search results and feeds. It checks the current conversation, opens the message in context and appends a linked quote to the existing draft for review. Back returns to the original result. Moved messages and pending or uncertain sends must be resolved first.

In the demo, **View Markdown**, quotes and edits use the original sample text, including mentions, attachment links and code fences. Website cards and thumbnail markup are only part of the rendered message.

From another Android app, share text, a link or Markdown to **Rill**. Choose an account, then a channel and topic or one or more DM recipients. Review the text and audience and choose **Add to draft**. Existing draft text stays first. Back steps through the choices without inserting anything; sending is always a separate action. If signed out, sign in first or cancel the pending share on the sign-in screen. Pending text is held only in memory. Rill accepts a single `text/plain` or `text/markdown` share up to 65,536 UTF-16 units and never opens a shared URI as text.

Share one or up to 20 files with an optional caption using the same account and destination picker. The sending app must grant read access to each `content:` URI. Review names and sizes, exclude unwanted or oversized files, then choose **Upload to draft**. This uploads to the chosen organization immediately. After all files succeed, Rill checks the audience again and appends the caption and links together. Sending is separate. **Stop** interrupts a batch. Completed files stay in **My uploads** and are reused within the current review. Exclude an unavailable file to continue with the rest, or retry. If an upload may have succeeded, Rill asks before trying it again. A new share replaces the current review.

Use **Select messages** to quote several loaded messages from one conversation or forward a selection across conversations. Collapsed messages and muted senders stay out of the picker. **Forward message** and **Forward selection** in View Markdown also work with one message or excerpt. Pick an existing or new topic in a joined channel, yourself, a person or a group DM. Review the audience and choose **Add to draft**. Rill rechecks each source and the destination, then appends the quotes in chronological order with individual permalinks. Nothing is sent until you tap **Send**.

**See who reacted** groups people by emoji. Search for a person or emoji and tap a name to open the profile. Muted people are omitted. **Account → Emoji preferences → Show names on reactions** syncs with Zulip (feature level 125+). On messages with up to three reactions, names replace counts when everyone on that reaction is visible and identified.

**Account → Emoji preferences → Convert emoticons before sending** syncs with Zulip independently (feature level 80+). The server renders standalone emoticons such as `:)` and `<3` as emoji when enabled. The draft and Markdown source keep what you typed. The demo applies this setting to previews and newly rendered messages, leaving code and earlier messages alone.

Choose **Message tools → Insert emoji**, **Add reaction**, or **Set status → Choose emoji**. Browse categories, search by name or alias (try “thumbs up”), or paste a glyph to find it. Tap a category again to return to All. The composer inserts Unicode characters or `:name:` for custom emoji at the current selection. Reactions you’ve added have an outline; tap again to remove one. If a newer server recognizes a name missing from the picker, use **Try :name: by name** in reaction search.

**Custom emoji** shows the organization’s active emoji. Messages and reactions keep the original image when a name is reused. Images use a still frame where available, with `:name:` as a text fallback. Deactivated emoji stay visible in history.

In a conversation, type a colon and part of an emoji name (such as `:app` or `:thumbs_up`). Tap a suggestion to complete the token at the cursor. Close the list to keep typing, or finish the shortcode yourself with a second colon. The demo also renders complete Unicode names and aliases like `:love:` and `:+1:` in ordinary text. Active custom emoji take precedence for matching shortcodes.

Topic names are plain text. When starting, moving or forwarding to a topic, or choosing a fixed topic for an incoming integration, use the smiley button or type `:name` and select a suggestion. The picker offers Unicode only and inserts the character at the selection. Typed names left unselected stay literal, and all code points in a multi-part emoji count toward the topic length limit.

In **Account → Custom emoji**, filter the active or deactivated list. If the organization allows uploads, choose **Add emoji**, enter a name and preview an image. Rill submits the original PNG, GIF, JPEG or WebP up to 5 MiB. The server may apply a smaller limit. Authors and administrators can deactivate an emoji with the × button after confirming the image and name.

Choose **Edit message** near the top of your message’s menu in a conversation, channel feed, Combined feed or search results. The editor shows the destination and raw Markdown. Typing indicators and call links use that conversation. Saving keeps you in the current view and refreshes the results; the message may disappear if it no longer matches your search. Reply drafts stay separate.

Use **Message tools** while editing for formatting, mentions, channel and topic links, emoji, global times, calls and files. The same cursor suggestions, linkifier shortcuts and keyboard commands work as in a reply. **Preview message** renders the edited text without saving. Choose **Upload files** for new attachments or **My uploads → Insert into edit** to reuse a file. File and call links go after the current selection. **Close** or Back asks before discarding changes. Edits live only in the open workspace; they are not saved as local or server drafts.

Rill rechecks the author, destination, original text, editing policy and deadline before saving. If the message changed or moved, copy your edits and reopen it to review the latest version. From feature level 379 the server can also reject a concurrent edit using the previous content hash. Archived channels are read-only. An expired editor keeps the unsaved text selectable for copying. **Edited** and **Moved** are separate indicators on Zulip feature level 365+. Resolving or reopening a topic alone does not count as a move. Earlier servers may report a move as an edit.

Organizations can disable read receipts and history, or limit history to moves. **Move history** shows topic and channel changes without past message bodies. Changing these policies closes any affected history or receipt dialog.

**Delete message** checks current organization and channel permissions, including nested groups, when the menu opens and again after confirmation. A grant to delete any message overrides the sender’s time limit; otherwise you need permission to delete your own messages and must still be within the deadline. The latter also covers messages sent by bots you own. Review the sender and text before confirming. The demo owner can moderate other senders’ messages; changes are local and reset on exit.

The topic header menu offers resolve/reopen, rename and move according to your permissions. Moving a whole topic follows the destination with your unsent text. If you already have a draft there, **Review other drafts in this conversation** lets you switch between them. **Move messages** on an individual channel message can also move just that message or the conversation from there onward. Select a subscribed channel, topic name and which topics should receive a notice. The demo records moves in edit history without generating bot notices.

Resolution and moving messages are separate permissions. Rill checks organization and channel grants, including nested groups, before offering these actions. The move editor checks posting and topic creation in the destination and explains when only existing topics are allowed. For time-limited moves of a whole topic, Rill checks the oldest accessible message even when it’s outside the loaded page. Try a smaller range if older messages are past the deadline. On confirmation, Rill checks permissions and the original message location again.

If the whole topic can’t move, cancel and ask a moderator to keep it together. **Review recent messages only** looks up the first eligible message using the server’s suggested ID or, from feature level 445, the applicable time limit and a date anchor. Review the starting message number and time, destination and notices before pressing **Move**. Rill never moves a smaller range automatically.

Owners and administrators can use **Topic actions → Delete topic** in active channels. Confirmation covers all accessible history, not just the loaded page. Rill checks the role, channel and reviewed message destination again before deleting. Sending and scheduling to that topic pause during deletion. Unsent drafts stay on this device. Zulip deletes in batches; if a response is lost, check what remains before starting another deletion.

When a live update moves a topic or its later replies, **Review move** checks where the messages are now. Choose **Keep replying here**, **Open moved messages** (leave your draft here), or **Move draft and open**. A channel change can change the audience. Rill pauses typing indicators, sending and scheduling for that conversation until you choose, and saves the notice with local drafts across restarts. Pending or uncertain sends stay at the original destination. Moving a single message does not redirect the conversation.

Use the same menu to follow, mute, explicitly unmute a topic or return to its channel default. Recent hides explicitly muted topics unless you choose All topics. The channel list of topics keeps them at the bottom. Find followed or muted messages with `is:followed` or `is:muted`. Topic preferences are loaded when connecting and kept current by foreground events.

**Mark as unread from here** applies to the selected message and newer messages in the thread. The header menu marks a whole topic, DM, channel or search result read or unread, including unloaded history. The Recent menu can mark the organization read. Whole-view actions show their scope before applying. If Zulip skips a message in a channel you haven't joined, Rill keeps the conversation open and explains how to mark it unread.

Your own sends start read even with automatic reading disabled. Scheduled messages to yourself and personal reminders arrive unread so they appear in Inbox.

## Message tools

For a long reply, choose **Message tools → Expand composer**. The conversation title stays visible while you write. Use the bottom bar for mentions, emoji, formatting and attachments, or **Preview message** at the top. Back closes the keyboard or formatting bar first, then restores the conversation and the same draft. The top-left arrow collapses the composer directly. Rill pauses automatic reading while the transcript is hidden and returns to it after a successful send.

With an empty draft, choose **+ → Create poll** or **Create to-do list**. Add, reorder or remove rows, then **Insert** to review the editable `/poll` or `/todo` command. The first line holds the question or list title. Put each choice or task on its own line; `: ` separates a task from its description. **Preview message** renders a read-only card.

Tap a choice to vote or withdraw your vote, and tap the vote count to see voters. You can vote for multiple choices. Tap tasks to complete or reopen them. Anyone with access can add options and tasks; only the author can edit the question or list title. Posted entries keep their original wording. Changes sync through Zulip’s widget submessages.

Choose **+ → Add call link** or **Add call link** while editing a message. The organization selects the provider. Jitsi Meet, Zoom and recent BigBlueButton servers offer voice and video. Constructor Groups, Nextcloud Talk, Webex and Google Meet offer video. For BigBlueButton and Nextcloud Talk, review the meeting name before creating the room. When prompted, connect the provider in your browser using the same Zulip account, then return to Rill. **Insert** creates a link without sending or saving the message. The demo uses simulated Jitsi links on `meet.example.org`.

Type `@` and part of a name or choose **+ → Mention a person or group**. IDs distinguish people with the same name. Select **Silent** or start with `@_` to refer to someone without notifying them. Suggestions exclude muted users, inactive groups and groups you cannot mention. In channels, type `@topic` or `@all` for the topic and channel audiences. Your organization can restrict broadcast mentions. A profile also offers **Copy mention syntax** and, in a channel conversation, **Reply with mention**.

When a channel has more than 15 subscribers, an active `@all`, `@everyone`, `@channel` or `@stream` mention requires confirmation before sending, saving an edit or scheduling delivery. Check the destination and current subscriber count. If the audience changes while you review it, Rill asks again. A restriction or failed check leaves the message editable. DMs, silent mentions, quotes and code examples skip channel-wide confirmation.

`@topic` checks the same permission when more than 15 people have participated, without a channel-wide warning. Rill counts distinct senders and reactors in available history, including the sender of the new message. Zulip enforces the full topic history on submission.

Select text in a conversation draft and choose **+ → Format text**. Scroll the toolbar sideways to apply emphasis, links, lists, quotes, code, spoilers or a divider. Without a selection, inline and block controls put the cursor between the Markdown markers. Hardware keyboards support Ctrl+B, Ctrl+I, Ctrl+Shift+C and Ctrl+Shift+L. **+ → Insert global time** uses the Android date and time pickers and inserts the chosen date’s local UTC offset. Preview before sending to see the rendered result.

**Account → Send message keys** or **+ → Send message keys** controls whether Enter on a physical keyboard sends the message or saves the edit. The setting syncs with Zulip on the web from feature level 81. Use **Ctrl+Enter** to send or save either way. **Shift+Enter** and the on-screen return key insert a newline. Until the preference loads, Enter inserts a newline. Keyboard submission follows the same checks and retry confirmations as the buttons.

A character counter appears near your organization’s message limit. Overlong replies, edits and scheduled messages stay editable, but you must shorten them before sending or saving so Zulip won’t truncate them. The counter includes Markdown and indentation and ignores leading line breaks and trailing whitespace. An emoji like 🚀 counts as one character; combined emoji can use several.

Tap **+ → Upload files** to open Android’s document picker. Selecting one file starts its upload immediately. To attach several files, long-press one and select up to 20. Review names and sizes, exclude unwanted files, then choose **Upload to draft** or **Upload to edit**. Rill checks the whole selection against the organization’s size limit before starting and enforces it while streaming each file, including those with unknown sizes. The demo has a 25 MiB limit per file.

**Stop** or Back during a transfer returns to the file review. Rill keeps completed links, warns when retrying might create a duplicate and inserts the remaining selection together in picker order. Canceling the review leaves the text intact. Already uploaded files stay in **My uploads**. You can edit link labels before sending or saving the message.

Open **Account → My uploads** or **+ → My uploads** to search by file name or exact message ID, show only **Unused** uploads, and sort in either direction by date, name, size or latest linked message ID. The list distinguishes your file total from organization-wide usage. Choose a file to preview media, save a copy, or open a linked message in its current conversation. Back refreshes the selected file and restores the filters. From the composer, **Attach to draft** inserts the Markdown link without sending. **Delete file** permanently breaks existing links. Rill checks the file and linked message IDs again after confirmation and asks for a fresh review if they changed.

Tap an uploaded file link in a message or preview, then **Choose location** to save it with Android’s document picker. Rill requests short-lived access from Zulip and streams the file to the selected destination without sending account credentials to file storage. Cancelling a transfer can leave a partial document.

Rill displays matching Zulip thumbnails inline, capped at 2 MiB each and held in memory for the current workspace. Tap a thumbnail or uploaded image link for a full-screen preview. Pinch or double-tap to zoom, drag to pan, and use the arrows to browse images in loaded messages. The gallery skips spoilers, collapsed messages and muted senders. **Copy link** copies the original upload address. Full-screen previews are loaded on demand, limited to 8 MiB and decoded at up to 2,048 pixels on the longest side. **Save file** downloads the original even if the image cannot be previewed.

Tap an uploaded audio or video link and choose **Play audio** or **Play video**. Rill downloads a private, temporary copy (up to 128 MiB), then uses Android’s player. Drag the playback position to seek. Playback pauses when the app loses focus or goes into the background. Videos also appear alongside images in the gallery. Use **Save file** for larger files or formats your device can’t play.

**Account → Local drafts** lists unsent compositions on this device, newest first, including new topics. Reopen a draft in its own conversation or confirm its deletion. Rill automatically saves edits to encrypted, backup-excluded storage bound to the verified account, and restores them on restart. If a save fails, keep the app open and tap **Retry**. The demo keeps drafts in memory only. Sending or scheduling clears the matching draft; an interrupted send restores with a delivery warning and never resends automatically. Signing out with local drafts asks for confirmation before deleting them, including from the connection retry screen.

Open **Server drafts** or **Saved snippets** from **+** or Account. New entries start with the current composition, if any. Saving creates an independent server copy. Edit or delete it from the list. Opening an addressed draft appends the text in its original conversation; inserting a snippet or an unaddressed draft uses the current conversation. Snippets require feature level 297, with editing from 368. If support changes while editing, copy your text before closing.

Open lists of drafts, snippets, scheduled messages and reminders refresh on reconnect and when Zulip reports changes from another device. While editing, refresh waits for you to finish or cancel.

Use **+ → Send later** to schedule a message or **Remind me** on an existing message to set a personal reminder. Pick a date and time in the device time zone. Zulip schedules delivery on the server. Account lists pending and failed deliveries; edit scheduled messages or cancel either kind there. Reminder creation starts at feature level 381, listing and cancellation at 399, and optional notes at 415. Rill counts notes against the server’s character limit. If a server accepts a reminder but ignores the note, the confirmation explains what was scheduled. Demo deliveries run when you next refresh messages or the outbox in the same session.

Each pending reminder appears beneath its original message, earliest first. Tap a time to find that reminder in **Reminders**. The list shows a readable summary of the server’s reminder and offers **View Markdown** when the source differs. **Open original message** looks up the current conversation, even after a move. Back restores the list at the selected reminder and preserves your draft. If the original is gone or no longer accessible, you can still cancel the reminder.

In **Account → Scheduled messages**, choose **Send now…** and review the destination, time and text. **Unschedule and open** cancels delivery and opens the message for editing. Tap **Send** when ready. An existing reply stays separate in **Local drafts**. Rill saves a recovery copy before cancelling. If cancellation can’t be confirmed, check both the schedule and conversation before sending that copy.

## Verification

From `android/`, run `./gradlew --configure-on-demand :core:test :server:test` for the JVM suites without the Android SDK. Run `scripts/check.sh` before pushing Android changes, then follow the [demo acceptance path](../shared/README.md#demo-acceptance-path) on an emulator. Keep real accounts out of tests and screenshots.

## Delivery

POST bodies are single-use, including when a server asks for an immediate retry. Pending sends and failures belong to the conversation. You can send elsewhere while waiting. If delivery is uncertain, use **Check latest** before sending again. A rejection leaves the draft editable and distinguishes permission, channel, broadcast and rate-limit errors.

If you change the composer while sending, Rill keeps both messages until the result arrives. On failure, **Review other drafts in this conversation** lets you reopen the original, keeping your newer text as a separate local draft. Opening a draft never sends it.

Rill sends a unique `Idempotency-Key` and reuses it on an unchanged manual retry after an interrupted request, server failure, pending result, authentication failure or rate limit. Zulip feature level 529+ caches results for at least 24 hours; older servers ignore this protection. For uncertain deliveries outside that guarantee, Rill asks before retrying. Changing text or destination starts a new request. Only explicit saves create server drafts.

## Design sources

The palette, type ramp, controls, rounded Material Symbols and OpenMono follow
[OpenCode Mobile at 4336aa0](https://github.com/anomalyco/opencode-mobile/tree/4336aa02e4174c05d1c0fdbc519bc9d23b1c8f4e/android/core/src/main).
Inter comes from Google Fonts. License notices ship in `app/src/main/assets/licenses/`.
The offline emoji index uses [Zulip’s names and aliases](https://github.com/zulip/zulip/blob/08237228caa8ec016a83f53c13f1db2d89790402/tools/setup/emoji/emoji_names.py) (Apache 2.0) with [emoji-datasource](https://github.com/iamcal/emoji-data) 16.0.0 (MIT) for category, order and Unicode presentation. Android supplies the glyphs.
