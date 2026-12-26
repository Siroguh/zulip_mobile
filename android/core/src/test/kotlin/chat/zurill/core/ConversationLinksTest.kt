package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class ConversationLinksTest {
    private val origin = "https://chat.example.org:8443"
    private val me = Person(3, "Alex")
    private fun parse(text: String) = conversationLink(text, origin)

    @Test fun `sharing my profile or another profile includes only the account origin and target id`() {
        for (person in listOf(me, Person(7, "Alex"))) {
            val profile = Profile(person, email = "private@example.org", avatar = "/avatar?token=private")
            val url = requireNotNull(profile.link(origin))
            assertEquals("https://chat.example.org:8443/#user/${person.id}", url)
            assertEquals(url, profile.copy(person = person.copy(name = "Renamed")).link(origin))
            assertEquals(PanelLink.Profile(person.id), workspaceLink(url, origin))
            assertNull(workspaceLink(url, "https://chat.example.org"))
            assertEquals("https://other.example.org/#user/${person.id}", profile.link("https://other.example.org"))
        }
    }

    @Test fun `profile links require a positive id and a bare HTTPS account origin`() {
        val profile = Profile(me)
        for (id in listOf(0L, -1L)) assertNull(Profile(me.copy(id = id)).link(origin))
        for (invalid in listOf("", "http://chat.example.org", "https://user:pass@chat.example.org", "https://chat.example.org:65536",
            "$origin/app", "$origin/?token=private", "$origin/#user/7")) {
            assertNull(profile.link(invalid))
        }
    }

    @Test fun `profile channel settings and group links bind the organization not the target user`() {
        val routes = mapOf(
            "user/7" to PanelLink.Profile(7),
            "channels/42" to PanelLink.ChannelSettings(42, PanelLink.ChannelSettings.Tab.General),
            "channels/42/old.20name/general" to PanelLink.ChannelSettings(42, PanelLink.ChannelSettings.Tab.General),
            "channels/42/old/personal" to PanelLink.ChannelSettings(42, PanelLink.ChannelSettings.Tab.Personal),
            "streams/42/old/subscribers" to PanelLink.ChannelSettings(42, PanelLink.ChannelSettings.Tab.Subscribers),
            "channels/42/R.C3.A9v.2F2/permissions" to PanelLink.ChannelSettings(42, PanelLink.ChannelSettings.Tab.Permissions),
            "groups/32" to PanelLink.Group(32, false),
            "groups/32/old%20name/general" to PanelLink.Group(32, false),
            "groups/32/team/members" to PanelLink.Group(32, false),
            "groups/32/team/permissions" to PanelLink.Group(32, true),
        )
        for ((hash, target) in routes) {
            val link = ExternalConversation.parse("$origin/app/#$hash")!!
            assertEquals(target, link.panel)
            assertTrue(link.matches(WorkspaceId(origin, 1)))
            assertTrue(link.matches(WorkspaceId(origin, 2)))
            assertFalse(link.matches(WorkspaceId("https://chat.example.org", 1)))
            assertFalse(link.matches(WorkspaceId("https://other.example.org:8443", 1)))
            for (base in listOf("", "/", "/app/", "$origin/")) assertEquals(target, workspaceLink("$base#$hash", origin))
            assertNull(parse("#$hash"))
        }
        assertEquals(PanelLink.Profile(7), workspaceLink("https://CHAT.example.org:443/#user/7", "https://chat.example.org"))
    }

    @Test fun `settings invitation and help overlays retain their exact section and workspace`() {
        val routes = mapOf<String, PanelLink>(
            "settings" to LinkedDialog.Personal, "settings/profile" to SettingsLink.Profile,
            "settings/account-and-privacy" to LinkedDialog.AccountPrivacy, "settings/notifications" to LinkedDialog.Notifications,
            "settings/preferences" to LinkedDialog.Preferences, "settings/display-settings" to LinkedDialog.Preferences,
            "settings/topics" to SettingsLink.Topics, "settings/alert-words" to SettingsLink.AlertWords,
            "settings/uploaded-files" to SettingsLink.Uploads, "settings/muted-users" to SettingsLink.MutedUsers,
            "settings/bots" to DirectoryLink.MyBots, "settings/your-bots" to DirectoryLink.MyBots,
            "organization" to OrganizationLink.Settings, "organization/organization-profile" to OrganizationLink.Profile,
            "organization/organization-permissions" to OrganizationLink.Permissions,
            "organization/auth-methods" to OrganizationLink.Authentication, "organization/data-exports-admin" to OrganizationLink.Exports,
            "organization/organization-level-user-defaults" to OrganizationLink.Defaults,
            "organization/linkifier-settings" to OrganizationLink.Linkifiers, "organization/playground-settings" to OrganizationLink.Playgrounds,
            "organization/profile-field-settings" to OrganizationLink.Fields, "organization/emoji-settings" to SettingsLink.Emoji,
            "organization/channel-folders" to SettingsLink.Folders, "organization/default-channels-list" to SettingsLink.DefaultChannels,
            "organization/user-list-admin" to DirectoryLink.Active, "organization/users/active" to DirectoryLink.Active,
            "organization/users/imported" to DirectoryLink.Imported, "organization/users/deactivated" to DirectoryLink.Deactivated,
            "organization/bots" to DirectoryLink.Bots, "organization/bots/your-bots" to DirectoryLink.MyBots,
            "organization/users/invitations" to SettingsLink.Invitations, "invite" to SettingsLink.Invite,
            "keyboard-shortcuts" to LinkedDialog.Shortcuts, "message-formatting" to LinkedDialog.Formatting,
            "search-operators" to LinkedDialog.Search, "about-zulip" to LinkedDialog.About,
        )
        for ((hash, target) in routes) {
            val link = requireNotNull(ExternalConversation.parse("$origin/app/#$hash"))
            assertEquals(hash, target, link.panel)
            assertTrue(link.matches(WorkspaceId(origin, 1)))
            assertFalse(link.matches(WorkspaceId("https://chat.example.org", 1)))
            assertFalse(link.matches(WorkspaceId("https://other.example.org:8443", 1)))
            for (base in listOf("", "/", "/app", "app/", "$origin/")) assertEquals(hash, target, workspaceLink("$base#$hash", origin))
            assertNull(parse("#$hash"))
        }
        assertEquals(LinkedDialog.Personal, workspaceLink("https://CHAT.example.org:443/#settings", "https://chat.example.org"))
    }

    @Test fun `settings never infer a broader panel from an unknown tab action token or ambiguous base`() {
        for (hash in listOf("Settings", "settings/", "settings//profile", "settings/%70rofile", "settings/account-and-privacy/api-key",
            "settings/bots/1", "organization/users/unknown", "organization/users/invitations/2/revoke", "organization/bots/invitations",
            "organization/organization-settings?save=true", "invite?email=x", "invite/example", "invite/", "about-zulip/extra",
            "keyboard-shortcuts?x", "search-operators/", "message-formatting%2F")) {
            assertNull(hash, workspaceLink("#$hash", origin))
            assertNull(hash, ExternalConversation.parse("$origin/#$hash"))
        }
        for (base in listOf("https://me@chat.example.org:8443/", "https://chat.example.org:0/", "http://chat.example.org:8443/",
            "//chat.example.org:8443/", "/app/../", "$origin/app/../", "$origin/?next=x", "$origin/join/example/", "$origin/help/")) {
            assertNull(base, ExternalConversation.parse("$base#invite"))
            assertNull(base, workspaceLink("$base#invite", origin))
        }
        assertNull(workspaceLink("https://chat.example.org/#settings", origin))
        assertNull(workspaceLink("https://other.example.org:8443/#organization", origin))
    }

    @Test fun `panel links never guess ids from names partial routes or normalized paths`() {
        for (hash in listOf("user/", "user/0", "user/+3", "user/3-name", "user/3/", "user/%33", "user/9223372036854775808",
            "groups/new", "groups/12x/old", "groups/4//permissions", "groups/4/team/personal", "groups/4/team/members/1", "groups/4/name?next=42",
            "channels/1/name/members", "channels/2/old.0Aname", "channels/20/old/permissions/", "streams/1?next=2", "channels/20/.FF")) {
            assertNull(hash, workspaceLink("#$hash", origin))
            assertNull(hash, ExternalConversation.parse("$origin/#$hash"))
        }
        for (base in listOf("https://me@chat.example.org:8443/", "https://chat.example.org:/", "https://chat.example.org:99999/",
            "http://chat.example.org:8443/", "//chat.example.org:8443/", "///", "/app/../", "$origin/app/../", "$origin/?next=x")) {
            assertNull(base, ExternalConversation.parse("$base#user/1"))
            assertNull(base, workspaceLink("$base#user/1", origin))
        }
        assertNull(workspaceLink("https://elsewhere.example.org:8443/#groups/12", origin))
        assertNull(workspaceLink("https://chat.example.org/#channels/42", origin))
    }

    @Test fun `external links select only the exact organization and included DM accounts`() {
        val link = ExternalConversation.parse("https://CHAT.example.org:8443/app/#narrow/dm/1,3-dm/near/87")!!
        assertEquals(origin, link.origin)
        assertTrue(link.matches(WorkspaceId(origin, 1)))
        assertTrue(link.matches(WorkspaceId(origin, 3)))
        assertFalse(link.matches(WorkspaceId(origin, 2)))
        assertFalse(link.matches(WorkspaceId("https://chat.example.org", 1)))
        assertFalse(link.matches(WorkspaceId("https://elsewhere.example.org:8443", 3)))
        val channel = ExternalConversation.parse("https://chat.example.org:443/#narrow/channel/20-design/topic/Inbox.20layout")!!
        assertEquals(ConversationLink.ChannelLink(20, "Inbox layout"), channel.target)
        assertTrue(channel.matches(WorkspaceId("https://chat.example.org", 100)))
        val self = ExternalConversation.parse("$origin/#narrow/dm/3-dm")!!
        assertTrue(self.matches(WorkspaceId(origin, 3)))
        assertFalse(self.matches(WorkspaceId(origin, 4)))
        assertTrue(ExternalConversation.parse("$origin/#narrow/dm/3-Alex")!!.matches(WorkspaceId(origin, 4)))
        assertNull(ExternalConversation.parse("$origin/#narrow/dm/3,3-dm"))
    }

    @Test fun `external routes never guess a realm from relative or ambiguous addresses`() {
        for (prefix in listOf("", "/", "//elsewhere/", "https:////chat.example.org/", "http://chat.example.org/",
            "https://user@chat.example.org/", "https://chat.example.org:/", "https://chat.example.org:0/",
            "https://chat.example.org:65536/", "https://chat.example.org/other/../", "$origin/?secret=1", "$origin/redirect/")) {
            assertNull(prefix, ExternalConversation.parse("${prefix}#narrow/channel/42"))
        }
        assertNull(ExternalConversation.parse("$origin/#narrow/channel/42/is/unknown"))
        assertNull(ExternalConversation.parse("$origin/#narrow/channel/42/topic/" + "a".repeat(8192)))
    }

    @Test fun `personal view links require exact names and an unambiguous organization`() {
        val views = mapOf("recent" to BuiltInView.Recent, "recent_topics" to BuiltInView.Recent,
            "inbox" to BuiltInView.Inbox, "feed" to BuiltInView.Feed, "all_messages" to BuiltInView.Feed,
            "drafts" to BuiltInView.Drafts, "scheduled" to BuiltInView.Scheduled, "reminders" to BuiltInView.Reminders)
        for ((hash, destination) in views) {
            val link = ExternalConversation.parse("$origin/app/#$hash")!!
            assertEquals(destination, link.view)
            assertNull(link.search)
            assertTrue(link.matches(WorkspaceId(origin, 15)))
            assertFalse(link.matches(WorkspaceId("https://chat.example.org", 15)))
            assertEquals(ConversationLink.View(destination), workspaceLink("#$hash", origin))
            assertNull(parse("#$hash"))
        }
        for (hash in listOf("", "inbox/", "drafts/5", "Inbox", "scheduled?x", "feed/channel/1", "recent.20", "views/1"))
            assertNull(hash, ExternalConversation.parse("$origin/#$hash"))
        assertNull(workspaceLink("https://elsewhere.example.org/#drafts", origin))
        assertNull(ExternalConversation.parse("$origin/?next=x#drafts"))
        assertNull(ExternalConversation.parse("https://me@chat.example.org:8443/#inbox"))
    }

    @Test fun `search links preserve every term without becoming conversation or message links`() {
        val hash = "#narrow/channel/42-design/topic/R.C3.A9v.2E.201.2F2/-has/image/search/caf.C3.A9.21"
        val query = Search("channel:42 topic:\"Rév. 1/2\" -has:image café!")
        assertEquals(query, (workspaceLink(hash, origin) as ConversationLink.Results).query)
        assertEquals(query, ExternalConversation.parse("$origin/$hash")!!.search)
        assertNull(parse(hash))
        assertEquals(Search("channel:42 is:unread"), ExternalConversation.parse("$origin/#narrow/channel/42/is/unread")!!.search)
        assertNull(workspaceLink("https://another.organization/$hash", origin))
        for (route in listOf("channel/42/topic/x/near/7/date/2026-12-01", "channel/42/with/7/is/unread", "dm/1,1-dm/search/x",
            "is/unread/unknown/7", "search/is.3Astarred", "search/.FF", "search/foo.0Abar", "channel/42/has")) {
            assertNull(route, ExternalConversation.parse("$origin/#narrow/$route"))
        }
    }

    @Test fun `web searches retain grouped participants, keywords and a single starting point`() {
        fun parse(hash: String) = ExternalConversation.parse("$origin/#narrow/$hash")
        val web = parse("search/hello/dm-including/1,2-group/-sender/2/date/2026-03-08")!!
        val query = web.search!!
        assertEquals(Search("dm-including:1,2 -sender:2 date:2026-03-08 hello"), query)
        assertTrue(web.matches(WorkspaceId(origin, 3))) // inclusive filter, not an exact DM
        assertEquals(SearchIssue.UnsupportedDate, query.issue(444))
        assertNull(query.issue(445))
        assertFalse(query.canMarkRange)
        assertNull(query.viewFragment(emptyList()))
        assertEquals("narrow/date/2026-03-08/dm-including/1,2-group/-sender/2/search/hello", query.viewFragment(emptyList(), me.id))
        val saved = NavigationView("narrow/dm-including/1,2-group/-sender/2", true)
        assertTrue(saved.available(177))
        assertFalse(saved.available(176))
        assertEquals(saved.fragment, saved.query!!.viewFragment(emptyList()))
        val positioned = parse("channel/42/topic/x/near/7/is/unread")!!.search!!
        assertEquals(Position.Around(7), positioned.initialPosition())
        assertEquals(Search("channel:42 topic:x is:unread").terms, positioned.terms)
        assertTrue(parse("channel/42/topic/x/near/7")!!.target is ConversationLink.Anchored)
        assertFalse(parse("near/7/dm/1,2-dm")!!.matches(WorkspaceId(origin, 3)))
        for (invalid in listOf("near/0", "near/2/near/3", "-date/2026-01-01", "date/2025-02-29", "search/near.3A4/is/unread",
            "dm-including/1,2,2-group", "dm-including/1,,2", "dm-including/1,0-group", "mentions/1,2", "sender/1,2"))
            assertNull(invalid, parse(invalid))
    }

    @Test fun `dynamic shared searches require an unambiguous fallback or no fallback`() {
        for (route in listOf("with/0", "with/1/with/2", "-with/1", "with/1/topic/Only", "with/1/channel/4",
            "with/1/-dm/3-dm", "with/1/dm/1,3-group/channel/4/topic/x", "with/1/dm/3,3-dm", "with/1/channel/4/-topic/x",
            "with/1/channel/4/topic/x/topic/y", "with/1/dm/1,2-dm/dm/1,3-dm")) {
            assertNull(route, ExternalConversation.parse("$origin/#narrow/$route"))
        }
        assertEquals(Search("with:5"), ExternalConversation.parse("$origin/#narrow/with/5")!!.search)
        assertEquals(Search("channel:42 topic:x with:7 -has:image"),
            ExternalConversation.parse("$origin/#narrow/channel/42/topic/x/with/7/-has/image")!!.search)
        assertTrue(workspaceLink("#narrow/channel/42/topic/x/with/7", origin) is ConversationLink.Anchored)
    }

    @Test fun `shared DM searches bind the full participant set independently of private saved views`() {
        val group = Conversation.Direct.of(listOf(Person(1, "A"), Person(2, "B")), me)
        val query = Search("has:attachment", group)
        assertEquals("narrow/dm/1,2/has/attachment", query.viewFragment(emptyList()))
        val fragment = query.viewFragment(emptyList(), me.id)
        assertEquals("narrow/dm/1,2,3-group/has/attachment", fragment)
        val link = ExternalConversation.parse("$origin/#$fragment")!!
        assertEquals(Search("dm:1,2,3 has:attachment"), link.search)
        assertTrue(link.matches(WorkspaceId(origin, 2)))
        assertFalse(link.matches(WorkspaceId(origin, 4)))
        assertFalse(link.matches(WorkspaceId("https://elsewhere", 3)))
    }

    @Test fun `excluded filter suggestions and shared results preserve the documented channel query`() {
        val text = "channel:design -is:resolved -has:ima"
        val completion = Selection(text, text.length).searchCompletion(emptyList(), 530)!!
        val image = completion.options(Workspace(), SearchData(), "", me.id).single()
        assertEquals("-has:image", image.label)
        val search = Search(completion.choose(image).text)
        val hash = search.viewFragment(listOf(Channel(42, "design")), me.id)
        assertEquals("narrow/channel/42/-is/resolved/-has/image", hash)
        assertEquals(Search("channel:42 -is:resolved -has:image"), ExternalConversation.parse("$origin/#$hash")!!.search)
    }

    @Test fun `shared exclusions keep the exact DMs and require a common participant`() {
        fun parse(hash: String) = ExternalConversation.parse("$origin/#narrow/$hash")
        val query = Search("is:dm -dm:1 -dm:2,4")
        val fragment = query.viewFragment(emptyList(), 3)
        assertEquals("narrow/is/dm/-dm/1,3-dm/-dm/2,3,4-group", fragment)
        val link = ExternalConversation.parse("$origin/#$fragment")!!
        assertEquals(Search("is:dm -dm:1,3 -dm:2,3,4"), link.search)
        for (id in 1L..4L) assertEquals(id == 3L, link.matches(WorkspaceId(origin, id)))
        assertEquals(Search("-dm:1,2"), parse("-dm/1,2-dm")!!.search)
        assertNull(parse("-dm/1,2-dm/-dm/3,4-dm"))
        assertNull(parse("dm/1,2-dm/dm/1,3-dm"))
        assertNull(parse("-dm/1,1-dm"))
    }

    @Test fun `composer links replace only the current token and extend channels into topics`() {
        val channel = Channel(42, "Release notes")
        val channels = listOf(channel, Channel(50, "random"))
        val before = "🚀 See #rel"
        val query = Selection("$before, ok?", before.length).channelQuery(channels, null)!!
        assertEquals(listOf(channel), query.channels(channels))
        assertEquals("🚀 See #**Release notes**, ok?", query.complete(channel, level = 525).text)
        val next = query.topics(channel).insert("layout in").channelQuery(channels, null)!!
        assertEquals(channel, next.channel)
        val rows = listOf(Topic("Inbox layout", 10), Topic("Layout", 12))
        val hit = next.matchingTopics(rows.orderedBy(Setting.TopicOrder.Recent), "general chat", 525).single()
        assertEquals("🚀 See #**Release notes>Inbox layout**, ok?", next.complete(channel, hit, 525).text)
        for (text in listOf("#>", "#release notes>", "#**Release notes** >")) {
            val link = Selection(text, text.length).channelQuery(channels, channel)!!
            assertEquals(channel, link.channel)
            assertEquals("#**Release notes>** ", link.complete(channel, Topic("", 99), 346).text)
            assertTrue(link.matchingTopics(listOf(Topic("", 99)), "general chat", 345).isEmpty())
        }
        assertNull(Selection("#>", 2).channelQuery(channels, null))
    }

    @Test fun `channel search and composer link suggestions keep prefix priority without reading the whole directory`() {
        val channels = object : AbstractList<Channel>() {
            override val size = 10000
            override fun get(index: Int): Channel {
                check(index < 150)
                return Channel(index + 1L, if (index < 100) "Other team $index" else "Team $index")
            }
        }
        val link = Selection("#team", 5).channelQuery(channels, null)!!
        val search = Selection("channel:team", 12).searchCompletion(channels, 525)!!
        val options = search.options(Workspace(), SearchData(), "", 1, channels)
        assertEquals((101L..150L).toList(), options.map { it.id })
        assertEquals(link.channels(channels).map { "#${it.name}" }, options.map { it.label })
        assertEquals("channel:\"Team 100\" ", search.choose(options.first()).text)
    }

    @Test fun `composer topic suggestions filter the ranked list until fifty eligible matches`() {
        val channel = Channel(10, "design")
        val query = Selection("#>plan", 6).channelQuery(listOf(channel), channel)!!
        val ranked = object : AbstractList<Topic>() {
            override val size = 10000
            override fun get(index: Int): Topic {
                check(index < 52)
                return Topic(when (index) { 0 -> ""; 1 -> "Design"; else -> "Plan $index" }, 10000L - index)
            }
        }
        assertEquals((2..51).map { "Plan $it" }, query.matchingTopics(ranked, "Planning", 345).map { it.name })
        val items = listOf(Topic("✔ Plan", 6), Topic("Plan B", 3), Topic("Plan A", 5))
        val matches = query.matchingTopics(items.orderedBy(Setting.TopicOrder.ResolvedLast), "", 525)
        assertEquals(listOf("Plan A", "Plan B", "✔ Plan"), matches.map { it.name })
    }

    @Test fun `channel completion ignores URLs and code and avoids accidental message links`() {
        val channel = Channel(20, "design")
        fun query(text: String) = Selection(text, text.length).channelQuery(listOf(channel), channel)
        for (text in listOf("https://example.org/#des", "C#", "# heading", "#**design** ", "#**design>a**",
            "\\#des", "`see #des", "````kotlin\n```\n#des", "#unknown>foo", "#first\nsecond", "Fix #123")) assertNull(text, query(text))
        assertNotNull(Selection("#123", 4).channelQuery(listOf(Channel(21, "123")), null))
        assertNotNull(query("```\n#des\n```\n#des"))
        val link = query("#>")!!
        for (name in listOf("Build@123", "New *design* [v1]", "a`b")) {
            val markdown = link.complete(channel, Topic(name, 999), 525).text
            val href = markdown.substringAfter("](").substringBefore(')')
            assertEquals(ConversationLink.Anchored(999, false, null), parse(href))
            assertEquals(ConversationLink.ChannelLink(20, name), parse(href.substringBefore("/with/")))
        }
    }

    @Test fun `web slugs, escaped topics, general chat, moved topics and message anchors stay distinct`() {
        val topic = Conversation.Thread(Channel(42, "design"), "V2.0 / café 🚀")
        val url = "$origin/${topic.fragment(me)}"
        assertEquals("$origin/#narrow/channel/42-design/topic/V2.2E0.20.2F.20caf.C3.A9.20.F0.9F.9A.80", url)
        assertEquals(ConversationLink.ChannelLink(42, topic.topic), parse(url))
        assertEquals(ConversationLink.ChannelLink(42, ""), parse("/#narrow/stream/42-design/topic/"))
        assertEquals(ConversationLink.ChannelLink(42, null), parse("#narrow/channel/42-design"))
        assertEquals(ConversationLink.ChannelLink(42, null), parse("#topics/channel/42-design"))
        assertEquals(ConversationLink.ChannelLink(42, "A B"), parse("#narrow/channel/42-design/topic/A%20B"))
        assertEquals(ConversationLink.Anchored(91, false, null), parse(topic.fragment(me, 91)))
        assertEquals(ConversationLink.Anchored(91, true, null), parse("$url/near/91"))
    }

    @Test fun `all DM participants copy the same link including themselves`() {
        val other = Person(2, "Sam")
        val group = listOf(me, Person(1, "Lee"), other)
        for (person in group) assertEquals("#narrow/dm/1,2,3-group", Conversation.Direct.of(group, person).fragment(person))
        assertEquals("#narrow/dm/2,3-dm", Conversation.Direct.of(listOf(other), me).fragment(me))
        assertEquals("#narrow/dm/3-dm", Conversation.Direct.of(listOf(me), me).fragment(me))
        assertEquals(ConversationLink.Anchored(11, true, ConversationLink.Direct(setOf(2, 3))), parse("#narrow/pm-with/2,3-dm/near/11"))
    }

    @Test fun `other servers, malformed operands and additional filters never silently open as conversations`() {
        for (prefix in listOf("https://chat.example.org/", "http://chat.example.org:8443/", "//elsewhere.example.org/",
            "https://user@chat.example.org:8443/", "/other/", "/?q=test")) assertNull(parse("${prefix}#narrow/channel/42"))
        for (path in listOf("channel/42/topic/.FF", "channel/42/topic/.00", "channel/42/topic/test/near/-1",
            "channel/42/topic/test/is/starred", "dm/1,,2", "dm/0", "channel/42/sender/1", "channel/42/topic/a/near/3/is/unread")) {
            assertNull(path, parse("#narrow/$path"))
        }
    }
}
