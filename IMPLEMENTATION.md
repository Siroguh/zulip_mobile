# Rill features

Rill is a Zulip client for Android 13 and later. You can use several accounts, follow conversations across channels and direct messages, and manage your organization from your phone. Available actions depend on your permissions and the features your Zulip server offers.

[Available](#available) · [Partial support](#partial-support) · [Planned](#planned)

## Available

### Getting an account

On the sign-in screen, choose **Find, join or create an organization**. Find your accounts by email, join an existing organization or create one on Zulip Cloud or a self-hosted server. You can also paste an invitation into **Organization URL**. Check the address before opening it in your browser. After joining, return to Rill to sign in.

If you already know the organization’s address, enter it and tap **Continue**. Choose **Create an account** to register or **Forgot your password?** to request a reset email when the organization offers password sign-in by email.

![The sign-in screen, account setup options and the choice of Zulip Cloud or a self-hosted server for finding accounts](android/docs/account-setup.png)

### Getting started

Tap **Getting started with Rill** to browse channels, find topics, catch up in Inbox or start a direct message. You can also open your profile and notification settings from the guide. Open or dismiss the prompt once, then find the guide in **Account** whenever you need it. Trying the demo leaves the prompt available for your first sign-in.

![The getting started prompt in Recent, the guide and channel discovery](android/docs/getting-started.png)

### Accounts and conversations

| To… | Use… |
| --- | --- |
| Sign in | Enter your organization’s HTTPS address. Choose a password, LDAP username and password, personal API key or a sign-in provider offered by the organization. |
| Use multiple accounts | **Account → Switch account**. Each account has its own messages, drafts and offline copy. You can sign out of one account without removing the others. |
| View, copy or replace a personal API key | **Account → Account details → Personal API key**. Verify your identity with your password or Android device unlock. Replacing the key invalidates the old one immediately. Rill keeps your drafts and updates this sign-in. |
| Review private data exports | **Account → Privacy → Let administrators export my private data**. Review the account and scope before granting consent. Turn it off there to withdraw consent. |
| Catch up | **Inbox** and **Combined feed** reuse messages from **Recent** when they cover the unread list or the latest feed page. Filter conversations, collapse channels or jump to the next unread conversation. |
| Read a topic | Tap its heading in **Channel feed**. Rill opens the topic without another download when the feed already includes enough history, even for messages sent before you joined. |
| Find a message | Type in **Recent** or **Direct** to filter loaded conversations immediately. Tap **View matching message** to open the highlighted reply with automatic reading paused. Back restores the filter and scroll position. Use **Search all messages** for older history, then save or share the search. |
| Share a view | In **Recent → Views**, tap the link icon beside a view. Recipients see their own Inbox, drafts and other personal views. Saved search links include the filters and search text. |
| Keep your place | Jump to a date or the beginning or end of a conversation. Open a message in context without marking replies as read. Choose **Resume** to restore automatic reading. |
| Manage unread messages | Mark a message and the replies after it as unread, or mark a topic, channel or larger selection as read. Review the scope before applying a bulk change. |
| Find topics you follow or mute | Open **Account → Configured topics**. Search by channel and topic together, filter by status and sort by channel or last change. Back from a conversation restores your place. Choose **Use channel default** to remove an override. |

![Recent conversations, unread topics grouped by channel in Inbox, and a message opened with automatic reading paused](android/docs/reading.png)

A lock marks a private channel. In **Recent** or **Inbox**, tap the menu beside a topic to follow it, mute it or change its read status without opening the conversation.

Tap a conversation heading in a feed or search results to jump to that message. Rill reuses the surrounding replies when the conversation is already loaded and up to date. This also works in **Look up messages** while you write.

![Private topic actions in Recent, the unread topic in Inbox and its follow status in Configured topics](android/docs/private-topics.png)

![A match in an earlier reply, the highlighted message in Inbox layout, and a matching DM in Direct](android/docs/local-search.png)

### Printing messages

Open a topic, DM, feed or search results and load the messages you need. Choose **Topic actions** or **View actions → Print messages**. Check the message count, then tap **Print preview** to choose pages, print or **Save as PDF** on Android.

The document includes loaded text, conversation names, authors and local timestamps. It omits drafts, hidden messages, spoiler contents and media. Large selections may need a narrower search.

![Print messages in a topic, review the four selected messages and save as PDF in Android](android/docs/printing.png)

### Messages and drafts

- Start a topic, a one-to-one conversation or a group DM. Reply privately, mention a sender, quote messages or forward several messages together.
- New DMs, search suggestions and **Choose DM recipients** reuse the same list of people while connected. Rill checks the recipients again before moving a draft or forwarding content.
- Write in the compact or expanded composer. Once you start a reply, tap **+** and choose **Preview message** or **Send later** near the top. You can also set reminders on existing messages.
- Open **Message tools → Look up messages** while writing. Recent and previously opened conversations reuse messages already in memory. The **To:** bar keeps the reply destination visible. Tap it to return to the draft.
- [Write with OpenCode](android/README.md#message-tools) by scanning a QR code or pasting an HTTPS pairing link. Test the connection without starting a session. New sessions use `/home/writer/zulip-opencode` and can run tools without asking. The server must restrict writes to that directory. Once accepted, one request per account can finish while Rill is closed. Review the reply in its original conversation, append it to your draft and send it yourself.
- Tap the message field to show formatting icons for text, lists, quotes, links, tables, spoilers and code. Hold an icon to see its name. Insert mentions, emoji, local times, saved snippets and call links. Create and participate in polls and shared to-do lists.
- Keep multiple local drafts per conversation. Save drafts to Zulip separately. If a send is interrupted, **Check latest** lets you look for the message before sending again.
- **Message tools → Change destination** moves a draft to another topic or DM after review. The topic picker shares live updates with the channel browser. Moving a draft never sends it.
- React, star, collapse or report messages. See read receipts and edit history where permitted. Edit, remove content, delete or move messages. Follow, mute, resolve or reopen topics.
- Attach files from the camera, gallery, file picker, clipboard, drag and drop or Android’s share menu. Review the destination and file order before uploading. Resume eligible large uploads, browse **My uploads**, view images and play audio or video.
- Choose **Message tools → Insert GIF** in a reply or edit. Search or browse **Featured**, preview the animation, then tap a picture to insert it. Type a description between the brackets. The picker shows which provider receives your search. Administrators can set a rating limit or disable the picker in **Organization settings → GIF picker**.
- Tap **Play animation** to play GIF and animated WebP uploads. To play them automatically, go to **Account → Appearance**. Linked GIFs from other people have a separate **Load GIF** control.
- Share the original image, audio, video or other uploaded file from chat or the viewer. Files over 128 MiB must be saved first. On a website preview, the share icon sends the link.

![Mention suggestions, a photo and video ready for upload, and two local drafts for the same topic](android/docs/composing.png)

![Looking up Recent, a DM and a search result while the reply stays addressed to Inbox layout](android/docs/lookup.png)

![Choosing a channel and topic, then reviewing a draft move from Inbox layout to Type scale](android/docs/draft-destination.png)

![Reviewing a sample OpenCode reply in the demo and appending it below an existing draft](android/docs/opencode.png)

### Image and website previews

Owners and administrators can open **Organization settings → Message previews** to choose whether new messages show linked images and videos or website previews. On Zulip 12.0 and newer, choose **100%**, **150%** or **200%** thumbnail height. The phone’s width can limit how large a preview gets.

When linked image previews are off, a GIF appears as a link. Type a description between the brackets to give it a readable label.

![GIF selection in the demo and the organization’s message preview controls](android/docs/gifs.png)

To hide a website or video preview for yourself, open the message menu and choose **Hide link previews**. Choose **Show link previews** to bring it back. This requires Zulip 13.0 or newer.

### Tables, polls and to-do lists

Choose **Table** on the formatting bar to insert an editable two-column table. To convert a range from a spreadsheet, paste tab-separated text, select it and choose **Table**. The first row becomes the header.

Tap the share icon to preview the whole table, poll or list. Choose **SVG** for a scalable image or **PNG** for a bitmap. Tables also offer **CSV**, including when the table is too large for an image. All three formats include columns outside the screen.

Polls show the question, choices and vote counts. The shared image omits voter names and your checkmarks. To-do lists include the number completed, task descriptions and checked items. Both capture the state shown when you opened the menu.

![Table with SVG, PNG and CSV options, poll results without personal selections, and a to-do list with progress](android/docs/sharing.png)

### Equations

**+ → More formatting → Math (LaTeX)** wraps one selected line in `$$`. With multiple lines or no selection, it creates a `math` block. Tap an equation to copy its source with or without the Zulip markers. The share icon offers **SVG**, **PNG** and **LaTeX**. For inline equations, tap the expression first.

For a single equation copied from a website, **+ → More formatting → Paste KaTeX** or **Ctrl + V** inserts the LaTeX if the browser includes it. **Undo · Paste as plain text** restores the original clipboard text.

![Inline and displayed math, sharing the equation as SVG, PNG or LaTeX, and copying the source with or without Zulip markers](android/docs/math.png)

For a matrix, separate columns with `&` and rows with `\\`. For example, put `A=\begin{bmatrix}1 & -2 \\ x_1 & \frac{3}{4}\end{bmatrix}` in a math block. **Preview message** shows the aligned columns and full-height brackets. Rill supports rectangular matrices up to 10 rows, 10 columns and 36 cells within the equation’s complexity limit.

![Matrices and a determinant in a conversation, copying a matrix for Zulip and previewing the pasted equation](android/docs/matrices.png)

To line up the equals signs in a calculation, put `\begin{aligned}x+y&=5\\x&=2\\y&=5-x\\&=3\end{aligned}` in a math block. Each `\\` starts another row. Use `&=` at the start of a row to continue without repeating the left side. The same alignment appears in the preview and in SVG and PNG exports.

![Two aligned calculations, the original LaTeX and the preview after pasting into the composer](android/docs/aligned.png)

### Mermaid diagrams

Choose **Mermaid diagram** on the formatting bar to start with an editable flowchart or wrap selected text in a `mermaid` block. Use **Preview message** to check the drawing before sending. Other clients can read the original Mermaid code even if they don’t draw diagrams.

Tap a diagram to open it full screen. Double-tap a branch to enlarge it, pinch to zoom, or use **Zoom in** and **Zoom out**. **Reset zoom** brings the whole diagram back into view. The share icon sends the entire **SVG**, **PNG** or **Mermaid code** at any zoom level. [Try a 100-node flowchart](shared/fixtures/rescate-orbital.mmd).

Rill draws diagrams on the device with [Pele](https://pele.run/). Links and external images inside the drawing are disabled. If a diagram is too large or contains a syntax error, the code stays visible.

![Orbital rescue in chat, the full flowchart, and a close-up of the propulsion sequence](android/docs/diagrams.png)

### Reading and sharing code

**Code** formats a single selected line inline. With multiple lines or no selection, it creates a code block. To force a block for one line, choose **+ → More formatting → Code block**. **Code language** offers language names and aliases. **Wrap** fits long lines to the screen. The share icon opens Android’s options for copying or sending the original code with its indentation and line breaks.

![Wrapped code, search matches inside a code block, and language suggestions while editing](android/docs/code.png)

An explicit language on a block takes precedence over the channel default. Channels without an override and direct messages use the organization default. **Channel information → Default code language** controls the channel override on servers that support it.

![A channel’s default language, a preview with no explicit language tag, and the sent message highlighted as Python](android/docs/channel-code.png)

**Open in playground** shows the destination before sharing the entire block with an external site. Administrators manage providers under **Organization settings → Code blocks**. Removing a provider can also clear the organization’s default code language.

![External site confirmation, organization code settings, and a removal warning about the default language](android/docs/playgrounds.png)

### Channel information

Tap the header of a topic, topic list or channel feed to read the description, see subscribers and follow pinned links. A link to a specific message opens with automatic reading paused. **Browse channels** searches channel names and visible description text. Back returns to the same filtered list. Use **Refresh** to check for new channels without clearing the search.

In **Edit channel**, use Markdown to pin a channel (`#**design**`), topic (`#**design>Inbox layout**`), message (`#**design>Inbox layout@109**`) or website (`[label](URL)`).

![Finding a channel by description, pinned links in channel information and a pinned message with reading paused](android/docs/channels.png)

### Channel permissions

Open **Channel permissions** from channel information or when creating a channel. Choose who can post, start topics, manage the channel, subscribe, add or remove subscribers, move messages, resolve topics and delete messages. Search for a role, group or person and review the selection before saving.

To let everyone reply to announcements, leave **Send messages** open and restrict **Start new topics**. Private channels with protected history require everyone who can post to be able to start topics. If you lose permission to post, your unsent reply stays editable.

![Channel permissions, a reviewed posting change and the preserved reply after posting is restricted](android/docs/channel-permissions.png)

### People, channels and settings

| Area | What you can do |
| --- | --- |
| People | Browse the directory, view profiles and group memberships, edit profile details, change your picture, set a status or mute someone. |
| Channels | Browse, create, join, leave, archive and restore channels. Filter by channel or folder name and return to the same results with Back. Organize folders, pin or mute channels, choose colors and set notification overrides. |
| Membership | Invite people, manage subscriptions and groups, change roles, and deactivate or reactivate users and bots. |
| Message rules | In **Organization settings → Editing, deletion and moves**, allow or disable editing, choose which history readers see, and set separate time limits for edits, deletions, topic moves and channel moves. |
| Moderation requests | Owners and administrators can choose a private channel for new reports or turn reporting off. Check the channel’s membership before saving. Existing reports stay in their original channel. |
| Automated notices | Choose where to announce new channels, new members and Zulip updates. Review who can read each announcement or turn it off. On Zulip 12.0 and later, choose whether to post settings changes in the affected channel. |
| Organization profile | Review and edit the public name and Markdown description. On Zulip 6.0 and later, choose the organization type used for onboarding and allow or withdraw permission to appear in the Zulip communities directory. |
| User identity | In **Organization settings → User identity**, restrict changes to names, email addresses and profile pictures. On Zulip 9.0 and later, require unique names for new accounts and name changes. |
| Profile pictures | On Zulip 12.0 and later, owners and administrators can open **Organization settings → New user defaults → Default profile pictures** and choose Jdenticon or Gravatar for future members. Existing pictures stay the same. |
| Calls | On Zulip 8.0 and later, owners and administrators can choose a service in **Organization settings → Call provider**. Select **None** to hide **Add call link** or choose **Jitsi Meet** to use a custom HTTPS server. Review the change before saving. |
| Organization | Set welcome messages, default subscriptions, retention, read receipt access and preferences for new members. Manage custom emoji, linkifiers, bots and webhooks. Search and filter member consent under **Organization settings → Export consent**. |
| Personal preferences | Choose a home view, reading behavior, keyboard shortcuts for sending, clock, time zone and emoji style. Rill’s light or dark theme is independent of Zulip’s web and desktop theme. |

Turning off server draft synchronization deletes the account’s drafts on Zulip, including those saved on other devices. Local drafts and snippets remain available. Personal language preferences and the organization’s language for invitations and notices are separate.

![Server draft deletion confirmation, personal language selection and organization language settings](android/docs/settings.png)

![Organization profile, available organization types and review of a change from Business to Research](android/docs/organization-profile.png)

Directory consent leaves registration and web access unchanged. Zulip chooses which eligible communities to list. Self-hosted communities must contact Zulip support separately.

![Communities directory consent, review before granting permission and review before withdrawal](android/docs/community-directory.png)

![User identity settings, review of the unique name requirement and the four restrictions enabled](android/docs/user-identity.png)

![Private channels for moderation requests, review of a new destination and confirmation before disabling reports](android/docs/moderation.png)

![Automated notices, filtering destinations and reviewing who can read new user announcements in a web-public channel](android/docs/notices.png)

![Default profile pictures under New user defaults, local examples and review of a change to Gravatar](android/docs/default-pictures.png)

![Available call providers, review of a custom Jitsi address and the composer’s call options](android/docs/call-provider.png)

![Private data export setting, consent review and the administrator’s searchable list](android/docs/consent.png)

### Alerts on this phone

In **Account → Notifications → Alerts on this phone**, turn on background checks for an account. Android schedules a check about every 15 minutes. Battery limits and network access can delay it. **Check now** runs a check immediately.

Rill shows one alert per account for the latest new unread DM or @mention by default. Two options extend these checks:

- **Include alert words** checks unmuted topics for your Zulip words and phrases. **Manage alert words** opens the account-wide list. Matches appear as **New channel message** without revealing the word.
- **Include followed topics and channels** adds messages covered by your Zulip mobile notification settings.

Tap **Turn on background checks** or **Update background checks**. Changing either option clears the previous alert and starts from now. Each check considers up to 100 new unread messages, prioritizing DMs and mentions.

The alert hides names and message text. Tap it to open the message with automatic reading paused. **Show test notification** checks Android’s notification settings without contacting Zulip.

Under **Account → Notifications**, check **Mobile push** in **Followed topics** and **Channel notifications**. Use **Customize by channel** for individual channels. You can follow a topic in a muted channel.

![Turning on word alerts, adding an alert phrase and checking the private Android test notification](android/docs/background-alerts.png)

Turn on **Account → Notifications → Do Not Disturb** to clear current alerts and pause background checks for every Rill account on this phone. The pause survives restarts. Email, other devices and Android’s system settings stay unchanged.

Tap **Alerts paused on this phone** in **Account** to return to the switch, or choose **Resume alerts** in **Alerts on this phone**. Rill keeps each account’s choices and skips messages sent during the pause, using the phone’s clock. In the demo, the switch only affects test notifications.

![Do Not Disturb, the paused status in Account and the Resume alerts button in the demo](android/docs/do-not-disturb.png)

### Mobile devices

Under **Account → Notifications → Mobile devices**, check which devices have active push registrations, when each last requested registration and how to resolve errors. This list requires an organization with push enabled and Zulip feature level 468 or later.

Select **Test device** and confirm the device number to send a test to that device alone. Check the receiving device for delivery. The demo simulates the request locally.

![Mobile device registrations, confirmation for device 42 and the demo test result](android/docs/push-devices.png)

### Joining the organization

In **Organization settings → Joining the organization**, owners can require an invitation, block disposable email addresses or limit sign-ups and email changes to specific domains. Invitations and email restrictions are independent. Adding a domain only affects who can join when **Allow only listed domains** is active.

![Invitation and email requirements, adding a domain and reviewing the allowed list](android/docs/joining.png)

### Sign-in methods

In **Organization settings → Sign-in methods**, administrators and owners can see which methods are enabled and why a method may be unavailable. Owners can change several methods together. The review shows which ones will still work after saving. Keep at least one enabled and test it before turning off another method.

![Available sign-in methods, a warning about disabling the last method and a review of the switch to GitHub](android/docs/sign-in-methods.png)

### Custom profile fields

Owners and administrators can add, edit, reorder and delete fields under **Organization settings → Custom profile fields**. Choose up to two fields to show at the top of profiles. Short text and external accounts can also help people find someone when typing an @-mention.

Renaming or moving a dropdown option preserves everyone’s selections. Removing one clears the saved values of members who chose it. Rill lists those options before you save.

![Custom profile fields, editing Team options and reviewing the removal of Design](android/docs/profile-fields.png)

### Organization permissions

Owners and administrators can open **Account → Organization settings → Organization permissions** and search by permission, group or person. Choose who can create channels, invite people, send direct messages, move or delete messages, manage groups and bots, and more. The available choices depend on your server, plan and role.

Owners can set a **New member waiting period**. For example, choose **3 days**, then set **Create public channels** to **Full members**. People who joined less than three days ago will need to wait unless another grant allows them to create channels. Increasing the wait can affect existing members too.

Compare the current and proposed access before saving. Changes apply to existing accounts. If someone changes a permission or its group membership during review, check the updated selection before saving.

![Organization permissions, group and person selection, and review before saving](android/docs/organization-permissions.png)

![Custom waiting period, effect on existing members and the Full members choice for creating public channels](android/docs/waiting-period.png)

**Public web access** lets anyone read web-public channels and open their files without signing in. Review which channels carry that designation and what information Zulip’s API makes public. Turning access off keeps the channel settings, so turning it back on can expose earlier messages again.

![Public web access, disabling anonymous reading and reviewing the channels before enabling access again](android/docs/web-access.png)

### Organization exports

In **Organization settings → Data exports**, administrators and owners can request an archive for importing into Zulip. Choose public data only or include private messages accessible to consenting members. Owners can include all private messages when the organization allows full content access.

The list shows who requested each export and whether it is ready, in progress, failed, deleted or on a previous server. **Save file** downloads a ready archive. **Delete** removes the server copy, not files already downloaded.

![Export history, private message scope and deletion review](android/docs/exports.png)

## Partial support

| Feature | Available | Missing |
| --- | --- | --- |
| Notifications | Live updates while Rill is open. Optional background checks for DMs, mentions, alert words, followed topics and channels on Zulip feature level 366 or later. Do Not Disturb across accounts on this phone. | Real-time Android push delivery. |
| Offline messages | Search encrypted Recent messages, keep earlier text from selected topics and DMs across refreshes on Zulip 10+, and draft replies. | Saving attachments offline. |
| LaTeX | Fractions, roots, scripts, limits, rectangular matrices, unnumbered aligned equations and double-struck symbols such as ℝ appear in messages and previews. Long equations wrap at operators or scroll sideways. | Unsupported layouts such as numbered equations show the original TeX. |
| Search and links | Open conversation, message, built-in view and saved search links. | Some web filter combinations. Searches that follow a message after it moves cannot be shared as saved views. |
| Sign-in | Browser sign-in through providers offered by the organization. | Native passkey sign-in. |
| Language | Set the language of Zulip web, desktop, personal notifications and organization notices. | Translations of Rill’s own menus, which are in English. |
| Permissions | Review and change organization and channel permissions. View the workplace billing group. | Change workplace billing membership. |
| Organization defaults | Set preferences for new members. | Reset existing members’ settings to organization defaults. |
| Integrations | Choose a call provider, create call links and manage bots and webhooks. | Configure providers on older servers and manage bot storage. |

### What the offline copy includes

In **Account → Offline messages**, choose up to 75, 250 or 500 recent messages and tap **Save recent messages**. Each account has its own limit. To change it, select a new size and tap **Update copy** while connected.

The copy contains text and stays readable for 24 hours. Long messages can reduce the number saved. Private channels and DMs can be included. Muted conversations, muted authors, collapsed messages, spoiler contents and media are excluded.

In **Read offline**, search by sender, conversation or text. Select **Unread when saved** to see messages marked unread in the copy. While connected, Rill adds new messages and updates read status from live events without downloading the whole list again. Open a result and use the arrows to move between matches while keeping the surrounding messages visible. Reading the copy does not change read status.

While connected, open a saved topic or DM and tap **Save older messages** if earlier history is available. You can add up to 75 messages across conversations. Recent messages take priority when space runs low. Adding history keeps the original expiry time.

On Zulip 10 or later, **Refresh copy** and reconnecting check the earlier messages with Zulip. Rill keeps the latest text of messages still visible in the same conversations. Expired copies and older servers start again with Recent.

To free space for another conversation, tap **Remove** beside the earlier message count and check the conversation and number of messages before confirming. This removes only the extra messages saved on this device. Recent, drafts and the messages on Zulip stay unchanged.

![Removing three earlier messages from Inbox layout, keeping the draft and refreshing the copy with three earlier messages from another conversation](android/docs/offline-older.png)

Choose **Write a reply** in a saved conversation. Rill keeps one separate draft per conversation as you type. You can reopen it with **Edit reply draft**. When connected, go to **Account → Local drafts**, open the reply, check the destination and tap **Send**. Rill never sends it automatically.

Edits, deletions and access changes made elsewhere may be missing until you reconnect. **Turn off and delete copy** removes the saved messages for that account. Local drafts remain until you send or delete them or sign out.

![Offline settings, the unread filter and a matching message in context](android/docs/offline.png)

![Writing a reply to a saved topic and keeping it alongside the original draft and a DM draft](android/docs/offline-replies.png)

## Planned

- **Organization management:** edit branding and organization details, view analytics and deactivate an organization.
- **iOS:** a native app for iPhone and iPad.
