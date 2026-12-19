# Zulip client contract

`fixtures/` contains synthetic Zulip responses for one organization. These files are used by the Android demo and loopback tests. Keep them free of production content, credentials and personal information. A native iOS target can bundle the same files as test resources.

## Tracking parity

Run `python shared/parity.py --missing` with PyYAML installed to compare [reviewed Android coverage](android-coverage.json) to the pinned Zulip OpenAPI operations and the current help-center index. Omit `--missing` for counts. `--spec` and `--help-index` accept local snapshots for offline review.

Mark a surface partial if any options or user flows remain missing; move it to covered after verifying the behavior. An unreviewed item has no coverage claim. The two indexes overlap and include administration, integration and platform-specific guides. They are discovery aids, not a percent-complete metric or a substitute for testing the web client's behavior.

| Fixture | `/api/v1/…` (GET unless noted) | What it exercises |
| --- | --- | --- |
| `server-settings.json`, `login.json` | `server_settings`, `POST fetch_api_key` | Check available login methods without Authorization. Allow LDAP usernames when advertised. Exchange the unmodified password for the returned email and key at the entered origin, then verify the profile. |
| `profile.json` | `users/me` | User 1 is the signed-in person. |
| `last-owner.json` | `DELETE users/me` | Confirm the organization and identity. For `CANNOT_DEACTIVATE_LAST_USER`, distinguish the only owner from the last active user by `is_last_owner`. Remove the active local account only on explicit success. |
| `calls-queue.json`, `calls-events.json`, `call-created.json`, `bigbluebutton-created.json` | `POST register`, `events`, `calls/bigbluebutton/create`, `POST calls/{provider}/create` | Resolve the configured provider and token state. Prefer the realm Jitsi URL. Use voice options only for Jitsi, Zoom and BigBlueButton (337+). Treat BigBlueButton join paths as organization-relative. |
| `members.json` | `users` | New direct messages use active user IDs. The organization directory separates active and deactivated users, excludes muted IDs and distinguishes bots by `is_bot` and `bot_owner_id`. Include owners when filtering for administrator access. Reload on `realm_user` events. |
| `members.json` | `PATCH users/{id}` | Administrators can rename a person or assign a role. Send one changed property, recheck both accounts on live updates, and refresh after success. Ownership transitions require an owner and cannot remove the last active owner. |
| `members.json`, `account-queue.json`, `account-events.json` | `DELETE users/{id}`, `POST users/{id}/reactivate` | For people other than self, omit `deactivation_notification_comment` for no email or send a blank form value for email without a note (135+). At 459+, encode optional `actions` as JSON in the query. Resolve `realm_can_delete_any_message_group` recursively for message removal and revalidate after group and policy changes. Reactivation does not undo deletion or restore bots. |
| `members.json`, `bot-queue.json`, `bot-events.json` | `DELETE bots/{id}`, `POST users/{id}/reactivate` | Bot owners and administrators may disable ordinary bots. Skip system bots, imported stubs and deleted accounts. Before reactivation check `can_create_bots_group`, plus `can_create_write_only_bots_group` for incoming webhooks, or the pre-344 `bot_creation_policy`. Review any ownership transfer and key change before confirming. |
| `bot-key.json` | `GET bots/{id}/api_key`, `POST bots/{id}/api_key/regenerate` | For managed active bots, show keys only on explicit request (GET from 463). Confirm rotation, never replay, redact diagnostics, mark clipboard content sensitive and clear the key on background, directory invalidation or dismissal. |
| `members.json`, `bot-queue.json` | `PATCH bots/{id}` | Preserve the bot’s numeric role separately from its bot identity. Send one of `full_name`, `role` (130+), `short_name` (447+) or `bot_owner_id`. Preview the username with `-bot@` and `realm_bot_domain`; recheck actor, bot and new owner before writing. Manual ownership transfers do not rotate the key. |
| `bot-created.json`, `bot-queue.json` | `POST bots` | Send `full_name`, `short_name` and numeric `bot_type` (generic 1, incoming 2, outgoing 3). Only outgoing webhooks include `payload_url` as a JSON string and `interface_type` (Zulip 1, Slack 2). Discard credentials in the response; use `user_id` (30+) to locate the bot. Recheck the directory on ambiguous failures. |
| `webhook-queue.json`, `webhook-events.json` | `POST register`, `DELETE events`, `PATCH bots/{id}` | Fetch `realm_bot` only for an open editor and promptly release the snapshot queue. Match one service by bot ID. Reduce live service updates to ID invalidations. Keep verification tokens and URLs transient. Send JSON `service_payload_url` and numeric `service_interface` together before level 524, then only changed fields. |
| `user-groups.json`, `group-events.json` | `user_groups`, `events` | Expand nested membership without duplicates, invalidate on group changes and resolve group mentions by ID. |
| `group-created.json`, `group-settings-queue.json`, `group-settings-events.json` | `POST user_groups/create`, `POST register`, `events` | Use the returned group ID. Derive creation and management actions from organization and group permissions. |
| `group-rules.json` | `server_supported_permission_settings` in `POST register` | Offer supported roles, groups and people. Write a single group as its numeric ID and mixed selections as anonymous groups. |
| `user-card.json`, `profile-fields.json`, `user-channels.json` | `users/{id}`, `users/{email}`, `realm/profile_fields`, `users/{id}/channels` | Show only delivery email, resolve custom fields and intersect channel IDs with visible active channels. |
| `user-empty-profile.json`, `profile-fields.json` | `users/{id}`, `PATCH users/{id}` | A null `profile_data` has no values. Administrators may also set fields marked `editable_by_user: false`. Send sparse `profile_data` entries with user ID arrays and null for removals, even for removal-only edits. Reload on `custom_profile_fields` and `realm_user` events; prevent overwriting concurrent edits. |
| `avatar.json`, `preferences-queue.json`, `preferences-events.json` | `POST`, `DELETE users/me/avatar`, `POST register`, `events` | Respect size and organization limits. Preview the crop before uploading the `file` part. Fetch avatar URLs without account credentials. |
| `bot-avatar.json` | `PATCH bots/{id}`, `GET users` | Upload one `file` part containing the previewed PNG under `max_avatar_file_size_mib`. Check the active bot and owner or administrator before saving. Reload `avatar_url` from the directory. |
| `subscriptions.json` | `users/me/subscriptions` | Channels can be public or private. |
| `channel-folders.json`, `channel-folder-events.json`, `folder-created.json` | `channel_folders`, `POST register`, `events`, `POST channel_folders/create` | Sort by server order, preserve archived IDs on reorder and map nullable `folder_id` from each subscription. |
| `preferences-queue.json`, `preferences-events.json` | `POST register`, `events`, `PATCH settings` | Sync Inbox and sidebar grouping independently. Show notification options based on account and realm settings, use server sound choices and apply live changes over pending writes. |
| `preferences-queue.json`, `preferences-events.json` | `user_settings`, `PATCH settings` | Send a profile time zone as a plain IANA identifier. The profile zone is independent of the device zone used for messages and scheduling. Use the account’s 24-hour preference when present and the system clock format otherwise. |
| `preferences-queue.json`, `preferences-events.json` | `web_channel_default_view`, `users/me/{stream_id}/topics`, `messages` | Respect feature levels for top topic (1), feed (2), topics (3), and top unread (4). Resolve top unread by topic order across pages of channel-scoped `is:unread` results. Keep explicit Topics and Channel feed actions independent. |
| `preferences-queue.json`, `preferences-events.json` | `web_mark_read_on_scroll_policy`, `messages/flags` | Store the mobile policy independently of the web policy. Never automatically read messages before restoring device settings. Conversations-only excludes channel and combined feeds. Explicit reads work under every policy. |
| `preferences-queue.json`, `preferences-events.json` | `email_address_visibility`, `realm_user/update` | From level 163, sort by increasing access (4, 3, 5, 2, 1), confirm expansions, and invalidate pending confirmations if the server changes the audience. A null `delivery_email` hides the address even during profile loading. Never substitute `email`. |
| `profile.json`, `account-queue.json`, `account-events.json` | `GET users/me`, `PATCH settings`, `realm`, `realm_user` | Show server version and feature level. Verify name changes with a fresh self profile. Only request email confirmation; keep the verified address. Respect server and organization locks. Offer password changes for email authentication and submit both password fields together without persisting either. |
| `preferences-queue.json`, `preferences-events.json` | `web_home_view`, `web_escape_navigates_to_home_view` | Use `default_view` and `escape_navigates_to_default_view` before level 219 and `recent_topics` for Recent before 454. Never redirect on a live preference change, reconnect or late registration after interaction. |
| `streams.json`, `stream-info.json` | `streams`, `streams/70` | Discover public and web-public channels, exclude archived entries, verify a name before changing membership. |
| `default-channels.json`, `default-channel-events.json` | `GET streams`, `POST/DELETE default_streams`, `events` | Request `include_default=true` and `include_web_public=true`. Require explicit `is_default` flags on eligible channels. Change one `stream_id` per request; reload after `default_streams` events, role changes and reconnects. |
| `subscribers.json`, `channel-created.json` | `streams/70/members`, `POST channels/create` | Resolve subscriber IDs and use the newly created channel ID. |
| `channel-email.json` | `streams/70/email_address` | The email gateway address is requested on demand. |
| `messages.json` | `messages`, `POST messages/flags` | Channel, empty-topic, group and one-to-one messages, HTML and mixed read flags. Use `hide_link_previews` for website and embedded video cards at feature level 510. Authenticate only exact same-origin thumbnails of linked uploads, never their redirects. |
| `message-anchor.json` | `GET messages` | Request `anchor=first_unread` or, from feature level 445, `anchor=date` with `anchor_date` at local day start encoded as a UTC instant. Use the computed anchor, include context in both directions and fall back to newest for an anchor past the end. Explicit message targets take priority over device landing preferences. |
| `emoji-queue.json`, `emoji-events.json`, `emoji-individual.json` | `register`, `events` | Replace the catalog on `realm_emoji/update`. Apply `add` and sparse `update_one` events in order (feature level 491). Use active names for selection, immutable IDs for reactions and statuses, and original source URLs for rendered images. Fetch only catalog images without credentials, preferring stills. |
| `emoji.json` | `realm/emoji`, `realm/emoji/{emoji_name}` | Preserve inactive entries. Resolve `realm_can_add_custom_emoji_group` against nested membership, normalize spaces to underscores, and upload the previewed file as `filename`. Recheck the selected ID before a name-based deletion. |
| `widgets.json`, `widget-events.json` | `messages`, `events`, `POST submessage` | Replay unique widget submessages by ID. Initial poll keys are `canned,index`, task keys `index,canned`; later additions use the sender ID in place of `canned`. Votes are signed per voter, strikes toggle exactly once, and only the message sender can rename. Refresh on submessage events. |
| `linked-message.json` | `messages/{id}` | Resolve `/near/` message links and `/with/` topic links by ID to follow moves. Only handle the current origin; include all participants in DM permalinks. |
| `queue.json` | `POST register` | Start long polling with the server cursor and timeout. |
| `subscribed-queue.json` | `POST register` | Seed mute, pin and color before opening the channel list. |
| `typing-queue.json`, `typing-events.json` | `POST register`, `events` | Read notification permissions and timers, then match typing and editing to the conversation and sender. |
| `availability-queue.json`, `availability-events.json`, `presence.json` | `POST register`, `events`, `POST users/me/presence` | Merge live presence, incremental polling and status changes; age online and idle timestamps against server time. |
| `status-events.json` | `user_status` events | Apply text and emoji independently in queue order. An empty value clears that field; omission and legacy away-only events preserve it. |
| `user-status.json` | `GET users/{id}/status`, `POST users/{id}/status` | Administrators editing another active person (407+) load a fresh status, limit text to 60 Unicode code points and submit changed fields only. An empty `status` object means no status. Merge unrelated live edits, reject conflicting edits and preserve an event that beats the POST response. |
| `events.json` | `events` | A batch of changes followed by a heartbeat. |
| `collection-events.json` | `events` | Refresh saved text and delivery lists after remote changes, deferring while editing. |
| `muted-queue.json`, `muted-events.json` | `POST register`, `events` | Treat each muted-user list as a full replacement; the final event in a batch wins. |
| `report-queue.json`, `moderation-events.json` | `POST register`, `events` | Offer server-defined report reasons only while the organization has a moderation channel. |
| `alert-words.json`, `alert-queue.json`, `alert-events.json` | `users/me/alert_words`, `POST register`, `events` | Replace alert phrases on each snapshot, including an empty list. Highlight only messages flagged `has_alert_word`. |
| `navigation-views.json`, `navigation-events.json` | `navigation_views`, `POST register`, `events` | Merge built-in pin overrides by fragment, preserve escaped web search operands and reconcile after add, update or removal. |
| `expired-queue.json` | `events` (400) | Re-register after the server discards a queue. |
| `message-source.json` | `messages/109?apply_markdown=false` | Raw Markdown for editing and quoting. |
| `edit-history.json` | `messages/109/history` | Ordered snapshots, including a null historical editor. |
| `readers.json` | `messages/109/read_receipts` | Resolve only the IDs returned by Zulip. |
| `rendered.json` | `POST messages/render` | Preview without sending. |
| `upload.json` | `POST user_uploads` | Markdown-safe labels from a multipart upload. |
| `attachments.json` | `attachments` | References and second/millisecond upload dates. |
| `file-access.json` | `user_uploads/{realm_id}/{filename}` | Exchange only an organization upload path. Consume the temporary URL immediately without authentication or persistence. |
| `drafts.json`, `draft-created.json` | `drafts` (GET, POST) | Channel, group and unaddressed drafts; batched create IDs. |
| `snippets.json`, `snippet-created.json` | `saved_snippets` (GET, POST) | Reusable Markdown and newly assigned snippet IDs. |
| `scheduled.json`, `scheduled-created.json` | `scheduled_messages` (GET, POST) | Failed channel sends, group recipients and scheduled IDs. |
| `reminders.json`, `reminder-created.json` | `reminders` (GET, POST) | Reminder IDs are separate from their target message IDs. |
| `topic-deletion.json` | `POST streams/20/delete_topic` | Repeat only on explicit incomplete success. |
| `topic-events.json` | `events` | Last change wins for a case-insensitive topic; policy 0 clears an override. |
| `flag-batch.json` | `POST messages/flags/narrow` | Resume after the last processed ID, not the last changed flag. |

