package chat.zurill.core

/** These dialogs use the selected workspace's live preferences and identity. */
enum class LinkedDialog : PanelLink {
    Personal, AccountPrivacy, Preferences, Notifications, Shortcuts, Formatting, Search, About,
}

enum class SettingsLink : PanelLink {
    Profile, AlertWords, Uploads, Topics, MutedUsers, Emoji, Folders, DefaultChannels, Invitations, Invite,
}

enum class DirectoryLink(val filter: UserFilter, val inactive: Boolean = false) : PanelLink {
    Active(UserFilter.Active), Imported(UserFilter.Imported), Deactivated(UserFilter.People, true),
    Bots(UserFilter.Bots), MyBots(UserFilter.MyBots),
}

enum class OrganizationLink : PanelLink {
    Settings, Profile, Permissions, Linkifiers, Playgrounds, Fields, Defaults, Authentication, Exports,
}

// Match complete web/src/hash_util.ts settings sections and web/src/hash_parser.ts overlays.
// In particular, never strip unknown tabs, form parameters or actions from an incoming URL.
internal val settingsLinks: Map<String, PanelLink> = mapOf(
    "settings" to LinkedDialog.Personal,
    "settings/profile" to SettingsLink.Profile,
    "settings/account-and-privacy" to LinkedDialog.AccountPrivacy,
    "settings/preferences" to LinkedDialog.Preferences,
    "settings/display-settings" to LinkedDialog.Preferences,
    "settings/notifications" to LinkedDialog.Notifications,
    "settings/alert-words" to SettingsLink.AlertWords,
    "settings/uploaded-files" to SettingsLink.Uploads,
    "settings/topics" to SettingsLink.Topics,
    "settings/muted-users" to SettingsLink.MutedUsers,
    "settings/your-bots" to DirectoryLink.MyBots,
    "settings/bots" to DirectoryLink.MyBots,
    "settings/bots/your-bots" to DirectoryLink.MyBots,
    "settings/bots/all-bots" to DirectoryLink.Bots,
    "organization" to OrganizationLink.Settings,
    "organization/organization-settings" to OrganizationLink.Settings,
    "organization/organization-profile" to OrganizationLink.Profile,
    "organization/organization-permissions" to OrganizationLink.Permissions,
    "organization/emoji-settings" to SettingsLink.Emoji,
    "organization/linkifier-settings" to OrganizationLink.Linkifiers,
    "organization/playground-settings" to OrganizationLink.Playgrounds,
    "organization/profile-field-settings" to OrganizationLink.Fields,
    "organization/organization-level-user-defaults" to OrganizationLink.Defaults,
    "organization/channel-folders" to SettingsLink.Folders,
    "organization/default-channels-list" to SettingsLink.DefaultChannels,
    "organization/auth-methods" to OrganizationLink.Authentication,
    "organization/data-exports-admin" to OrganizationLink.Exports,
    "organization/users" to DirectoryLink.Active,
    "organization/user-list-admin" to DirectoryLink.Active,
    "organization/users/active" to DirectoryLink.Active,
    "organization/users/imported" to DirectoryLink.Imported,
    "organization/users/deactivated" to DirectoryLink.Deactivated,
    "organization/users/invitations" to SettingsLink.Invitations,
    "organization/bots" to DirectoryLink.Bots,
    "organization/bot-list-admin" to DirectoryLink.Bots,
    "organization/bots/all-bots" to DirectoryLink.Bots,
    "organization/bots/your-bots" to DirectoryLink.MyBots,
    "invite" to SettingsLink.Invite,
    "keyboard-shortcuts" to LinkedDialog.Shortcuts,
    "message-formatting" to LinkedDialog.Formatting,
    "search-operators" to LinkedDialog.Search,
    "about-zulip" to LinkedDialog.About,
)