## Behavior to preserve across platforms

1. Connect to the supplied HTTPS origin with the user's email and API key. Authenticate `users/me` before saving anything. Never follow a redirect with credentials. Key each workspace by the origin and verified user ID. On account changes stop foreground activity in the old workspace and isolate drafts, messages, settings and navigation. Restore the most recently selected account, and forget only the selected account on sign-out.
2. Read recent messages in ascending ID order. Show conversations by newest activity, grouping channels by ID and case-insensitive topic and direct messages by sorted participant IDs excluding self (except a self-DM). Never use display names as keys.
3. Keep empty topic names as `""` in transport. Show a localized fallback in the UI. Use `allow_empty_topic_name=true` on both message and topic requests.
4. For earlier history, anchor at the oldest loaded ID and exclude it. Refresh the newest page separately. Don't invent continuity if the pages don't overlap.
5. Mark only unread IDs displayed in a foreground transcript. Never bulk-mark a channel because its topic list was opened.
6. Preserve unsent text by conversation. A successful send clears only the submitted draft. An uncertain delivery must not cause an automatic second POST.
7. Acquire a foreground [event queue](https://zulip.com/api/register-queue) before reconciling the visible snapshot. Advance the cursor through [heartbeats](https://zulip.com/api/get-events), ignore replays, re-register on `BAD_EVENT_QUEUE_ID`, and release the queue on pause or sign-out. Demo sessions never contact a server.

## Demo acceptance path

- Open **Try Demo Workspace**. The first result is `design → Inbox layout`, with two unread replies. Open it and go back; its unread indicator should clear.
- Leave a draft in Inbox layout, open Channel feed and tap a message’s conversation to return to the draft. Mute Type scale and check that its messages and gallery images disappear from the feed. Keep the unfiltered channel page for paging cursors. Combined feed uses `in:home`; refresh on topic visibility changes. Marking unread must not return to a transcript that immediately reads the same message.
- Tap Maya’s name in Inbox layout. Check her team, collaborator, visible subscriptions and sender search. Look up `maya@example.org` under New direct message and start a DM from the card.
- View Maya’s profile picture, then open your own picture in My profile. Choose a rectangular image, adjust its crop, save and reopen the picture. Cancel a reset before confirming it and checking the default is back.
- Under My profile, edit Team, Collaborators and About together. Reopen, clear Team and Collaborators and save; About should remain.
- Mute Maya from her profile. Verify that her replies and previews are hidden and she no longer appears in New direct message. Reveal and re-hide a reply, then unmute her in Account.
- Report Lee’s message in Inbox layout. Choose Other, check that a blank description disables submission, then add context and submit. Dismiss the confirmation to return to the same conversation.
- Check the highlight on “dark mode” in Inbox layout. Under Account → Alert words, add a phrase, check duplicate detection, and remove “dark mode”. Its highlight should disappear.
- Collapse the newest message in Inbox layout, check that Recent hides its body, then reopen the topic and tap Show more to restore the message and reaction.
- In Inbox layout, insert `:northstar:` from Custom emoji. Preview and send it, react with `:shipped:`, then remove the reaction. Select a custom status emoji and reopen Set status.
- Under Account → Custom emoji, check that the active and deactivated versions of `:northstar:` show different images. Add a new image, cancel deactivation once, then confirm and verify it is no longer offered in the picker.
- Open Faster local builds. Tap the mention in the quote for Maya’s profile. Copy the Bash command, reveal Benchmark results, then hide the table again. The duration should be absent from conversation previews and local filters.
- In Welcome to the team, follow #design, Type scale discussion and Maya’s design question. Check that the question is highlighted. Copy a message link, paste into message search and use Open conversation. Follow the backlink in a quote preview and use Back to recover the draft.
- In the first 15 seconds of the demo, `Inbox layout` shows Maya typing and Lee editing. Disable incoming indicators under Account → Privacy, background and resume, and check that both stay hidden.
- Set a status with an emoji under Account. Verify it in the direct message directory, switch off online visibility, then clear the status. Maya should be online and Theo idle.
- In that thread, tap the party reaction twice. Its count should go from one to two and back. Edit your message and verify the original and new text in Edit history. Mark the message unread; the topic should again have an unread indicator.
- Search for `mockups` and submit. Open the match in `Inbox layout` and return to the search results. The Starred shortcut in a fresh demo should show `Weekly planning`.
- Save the `mockups` search as a pinned view, reopen it from Recent, unpin and rename it, then delete it. In Views, check Inbox mockups, reset Scheduled messages to its default and open the Inbox.
- Preview an unsent message, pick a test document, and confirm its link appears after the original text. Reuse it from My uploads, then remove the file and verify that the sheet returns directly to the updated list without a second confirmation.
- In an empty draft open Format text, tap Bold and type between the markers. Check the preview and cancel it. Select a phrase and apply Spoiler, then insert a global time. Check that the time is localized and the spoiler stays closed until tapped.
- Open Type scale and save `type-scale.txt` with the system document picker. Confirm the downloaded text includes `Body: 15 sp`.
- In Type scale open `inter.png`, zoom and pan, reset, navigate to `mono.png` and back, and copy the original upload link. Cancel Save file and close the viewer with Back.
- Check the two inline images in Type scale. Tap each to open the corresponding gallery item. In Coffee spots, hide the website preview, leave and return, then restore it. The original menu link should always be visible.
- In a draft containing text, choose Add call link → Voice call → Insert. Preview the link and return to the unsent draft. Edit your own message and add a video call. Closing the editor discards the edit and leaves the separate draft alone.
- From an empty draft, create a poll, reorder two options, preview, send, vote, inspect voters and withdraw the vote. Add another option and edit the question. Repeat with a to-do list including a description; complete and reopen a task, add a new task, and rename the list. Sending should bring the newest row into view.
- Attach synthetic MP4 and MP3 files to a draft. In Preview, play each, pause and seek. Background the app during playback and check that it stays paused on return. Back returns to the preview without sending. Confirm that a malformed recording still offers Save file.
- Tap the Mobile mention in Android beta. Open Design team, then go back. Message members should preselect Lee, Maya and Theo once each. Check the deactivated list under Account → User groups.
- From Maya’s profile, open User groups. Mobile includes her via Design team. Add her directly, then remove the direct membership; Mobile should still list Design team as the source of membership. Back returns to the profile.
- Create a group with Design team and one individual. Edit its direct members, join and leave, rename, deactivate and reactivate. In Design team, Mobile must not be offered as a subgroup because that would create a cycle.
- Change who can mention Design team. Remove the now-unavailable Organization owners role, select a person plus a group, check the summary, save and reopen. Then select Nobody and verify that Design team disappears from mention suggestions.
- Type `@ma` in a topic and choose Maya. Insert `@_` and choose Design team. In the preview, Maya should have an @ prefix and the team should not. Tapping the names opens their respective cards. Never suggest wildcard mentions in DMs.
- Create a saved snippet, insert it into a thread, and save a server draft. Open that draft from Account and check that it returns to the original destination without sending or overwriting local text.
- Schedule a message for later, edit it and unschedule it. Set a reminder on an existing message, check it under Account and cancel it. Neither should immediately post in the thread.
- Resolve and reopen a topic with an unsent draft. Rename the topic, move one message to another channel and check the remaining history. Delete a demo topic and verify it disappears.
- Collapse Product, search for design, then move design to Community. Create and reorder an empty folder, archive and restore it. Check that Product cannot be archived while it contains engineering.
- Mute a topic, check Recent and the channel topic list, then follow it and search for `is:followed`. Reset it to the channel default.
- Mark unread from the second message in a topic. Check the unread search, mark the whole result read and verify the search is empty.
- Under **Channels → design**, create `Release review`, send a message, and return. The topic should now be first. An empty thread should never create a topic on the server.
- Browse and join `research`, then leave it. Create a private channel, add Maya, verify the subscriber list and remove her. Check that leaving the private channel removes it from discovery.
- Pin and mute a channel. Check the list order and muted label, follow one topic in that channel and verify it reappears in Recent. Check that unedited notification settings still show their defaults.
- In Account → Notifications, change the followed-topic email setting, desktop sound, automatic follow policy and email interval. Reopen each section to check the selections. Intervals outside 1–604800 seconds cannot be saved.
- Rename a channel, change its topic policy, and check that cancelling a wider audience leaves visibility unchanged. Archive and restore it, then check its earlier messages.
- Under **Direct**, start a message with Maya Chen. Check that the existing group message opens with Sam Rivera and Nora Park and replies stay in that group.
- Choose **New group message**. Select Sam and Nora across separate searches and check that Continue opens their existing history. Add Maya from View actions, and verify the resulting conversation starts empty and Back returns to the original draft.
- Change appearance, rotate or open the keyboard mid-draft. The destination and text should survive. Leave the demo from the account button, reopen it and confirm demo changes are gone.

Reference: [Zulip REST API](https://zulip.com/api/), [narrows](https://zulip.com/api/construct-narrow), [send message](https://zulip.com/api/send-message), [read flags](https://zulip.com/api/update-message-flags).
