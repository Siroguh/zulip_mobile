package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceTest {
    private fun OfflineStorage(size: OfflineSize?, restore: suspend () -> OfflineCopy? = { null }, hasFiles: Boolean = false,
                               save: suspend (OfflineSize?, OfflineCopy?) -> Unit) =
        OfflineStorage(size, restore, MemoryFiles(), hasFiles, save)

    private val channel = Channel(10, "design")
    private val first = Conversation.Thread(channel, "Inbox")
    private val second = Conversation.Thread(channel, "Typography")

    @Test fun `only the authenticated active bot can review storage and a changed key stops the write`() = runTest {
        var actor = Profile(Person(1, "Alex"), UserRole.Owner)
        var values = mapOf("key" to "private value", "empty" to "")
        var reads = 0
        val client = object : ChatClient by Client() {
            override suspend fun myAccount() = actor
            override suspend fun botStorage() = values.also { reads++ }
            override suspend fun writeBotEntry(key: String, value: String?) = error("Unexpected write")
        }
        val account = AccountDetails(client, this)
        val storage = account.botStorage
        fun panel() = requireNotNull(storage.state.value)
        fun open() { account.open(); advanceUntilIdle(); account.openBotStorage(); advanceUntilIdle() }
        open(); assertNull(storage.state.value)
        actor = actor.copy(role = UserRole.Bot, active = false)
        open(); assertNull(storage.state.value); assertEquals(0, reads)
        actor = actor.copy(active = true)
        open(); assertEquals(listOf("empty", "key"), panel().entries!!.keys)
        storage.review(panel(), "empty", "accidental replacement", true)
        storage.review(panel(), "missing", null, false)
        storage.review(panel(), "key", "private value", false)
        assertNull(panel().review)
        storage.review(panel(), "key", "sensitive update", false)
        assertFalse(panel().toString().contains("private value")); assertFalse(panel().toString().contains("sensitive update"))
        values = values + ("key" to "concurrent edit")
        storage.submit(panel()); advanceUntilIdle()
        assertEquals(BotStorageNotice.Changed, panel().notice)
        assertEquals("concurrent edit", panel().entries!!.values["key"])
        storage.review(panel(), "key", null, false)
        actor = actor.copy(person = Person(7, "Someone else"))
        storage.submit(panel()); advanceUntilIdle()
        assertEquals(Problem.Forbidden, panel().problem); assertNull(panel().entries); assertEquals(2, reads)
        account.apply(setOf(Change.Disconnected)); assertNull(storage.state.value)
    }

    @Test fun `bot writes preserve empty strings reconcile lost responses and never replay after dismissal`() = runTest {
        val values = mutableMapOf("existing" to "☀")
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun myAccount() = Profile(me, UserRole.Bot)
            override suspend fun botStorage(): Map<String, String> { delay(10); return values.toMap() }
            override suspend fun writeBotEntry(key: String, value: String?) {
                writes++
                if (key != "unknown") {
                    if (value == null) values.remove(key) else values[key] = value
                }
                throw ChatFailure(Problem.Network)
            }
        }
        val storage = AccountDetails(client, this).botStorage
        fun panel() = requireNotNull(storage.state.value)
        storage.open(client.myAccount()); advanceUntilIdle()
        fun apply(key: String, value: String?, creating: Boolean) {
            storage.review(panel(), key, value, creating)
            val review = panel(); assertNotNull(review.review)
            storage.submit(review); storage.submit(review); advanceUntilIdle()
        }
        apply(" test ", "", true); assertEquals(BotStorageNotice.Saved, panel().notice)
        assertEquals("", values[" test "])
        apply(" test ", "😀", false); assertEquals(16L, panel().entries!!.characters)
        apply(" test ", null, false); assertEquals(BotStorageNotice.Deleted, panel().notice)
        assertEquals(mapOf("existing" to "☀"), values)
        apply("unknown", "lost", true); assertEquals(BotStorageNotice.Unconfirmed, panel().notice)
        storage.review(panel(), "existing", null, false); storage.submit(panel()); runCurrent(); storage.clear(); advanceUntilIdle()
        assertEquals(4, writes); assertNull(storage.state.value)
    }

    @Test fun `only known humans get presence while bots always have just their identity label`() {
        val status = UserStatus("In a meeting", Emoji("calendar", "1f4c6"))
        val state = AvailabilityState(mapOf(2L to Presence.Active, 3L to Presence.Idle), mapOf(2L to status))
        for (id in 2L..4L) {
            assertEquals(UserAvailability(bot = true), state.forUser(id, AccountKind.Bot))
            assertNull(state.forUser(id, null).presence)
            assertFalse(state.forUser(id, null).bot)
        }
        assertEquals(UserAvailability(presence = Presence.Active, status = status), state.forUser(2, AccountKind.Human))
        assertEquals(Presence.Idle, state.forUser(3, AccountKind.Human).presence)
        assertEquals(Presence.Offline, state.forUser(4, AccountKind.Human).presence)
        assertEquals(UserAvailability(bot = true), AvailabilityState().forUser(2, AccountKind.Bot))
        assertNull(AvailabilityState().forUser(2, AccountKind.Human).presence)
    }

    @Test fun `presence batches visible IDs without guest settings and never shares classification between accounts`() = runTest {
        val calls = mutableListOf<Set<Long>>()
        val client = object : ChatClient by Client() {
            override val myKind = AccountKind.Bot
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
                calls += ids
                return listOf(OrganizationUser(Person(2, "Same"), UserRole.Bot, true, botRole = UserRole.Guest),
                    OrganizationUser(Person(3, "Same"), UserRole.Member, true),
                    OrganizationUser(Person(4, "Missing flag"), UserRole.Member, true, botIdentityKnown = false))
            }
        }
        val cache = WorkspaceCache().apply { clear(true) }
        val directory = GuestDirectory(client, this, cache)
        val registration = setOf(Change.Registered, Change.UserPolicy(530))
        directory.apply(registration)
        assertEquals(AccountKind.Bot, directory.authenticatedKind(1))
        assertNull(directory.authenticatedKind(2))
        for (id in 2L..5L) directory.watchPresence(id)
        directory.watchPresence(2)()
        directory.watchPresence(6)()
        assertTrue(directory.state.value.accountKinds.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(setOf(2L, 3L, 4L, 5L)), calls)
        assertEquals(mapOf(2L to AccountKind.Bot, 3L to AccountKind.Human), directory.state.value.accountKinds)
        assertFalse(directory.state.value.indicator)
        assertFalse(directory.state.value.warning)
        val otherCache = WorkspaceCache().apply { clear(true); users = UserIndex(listOf(OrganizationUser(Person(2, "Same"), UserRole.Member, true))) }
        val other = GuestDirectory(Client(), this, otherCache)
        other.apply(registration); other.watchPresence(2); advanceUntilIdle()
        assertEquals(AccountKind.Human, other.state.value.accountKinds[2])
        assertEquals(AccountKind.Bot, directory.state.value.accountKinds[2])
        cache.clear(); directory.apply(setOf(Change.Disconnected)); advanceUntilIdle()
        assertTrue(directory.state.value.accountKinds.isEmpty())
        assertEquals(1, calls.size)
    }

    @Test fun `DM name lookups and picker reads supply bot labels and failures do not imply offline`() = runTest {
        val bot = OrganizationUser(Person(7, "Reports"), UserRole.Bot, true)
        var calls = 0
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(bot)
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
                if (++calls > 1) throw ChatFailure(Problem.Network)
                delay(120)
                return listOf(bot)
            }
        }
        val cache = WorkspaceCache().apply { clear(true) }
        val directory = GuestDirectory(client, this, cache)
        directory.apply(setOf(Change.Registered, Change.Guests(384, emptyMap())))
        val names = async { directory.peopleById(setOf(7)) }
        val dismiss = directory.watchPresence(7)
        assertEquals(listOf(bot.person), names.await())
        advanceUntilIdle(); assertEquals(1, calls)
        assertEquals(AccountKind.Bot, directory.state.value.accountKinds[7])
        directory.apply(setOf(Change.People)); advanceUntilIdle()
        assertNull(AvailabilityState(emptyMap()).forUser(7, directory.state.value.accountKinds[7]).presence)
        dismiss()
        cache.directory.load(client)
        directory.watchPresence(7); advanceUntilIdle()
        assertEquals(AccountKind.Bot, directory.state.value.accountKinds[7])
        assertEquals(2, calls)
    }

    @Test fun `guest lookups batch visible identities without changing DM targets and forget stale roles`() = runTest {
        val source = Client()
        val guest = Person(6, "Lee")
        val member = Person(2, "Maya")
        val chat = Conversation.Direct.of(listOf(guest, member, source.me), source.me)
        val calls = mutableListOf<Set<Long>>()
        var role = UserRole.Guest
        val client = object : ChatClient by source {
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
                calls += ids
                val old = role
                delay(120)
                return listOf(OrganizationUser(member, UserRole.Member, true), OrganizationUser(guest, old, true),
                    OrganizationUser(me, UserRole.Guest, true), OrganizationUser(Person(9, "Other"), UserRole.Guest, true))
            }
        }
        val cache = WorkspaceCache().apply { clear(true) }
        val directory = GuestDirectory(client, this, cache)
        val settings = GuestSetting.entries.associateWith { true }
        val visible = directory.watch(listOf(1, 2))
        directory.apply(setOf(Change.Registered, Change.Guests(215, settings)))
        advanceUntilIdle(); assertTrue(calls.isEmpty())
        directory.apply(setOf(Change.Guests(530, settings)))
        val disposed = directory.watch(listOf(6, 8))
        directory.watch(listOf(9))()
        advanceUntilIdle()
        assertEquals(listOf(setOf(1L, 2L, 6L, 8L)), calls)
        val state = directory.state.value
        assertTrue(state.indicator); assertTrue(state.warning)
        assertEquals(setOf(1L, 6L), state.guests); assertEquals(setOf(8L), state.unknown)
        assertEquals(listOf(guest), state.recipients(chat, 1))
        assertTrue(state.recipients(Conversation.Direct.of(listOf(source.me), source.me), 1).isEmpty())
        assertEquals("Maya, Lee", chat.title); assertEquals("dm:2,6", chat.key)
        disposed(); visible()
        repeat(10) { directory.watch(listOf(6))(); advanceUntilIdle() }
        assertEquals(1, calls.size)
        directory.watch(listOf(6))
        directory.apply(setOf(Change.People))
        advanceTimeBy(100)
        role = UserRole.Member
        directory.apply(setOf(Change.People)); advanceUntilIdle()
        assertTrue(directory.state.value.guests.isEmpty()); assertEquals(setOf(6L), directory.state.value.checked)
        role = UserRole.Guest
        directory.apply(setOf(Change.Guests(530, mapOf(GuestSetting.DirectWarning to true)), Change.People))
        advanceUntilIdle()
        assertFalse(directory.state.value.indicator); assertEquals(listOf(guest), directory.state.value.recipients(chat, 1))
        directory.apply(setOf(Change.Disconnected)); advanceUntilIdle()
        assertEquals(GuestState(), directory.state.value)
    }

    @Test fun `guest labels reuse complete directories on older servers and recover after errors`() = runTest {
        val source = Client()
        var calls = 0
        val client = object : ChatClient by source {
            override suspend fun organizationUsers(): List<OrganizationUser> {
                if (++calls == 1) throw ChatFailure(Problem.Network)
                return listOf(OrganizationUser(Person(2, "Guest"), UserRole.Guest, true), OrganizationUser(Person(3, "Bot"),
                    UserRole.Bot, true, botRole = UserRole.Guest), OrganizationUser(Person(4, "Missing"), UserRole.Unknown, true))
            }
        }
        val cache = WorkspaceCache().apply { clear(true) }
        val directory = GuestDirectory(client, this, cache)
        directory.apply(setOf(Change.Registered, Change.Guests(347, GuestSetting.entries.associateWith { true })))
        directory.watch(listOf(2)); advanceUntilIdle()
        assertFalse(directory.state.value.warning); assertEquals(setOf(2L), directory.state.value.unknown)
        directory.refresh(); advanceUntilIdle()
        directory.watch(listOf(3, 4, 5)); advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(setOf(2L, 3L), directory.state.value.guests)
        assertEquals(setOf(4L, 5L), directory.state.value.unknown)
        cache.users = UserIndex(listOf(OrganizationUser(Person(2, "Member"), UserRole.Member, true)))
        directory.refresh(); advanceUntilIdle()
        assertTrue(directory.state.value.guests.isEmpty()); assertEquals(2, calls)
    }

    @Test fun `scrolling the direct message directory uses roles from the original directory read`() = runTest {
        val source = Client()
        var calls = 0
        val client = object : ChatClient by source {
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> = error("Duplicate user lookup")
            override suspend fun organizationUsers(): List<OrganizationUser> {
                calls++
                return (1L..500).map { OrganizationUser(Person(it, "User $it"), if (it % 2 == 0L) UserRole.Guest else UserRole.Member, true) }
            }
        }
        val cache = WorkspaceCache().apply { clear(true) }
        val directory = GuestDirectory(client, this, cache)
        directory.apply(setOf(Change.Registered, Change.Guests(530, GuestSetting.entries.associateWith { true })))
        val people = cache.directory.load(client)
        for (page in people.chunked(10)) {
            val dispose = directory.watch(page.map { it.id })
            runCurrent()
            assertTrue(page.all { (it.id in directory.state.value.guests) == (it.id % 2 == 0L) })
            dispose()
        }
        assertEquals(1, calls)
        cache.clear(); assertNull(cache.directory.labels)
    }

    @Test fun `summary eligibility needs an existing channel topic and visible AI settings`() {
        val source = Client()
        val settings = PreferenceState(mapOf(Preference.HideAI to Setting.Toggle(false)), featureLevel = 350)
        val rules = TopicRules(summarize = GroupPermission(setOf(1), emptySet()))
        val row = Message(10, source.me, first, 10, "<p>Text</p>", true)
        val workspace = Workspace(screen = Screen.Thread(first), messages = listOf(row), topicRules = rules)
        val target = workspace.summaryTarget(settings)!!
        assertTrue(workspace.hasUnread(target))
        assertNull(workspace.summaryTarget(settings.copy(featureLevel = 349)))
        assertNull(workspace.summaryTarget(settings.copy(values = emptyMap())))
        assertNull(workspace.summaryTarget(settings.copy(values = mapOf(Preference.HideAI to Setting.Toggle(true)))))
        assertNull(workspace.summaryTarget(settings.copy(saving = Preference.HideAI)))
        assertNull(workspace.copy(topicRules = TopicRules()).summaryTarget(settings))
        assertNull(workspace.copy(screen = Screen.Home(Tab.Recent)).summaryTarget(settings))
        assertNull(workspace.copy(screen = Screen.Thread(second)).summaryTarget(settings))
        assertNull(workspace.copy(messages = listOf(row.copy(id = -1))).summaryTarget(settings))
        val empty = first.copy(topic = "")
        assertEquals(empty, workspace.copy(screen = Screen.Thread(empty), messages = listOf(row.copy(conversation = empty)))
            .summaryTarget(settings)?.thread)
    }

    @Test fun `summaries recheck recursive grants and discard stale replies without changing messages or drafts`() = runTest {
        val source = Client()
        source.pageFor = { _, _ -> Page(listOf(Message(10, source.me, first, 1, "<p>Text</p>", false)), true) }
        val grant = GroupPermission(emptySet(), setOf(11))
        val team = UserGroup(11, "Team", "", emptySet(), setOf(12))
        val subgroup = UserGroup(12, "Editors", "", setOf(1), emptySet())
        source.groups = listOf(team, subgroup)
        val calls = mutableListOf<Conversation.Thread>()
        var membershipReads = 0
        val client = object : ChatClient by source {
            override suspend fun permissionGroups(): List<UserGroup> { membershipReads++; return source.groups }
            override suspend fun summarize(thread: Conversation.Thread): MessageBody {
                calls += thread
                delay(50)
                return MessageBody("<p>Summary</p>")
            }
        }
        val store = WorkspaceStore(client, this)
        val live = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Preferences(mapOf(Preference.HideAI to Setting.Toggle(false)), featureLevel = 530),
            Change.Subscriptions(listOf(Subscription(channel))), Change.Topics(TopicRules(summarize = grant))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Edit("Keep this draft"))
        val before = store.state.value
        val target = before.summaryTarget(store.preferences.state.value)!!
        repeat(10) { assertTrue(store.summaries.available(target)) }
        assertEquals(1, membershipReads)
        assertTrue(calls.isEmpty())
        source.groups = listOf(team, subgroup.copy(inactive = true))
        assertEquals(Problem.Forbidden, (runCatching { store.summaries.generate(target) }.exceptionOrNull() as ChatFailure).problem)
        assertEquals(2, membershipReads)
        assertFalse(store.summaries.available(target))
        assertTrue(calls.isEmpty())
        source.groups = listOf(team, subgroup)
        assertEquals("Summary", store.summaries.generate(target).preview)
        assertEquals(before, store.state.value)
        val delayed = async { runCatching { store.summaries.generate(target) } }
        runCurrent()
        source.updates.emit(setOf(Change.Topics(TopicRules())))
        assertEquals(Problem.Forbidden, (delayed.await().exceptionOrNull() as ChatFailure).problem)
        assertFalse(store.summaries.available(target))
        assertEquals(listOf(first, first), calls)
        live.cancel()
    }

    @Test fun `writing survives restart and insertion checks destination visit and latest unsent text`() = runTest {
        val client = Client()
        val connection = WriterConnection("https://writer.example.org", "test")
        var saved: WritingRequest? = null
        var submissions = 0
        var polls = 0
        val service = object : WritingService {
            override suspend fun pair(link: String) = connection
            override suspend fun version(connection: WriterConnection) = "2.6.6"
            override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
                assertEquals(saved?.id, request.id)
                submissions++
            }
            override suspend fun answer(connection: WriterConnection, request: WritingRequest): String? {
                polls++
                return if (polls == 1) null else "Reply"
            }
        }
        fun storage() = WriterStorage(service, connection, saved) { _, request -> saved = request }
        val accounts = Workspaces(this)
        val initial = accounts.open("one", client, writer = storage())
        val other = accounts.open("two", client, writer = WriterStorage(service, connection) { _, _ -> })
        val writer = initial.writer!!
        writer.visible(true)
        writer.compose(first, "Private")
        writer.compose(second, "Another")
        runCurrent()
        assertTrue(saved!!.queued)
        assertEquals("Private", saved!!.instruction)
        assertNull(other.writer!!.state.value.request)
        assertTrue(initial.localDrafts.value.isEmpty())
        writer.visible(false)
        advanceTimeBy(60000)
        assertEquals(1, polls)
        accounts.remove(WorkspaceId("one", client.me.id))
        val store = accounts.open("one", client, writer = storage())
        store.writer!!.visible(true)
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertEquals(1, submissions)
        val answer = saved!!
        assertEquals("Reply", answer.result)
        val previous = store.state.value.visit
        assertFalse(store.insertAnswer(answer, previous))
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Edit("New draft"))
        assertFalse(store.insertAnswer(answer, previous))
        assertTrue(store.insertAnswer(answer, store.state.value.visit))
        assertFalse(store.insertAnswer(answer, store.state.value.visit))
        advanceUntilIdle()
        assertEquals("New draft\n\nReply", store.state.value.draft)
        assertEquals(0, client.sends)
        assertNull(saved)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(1, client.sends)
        accounts.remove(WorkspaceId("one", client.me.id))
        accounts.remove(WorkspaceId("two", client.me.id))
    }

    private inner class Client : ChatClient {
        override val me = Person(1, "Alex")
        override val organization = "Demo"
        override suspend fun pushDevices(): List<PushDevice> = error("Unexpected device lookup")
        override suspend fun testPush(deviceId: Long) = error("Unexpected test notification")
        override suspend fun invitations() = InvitationList(emptyList(), emptyMap())
        override suspend fun inviteOptions(): InviteOptions = throw ChatFailure(Problem.Forbidden)
        override suspend fun createInviteLink(input: NewInvite): String = throw ChatFailure(Problem.Forbidden)
        override suspend fun sendInvitations(input: NewInvite, notifyChoice: Boolean): InviteDelivery = throw ChatFailure(Problem.Forbidden)
        override suspend fun resendInvitation(id: Long) = Unit
        override suspend fun revokeInvitation(key: InviteKey) = Unit
        override suspend fun createCall(options: CallOptions, name: String, voice: Boolean): String {
            delay(100)
            if (fail) throw ChatFailure(Problem.Forbidden)
            return "https://meet.example.org/room"
        }
        var savedViews = emptyList<NavigationView>()
        override suspend fun views() = savedViews
        override suspend fun saveView(before: NavigationView?, after: NavigationView) {
            delay(100)
            if (fail) throw ChatFailure(Problem.Forbidden)
            savedViews = savedViews.filterNot { it.fragment == after.fragment } + after
        }
        override suspend fun removeView(fragment: String) { savedViews = savedViews.filterNot { it.fragment == fragment } }
        var folderItems = listOf(ChannelFolder(1, "A"), ChannelFolder(2, "B", archived = true))
        var admin = false
        var emoji = emptyMap<String, CustomEmoji>()
        var removedEmoji = 0
        override suspend fun customEmoji(): Map<String, CustomEmoji> {
            val snapshot = emoji
            delay(50)
            return snapshot
        }
        override suspend fun currentRole() = if (admin) UserRole.Administrator else UserRole.Member
        override suspend fun uploadEmoji(name: String, file: Upload) {
            if (fail) throw ChatFailure(Problem.Forbidden)
            emoji = emoji + ("7" to CustomEmoji("7", name, "/user_avatars/1/emoji/images/7.png", null, false, me.id))
        }
        override suspend fun deactivateEmoji(name: String) { removedEmoji++ }
        override suspend fun folders() = folderItems
        override suspend fun folderAdmin() = admin
        override suspend fun createFolder(name: String, description: String): Long {
            if (fail) throw ChatFailure(Problem.Forbidden)
            folderItems = folderItems + ChannelFolder(3, name, description)
            return 3L
        }
        override suspend fun updateFolder(before: ChannelFolder, after: ChannelFolder) {
            folderItems = folderItems.map { if (it.id == before.id) after else it }
        }
        override suspend fun orderFolders(ids: List<Long>) {
            folderItems = ids.map(folderItems.associateBy { it.id }::getValue)
        }
        override suspend fun subscriptions() = listOf(Subscription(channel))
        override suspend fun updateOptions(original: Subscription, options: ChannelOptions) = Unit
        override suspend fun channelInfo(id: Long) = ChannelInfo(channel)
        override suspend fun discover() = listOf(ChannelInfo(channel), ChannelInfo(Channel(20, "research")))
        override suspend fun defaultChannels() = emptyList<DefaultChannel>()
        override suspend fun setDefaultChannel(id: Long, selected: Boolean) = Unit
        override suspend fun subscribers(id: Long) = listOf(me)
        override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?, notify: Boolean?) = Unit
        override suspend fun subscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? = error("Unexpected bulk subscription")
        override suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? = error("Unexpected bulk removal")
        override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) = Unit
        override suspend fun channelEmail(id: Long, senderId: Long?) = ChannelEmailAddress.parse("demo.show-sender@example.invalid")
        override suspend fun archivedChannels() = emptyList<ChannelInfo>()
        override suspend fun archive(id: Long, archived: Boolean) = Unit
        var creations = 0
        override suspend fun createChannel(input: NewChannel): Channel {
            creations++
            delay(100)
            if (fail) throw ChatFailure(Problem.Forbidden)
            return Channel(30, input.name, input.private)
        }
        var directory = listOf(me)
        override suspend fun organizationUsers() = directory.map { OrganizationUser(it, UserRole.Member, true) }
        override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, true))
        override suspend fun domains() = emptyList<AllowedDomain>()
        override suspend fun changeJoining(change: JoinChange) = error("Unexpected joining change")
        override suspend fun exportConsents() = emptyList<ExportConsent>()
        override suspend fun exports() = emptyList<OrganizationExport>()
        override suspend fun startExport(type: ExportType) = error("Unexpected export")
        override suspend fun deleteExport(id: Long) = error("Unexpected export deletion")
        override suspend fun downloadExport(target: OrganizationExport, output: java.io.OutputStream, progress: (Long, Long?) -> Unit) = error("Unexpected download")
        override suspend fun linkifiers() = emptyList<Linkifier>()
        override suspend fun changeLinkifiers(change: LinkifierChange, level: Int): Long? = throw ChatFailure(Problem.Forbidden)
        override suspend fun setWelcome(changes: WelcomeSettings) = Unit
        override suspend fun sendWelcomeTest(text: String): Long = throw ChatFailure(Problem.Forbidden)
        override suspend fun welcomeTestBody(id: Long): MessageBody = throw ChatFailure(Problem.Forbidden)
        override suspend fun setOrganizationRetention(value: MessageRetention) = Unit
        override suspend fun setOrganizationLanguage(value: Setting.Language) = error("Unexpected language change")
        override suspend fun setGifRating(policy: GifPolicy, rating: GifRating, level: Int) = error("Unexpected GIF rating change")
        override suspend fun setCallPolicy(before: CallPolicy, next: CallPolicy) = error("Unexpected call policy change")
        override suspend fun setPreviews(before: PreviewSettings, next: PreviewSettings, level: Int) = error("Unexpected preview policy change")
        override suspend fun setMessageSetting(before: MessageSettings, change: MessageSetting, level: Int) = error("Unexpected message policy change")
        override suspend fun setOrganizationProfile(before: OrganizationProfile, next: OrganizationProfile) = error("Unexpected profile change")
        override suspend fun setIdentityRule(rule: IdentityRule, enabled: Boolean, level: Int) = error("Unexpected identity change")
        override suspend fun setDefaultAvatar(value: DefaultAvatar, level: Int) = error("Unexpected default avatar change")
        override suspend fun setOrganizationImage(kind: OrganizationImage, png: ByteArray?) = error("Unexpected image change")
        override suspend fun moderationChannels(level: Int) = error("Unexpected moderation directory lookup")
        override suspend fun setModerationChannel(channel: Channel?, level: Int) = error("Unexpected moderation destination change")
        override suspend fun noticeChannels(level: Int) = error("Unexpected notice directory lookup")
        override suspend fun setAnnouncement(kind: Announcement, next: NoticeChannel?, level: Int) = error("Unexpected announcement")
        override suspend fun setChannelEvents(enabled: Boolean, level: Int) = error("Unexpected channel event change")
        override suspend fun setNotificationPolicy(before: NotificationPolicy, next: NotificationPolicy, level: Int) = error("Unexpected notification policy change")
        override suspend fun setSignInMethods(enabled: Map<String, Boolean>) = error("Unexpected sign-in change")
        override suspend fun setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission) = error("Unexpected permission change")
        override suspend fun setWaitingPeriod(days: Int) = error("Unexpected change to the waiting period")
        override suspend fun setGuestSetting(setting: GuestSetting, enabled: Boolean) = error("Unexpected guest setting change")
        override suspend fun webPublicChannels() = error("Unexpected web access lookup")
        override suspend fun setWebAccess(enabled: Boolean) = error("Unexpected change to public web access")
        override suspend fun customFields(): List<CustomField> = error("Unexpected profile field request")
        override suspend fun changeCustomFields(change: FieldChange, level: Int): Long? = error("Unexpected profile field change")
        override suspend fun changeCodeSettings(change: CodeChange) = error("Unexpected code settings change")
        override suspend fun setOrganizationPrivacy(setting: OrganizationPrivacy, value: Boolean) = Unit
        override suspend fun setUserDefault(key: Preference, value: Setting) = error("Unexpected new user default")
        override suspend fun updateUser(id: Long, change: UserMutation) = Unit
        override suspend fun botKey(id: Long, regenerate: Boolean) = BotKey("demo-only")
        override suspend fun createBot(input: NewBot) = 10L
        override suspend fun createUser(input: NewMember, password: String): Long = error("Unexpected account creation")
        override suspend fun webhook(id: Long): WebhookService = throw ChatFailure(Problem.Forbidden)
        override suspend fun integrations(bot: OrganizationUser): IntegrationCatalog = throw ChatFailure(Problem.Forbidden)
        override suspend fun integrationUrl(id: Long, form: IntegrationForm): String = throw ChatFailure(Problem.Forbidden)
        override suspend fun people() = directory
        var linked: Conversation = second
        override suspend fun messageConversation(id: Long): Conversation {
            withContext(NonCancellable) { delay(100) }
            if (fail) throw ChatFailure(Problem.Network)
            return linked
        }
        var groups = emptyList<UserGroup>()
        override suspend fun groups() = groups
        var groupWrites = 0
        override suspend fun saveGroup(edit: GroupEdit): Long {
            groupWrites++
            delay(100)
            if (fail) throw ChatFailure(Problem.Forbidden)
            groups = groups.map { if (it.id == edit.input.id) edit.input else it }
            return edit.input.id
        }
        var fields = emptyList<ProfileField>()
        override suspend fun myAccount() = Profile(me, UserRole.Member, email = "alex@example.org")
        override suspend fun unlockPersonalKey(username: String?, password: String?) = PersonalKey("synthetic-current")
        override suspend fun regeneratePersonalKey(reviewed: PersonalKey) = PersonalKey("synthetic-next")
        override suspend fun changeName(name: String) = myAccount().copy(person = me.copy(name = name))
        override suspend fun requestEmail(email: String) = Unit
        override suspend fun changePassword(current: String, replacement: String) = Unit
        override suspend fun deactivateSelf() = Unit
        val updatesToProfile = mutableListOf<List<ProfileField>>()
        override suspend fun updateProfile(changes: List<ProfileField>) {
            delay(100)
            if (fail) throw ChatFailure(Problem.Forbidden)
            updatesToProfile.add(changes)
        }
        override suspend fun profile(id: Long): Profile {
            if (id == 2L) withContext(NonCancellable) { delay(300) }
            return Profile(directory.single { it.id == id }, fields = fields)
        }
        override suspend fun profileByEmail(email: String) = profile(me.id)
        var pictures = 0
        override suspend fun setAvatar(png: ByteArray?): String? {
            pictures++
            if (fail) throw ChatFailure(Problem.Forbidden)
            return png?.let { "/user_avatars/1.png" }
        }
        override suspend fun downloadAvatar(url: String, output: java.io.OutputStream) = output.write(1)
        override suspend fun thumbnail(thumbnail: Thumbnail, output: java.io.OutputStream) = output.write(1)
        override suspend fun channelMemberships(id: Long) = listOf(ChannelMembership(ChannelInfo(channel), true))
        override suspend fun isSubscribed(user: Long, channel: Long) = true
        override suspend fun render(text: String) = text
        override suspend fun upload(file: Upload) = Attachment(file.name, "/user_uploads/1/a/b/file")
        override suspend fun files() = UploadSnapshot(emptyList())
        override suspend fun removeFile(id: Long) = Unit
        override suspend fun download(path: String, output: java.io.OutputStream, progress: (Long, Long?) -> Unit) {
            output.write("demo".toByteArray())
            progress(4, 4)
        }
        var savedItems = emptyList<SavedText>()
        override suspend fun saved(kind: CollectionKind) = savedItems.filter { it.kind == kind }
        override suspend fun save(entry: SavedText) = entry.id ?: 1L
        override suspend fun delete(kind: CollectionKind, id: Long) = Unit
        var deliveries = emptyList<Delivery>()
        override suspend fun pending(kind: ScheduleKind) = deliveries.filter { it.kind == kind }
        var scheduled = 0
        override suspend fun schedule(delivery: Delivery): ScheduleReceipt {
            scheduled++
            delay(100)
            if (fail) throw ChatFailure(Problem.Network)
            return ScheduleReceipt(15L)
        }
        override suspend fun unschedule(kind: ScheduleKind, id: Long) = Unit
        override suspend fun move(move: Move) = Unit
        override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) = Unit
        override suspend fun summarize(thread: Conversation.Thread): MessageBody = error("Unexpected summary request")
        override suspend fun deleteTopic(thread: Conversation.Thread) = Unit
        override suspend fun source(id: Long) = "original"
        override suspend fun revisions(id: Long) = emptyList<Revision>()
        override suspend fun readers(id: Long) = emptySet<Long>()
        var reports = 0
        override suspend fun report(id: Long, reason: String, description: String) {
            reports++
            delay(100)
            if (fail) throw ChatFailure(Problem.Network)
        }
        var widget: MessageWidget? = null
        var interactions = 0
        override suspend fun change(id: Long, change: MessageChange) {
            if (change is MessageChange.Interact) {
                interactions++
                delay(100)
                if (fail) throw ChatFailure(Problem.Forbidden)
                widget = widget?.apply(change.action, me.id, me.id)
            }
            if (change == MessageChange.Unread) read.remove(id)
        }
        var channelTopics = listOf(Topic(first.topic, 2))
        var unreadPages = emptyMap<Position, Page>()
        override suspend fun topics(channel: Channel) = channelTopics
        val read = mutableListOf<Long>()
        override suspend fun markRead(ids: List<Long>) {
            delay(100)
            if (fail) throw ChatFailure(Problem.Network)
            read.addAll(ids)
        }
        override suspend fun unstar(scope: StarScope) = Unit
        override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
            if (!read) this.read.removeAll { start == null || it >= start }
        }
        var sends = 0
        var fail = false
        override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID): Long {
            sends++
            delay(100)
            if (fail) throw ChatFailure(Problem.Network)
            return 4L
        }
        var newest = 3L
        val updates = MutableSharedFlow<Set<Change>>()
        override fun changes() = updates
        val indicators = mutableListOf<Pair<TypingTarget, Boolean>>()
        override suspend fun typing(target: TypingTarget, start: Boolean) { indicators.add(target to start) }
        override suspend fun setPrivacy(setting: Privacy, value: Boolean) { if (fail) throw ChatFailure(Problem.Network) }
        override suspend fun setPreference(key: Preference, value: Setting) {
            delay(100)
            if (fail) throw ChatFailure(Problem.Network)
        }
        override suspend fun muteUser(id: Long, mute: Boolean) {
            delay(100)
            if (fail) throw ChatFailure(Problem.Network)
        }
        var alerts = listOf("Design")
        override suspend fun alertWords(): List<String> {
            val before = alerts
            delay(100)
            return before
        }
        override suspend fun changeAlertWord(word: String, add: Boolean): List<String> {
            delay(100)
            if (fail) throw ChatFailure(Problem.Network)
            alerts = if (add) alerts + word else alerts - word
            return alerts
        }
        val polls = mutableListOf<Pair<Long, Boolean>>()
        override suspend fun presence(cursor: Long, input: Boolean): PresencePage {
            polls.add(cursor to input)
            if (fail) throw ChatFailure(Problem.Network)
            return PresencePage(mapOf(2L to LastSeen(980, 1000)), 1000, cursor + 1)
        }
        override suspend fun setStatus(status: UserStatus) { if (fail) throw ChatFailure(Problem.Network) }
        override suspend fun userStatus(id: Long) = UserStatus()
        var fetches = 0
        var pageFor: (suspend (Feed, Position) -> Page)? = null
        override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
            pageFor?.let { return it(feed, position) }
            if (feed == Feed.Results(Search("channel:10 is:unread")) && unreadPages.isNotEmpty()) {
                delay(50)
                return unreadPages.getValue(position)
            }
            val before = (position as? Position.Before)?.id
            fetches++
            if (feed == Feed.Recent) withContext(NonCancellable) { delay(300) }
            val ids = if (before == null) (newest - 1)..newest else 1L..<before
            return Page(ids.map { id -> Message(id, me, first, 0, "hello", id != 2L, widget = widget.takeIf { id == 3L }) }, before != null)
        }
    }

    @Test fun `offline Recent only retains visible text and the latest bounded page with snapshot read flags`() {
        val me = Person(1, "Alex")
        val muted = Person(2, "Sam")
        val message = Message(1, me, first.copy(topic = ""), 900, """<p><a href="/user_uploads/1/file?secret">Notes</a></p>
            <div class="spoiler-block"><div class="spoiler-header"><p>Answer</p></div>
            <div class="spoiler-content">Hidden</div></div><pre><code>one
  two</code></pre>""", true)
        val joined = mapOf(channel.id to Subscription(channel))
        val copy = OfflineCopy.capture(listOf(message, message.copy(id = 2, sender = muted), message.copy(id = 3, collapsed = true),
            message.copy(id = 4, conversation = Conversation.Direct.of(listOf(muted), me)),
            message.copy(id = 5, conversation = first), message.copy(id = 6, conversation = second.copy(channel = Channel(12, "Old")))),
            setOf(2), "General chat", 1000, joined, mapOf(first.key to TopicVisibility.Muted))
        val row = copy.rows.single()
        assertTrue(row.unread)
        assertEquals("#design › General chat", row.title)
        assertEquals("Notes\nAnswer\none\n  two", row.text)
        assertEquals(listOf(Block.Paragraph(listOf(Run("Notes"))), Block.Paragraph(listOf(Run("Answer", italic = true))),
            Block.Code("", "one\n  two")), row.blocks)
        assertFalse(copy.available(999))
        assertTrue(copy.available(87399))
        assertFalse(copy.available(87400))
        val rows = OfflineCopy.capture((1L..100).map { message.copy(id = it, html = "Row") }, emptySet(), null, 1000, joined, emptyMap()).rows
        assertEquals((26L..100).toList(), rows.map { it.id })
        val large = message.copy(html = "x".repeat(70_000))
        val bounded = OfflineCopy.capture(listOf(large, large.copy(id = 2)), emptySet(), null, 1000, joined, emptyMap())
        assertEquals(2L, bounded.rows.single().id)
        assertEquals(70_000, bounded.rows.single().text.length)
    }

    @Test fun `offline layout keeps equations formatting and vote totals without hidden material or voter identities`() {
        val html = localMarkdown("**Heading** \$\$r=\\sqrt{2}\$\$\n- [Example](https://example.org/private)\n" +
            "```spoiler Details\nHidden\n```\n[image](/user_uploads/1/private/image.png)")
        val message = Message(1, Person(1, "Alex"), first, 10, html, true)
        val poll = MessageWidget(WidgetKind.Poll, "Choice", listOf(WidgetItem("canned,1", "Yes", voters = setOf(42L, 7L))))
        val copy = OfflineCopy.capture(listOf(message, message.copy(id = 2, widget = poll)), emptySet(), null, 50,
            mapOf(channel.id to Subscription(channel)), emptyMap())
        val row = copy.rows.first()
        assertTrue(row.summary.first().bold)
        assertNotNull(row.summary.single { it.math != null }.math?.layout)
        assertTrue(row.summary.none { it.image != null || it.href != null })
        assertFalse(row.blocks.toString().contains("private"))
        assertFalse(row.blocks.toString().contains("Hidden"))
        val result = copy.rows.last().widget!!.items.single()
        assertEquals(2, result.votes)
        assertTrue(result.voters.isEmpty())
        assertTrue(copy.rows.last().blocks.isEmpty())
    }

    private suspend fun OfflineHistory.withUpload(message: Message): OfflineCopy {
        apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), Workspace())
        receiver()!!(Page(listOf(message), true))
        return state.first { !it.busy }.copy!!
    }

    private fun OfflineHistory.selectFile(copy: OfflineCopy) {
        val row = copy.rows.single()
        transfers.change(copy, row, row.files.single())
    }

    @Test fun `only explicit visible uploads can be saved and only the identical message can keep them`() = runTest {
        val client = Client()
        val message = Message(10, client.me, first, 100, """<p><a href="https://Demo/user_uploads/1/a/report.txt?key=x">Read</a>
            <a href="/user_uploads/1/a/report.txt#page">Again</a><a href="https://elsewhere.example.org/user_uploads/1/a/other">Other</a></p>
            <div class="spoiler-block"><div class="spoiler-header"><p>Secret</p></div>
            <div class="spoiler-content"><p><a href="/user_uploads/1/a/hidden.txt">Hidden</a></p></div></div>""", true)
        var stored: OfflineCopy? = null
        val disk = OfflineStorage(OfflineSize.Small, restore = { stored }, hasFiles = true) { _, value -> stored = value }
        val history = OfflineHistory(client, this, disk) { 500 }
        val initial = history.withUpload(message)
        val attachment = initial.rows.single().files.single()
        assertEquals("/user_uploads/1/a/report.txt", attachment.path)
        assertTrue(initial.savedFiles.isEmpty())
        assertTrue(OfflineSearch(initial).find("report", false, true).isEmpty())
        history.selectFile(initial)
        history.transfers.state.first { it?.busy != true }
        val saved = stored!!
        val blob = saved.savedFiles.single()
        assertEquals("demo", disk.files.read(blob).decodeToString())
        assertEquals(10L, OfflineSearch(saved).find("REPORT.txt", true, true).single().latest.id)
        val selection = FileSelection(saved)
        for (different in listOf(message.copy(id = 12), message.copy(conversation = second), message.copy(collapsed = true),
            message.copy(html = """<p><a href="/user_uploads/1/b/report.txt">Read</a></p>"""))) {
            val fresh = OfflineCopy.capture(listOf(different), emptySet(), null, 501, mapOf(channel.id to Subscription(channel)), emptyMap())
            assertTrue(selection.restore(fresh).savedFiles.isEmpty())
        }
        assertTrue(selection.restore(initial.copy(savedAt = 500 + OfflineCopy.lifetime)).savedFiles.isEmpty())
        val resumed = OfflineHistory(client, this, disk) { 501 }
        val fresh = resumed.withUpload(message.copy(unread = false))
        assertEquals(listOf(blob), fresh.savedFiles)
        resumed.selectFile(initial)
        assertNull(resumed.transfers.state.value)
        resumed.selectFile(fresh)
        advanceUntilIdle()
        assertTrue(stored!!.savedFiles.isEmpty())
        assertTrue(runCatching { disk.files.read(blob) }.isFailure)
    }

    @Test fun `an offline file download does not block reads and is discarded on revoked access`() = runTest {
        val source = Client()
        var requests = 0
        val client = object : ChatClient by source {
            override suspend fun download(path: String, output: java.io.OutputStream, progress: (Long, Long?) -> Unit) {
                requests++
                withContext(NonCancellable) { delay(100) }
                output.write(1)
            }
        }
        val message = Message(10, client.me, first, 100, """<p><a href="/user_uploads/1/a/image.png">Image</a></p>""", true)
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, _ -> delay(10) }) { 500 }
        val copy = history.withUpload(message)
        history.selectFile(copy)
        history.selectFile(copy)
        runCurrent()
        history.confirmed(MessageUpdate.Flags(setOf(10L), MessageUpdate.Flag.Read, true))
        assertFalse(history.state.value.copy!!.rows.single().unread)
        history.transfers.state.first { it?.busy != true }
        val saved = history.state.value.copy!!
        assertFalse(saved.rows.single().unread)
        assertEquals(1, requests)
        val blob = saved.savedFiles.single()
        history.disconnect(denied = true)
        advanceUntilIdle()
        assertTrue(runCatching { history.files.read(blob) }.isFailure)
        history.selectFile(history.withUpload(message))
        runCurrent()
        history.remove()
        advanceUntilIdle()
        assertEquals(2, requests)
        assertNull(history.state.value.copy)
        assertNull(history.transfers.state.value)
    }

    @Test fun `failed or oversized downloads leave the offline selection and message intact`() = runTest {
        val source = Client()
        var size = OfflineBlob.maxBytes + 1
        val client = object : ChatClient by source {
            override suspend fun download(path: String, output: java.io.OutputStream, progress: (Long, Long?) -> Unit) {
                output.write(ByteArray(size))
            }
        }
        val message = Message(10, client.me, first, 100, """<p><a href="/user_uploads/1/a/test.txt">Test</a></p>""", true)
        var rejected: OfflineBlob? = null
        val disk = OfflineStorage(OfflineSize.Small) { _, copy ->
            copy?.savedFiles?.singleOrNull()?.let { rejected = it; error("disk full") }
        }
        val history = OfflineHistory(client, this, disk) { 500 }
        val initial = history.withUpload(message)
        history.selectFile(initial)
        advanceUntilIdle()
        assertTrue(history.transfers.state.value!!.tooLarge)
        assertNull(rejected)
        size = 10
        history.selectFile(initial)
        history.transfers.state.first { it?.busy != true }
        assertEquals(Problem.Storage, history.transfers.state.value!!.problem)
        assertNotNull(rejected)
        assertTrue(runCatching { disk.files.read(rejected!!) }.isFailure)
        assertSame(initial, history.state.value.copy)
        assertFalse(history.state.value.busy)
    }

    @Test fun `offline storage ignores old requests and clears removed history even when refresh fails`() = runTest {
        val client = Client()
        val writes = mutableListOf<Pair<OfflineSize?, OfflineCopy?>>()
        val history = OfflineHistory(client, this, OfflineStorage(null) { size, copy -> writes.add(size to copy) }) { 500 }
        val registered = setOf(Change.Registered, Change.MutedUsers(emptySet()))
        val state = Workspace(mutesLoaded = true)
        history.apply(registered, state)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        val message = Message(10, client.me, first, 100, "Initial", true)
        history.enable()
        val late = requireNotNull(history.receiver())
        history.apply(setOf(Change.History), state)
        late(Page(listOf(message), true))
        history.receiver()!!(Page(listOf(message.copy(html = "Edited", conversation = second, unread = false)), true))
        val saved = history.state.first { !it.busy }.copy!!
        assertEquals(second.key, saved.rows.single().key)
        assertEquals("Edited", saved.rows.single().text)
        assertFalse(saved.rows.single().unread)
        assertEquals(0, client.fetches)
        assertEquals(listOf(saved), writes.mapNotNull { it.second })
        history.apply(setOf(Change.Disconnected), state)
        assertEquals(saved, history.state.value.copy)
        client.pageFor = { _, _ -> throw ChatFailure(Problem.Network) }
        history.apply(registered, state)
        assertNull(history.state.value.copy)
        advanceUntilIdle()
        assertEquals(Problem.Network, history.state.value.problem)
        assertEquals(OfflineSize.Small to null, writes.last())
        history.apply(setOf(Change.NewMessage), state)
        history.receiver()!!(Page(listOf(message), true))
        history.state.first { !it.busy }
        history.apply(setOf(Change.Disconnected, Change.AccessDenied), state)
        advanceUntilIdle()
        assertNull(history.state.value.copy)
        assertEquals(OfflineSize.Small to null, writes.last())
        history.remove()
        history.apply(registered, state)
        advanceUntilIdle()
        assertEquals(null to null, writes.last())
        assertFalse(history.state.value.enabled)
    }

    @Test fun `live read flags reuse offline rows without renewing the snapshot or fetching Recent`() = runTest {
        val client = Client()
        var now = 500L
        val writes = mutableListOf<OfflineCopy?>()
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, value -> writes.add(value) }) { now }
        val state = Workspace(mutesLoaded = true)
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), state)
        val message = Message(10, client.me, first, 100, "Initial", true)
        history.receiver()!!(Page(listOf(message, message.copy(id = 11), message.copy(id = 12)), true))
        val initial = history.state.first { !it.busy }.copy!!
        writes.clear()
        now += 60
        fun update(vararg flags: MessageUpdate.Flags) = history.apply(setOf(Change.History, Change.MessageUpdates(flags.toList())), state)
        val read = MessageUpdate.Flags(setOf(10L), MessageUpdate.Flag.Read, true)
        val unread = read.copy(enabled = false)
        update(read.copy(ids = setOf(99L)), read, unread)
        assertSame(initial, history.state.value.copy)
        history.confirmed(read)
        val confirmed = history.state.value.copy
        update(read)
        assertSame(confirmed, history.state.value.copy)
        assertEquals(listOf(false, true, true), history.state.value.copy!!.rows.map { it.unread })
        update(read.copy(ids = setOf(11L)))
        advanceUntilIdle()
        val saved = writes.single()!!
        assertEquals(initial.savedAt, saved.savedAt)
        assertSame(initial.rows.last(), saved.rows.last())
        assertEquals(listOf(false, false, true), saved.rows.map { it.unread })
        update(read.copy(ids = emptySet(), all = true), unread)
        advanceUntilIdle()
        assertEquals(listOf(true, false, false), writes.last()!!.rows.map { it.unread })
        update(unread)
        advanceUntilIdle()
        assertEquals(2, writes.size)
        assertEquals(0, client.fetches)
        assertNull(history.receiver())
        now += OfflineCopy.lifetime
        update(read)
        assertNotNull(history.receiver())
        history.remove()
        advanceUntilIdle()
        assertNull(writes.last())
    }

    @Test fun `complete arrivals and reads advance the saved window without another Recent request`() = runTest {
        val client = Client()
        val writes = mutableListOf<OfflineCopy>()
        var clock = 500L
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, value -> value?.let(writes::add) }) { clock }
        val state = Workspace(mutesLoaded = true)
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), state)
        val original = Message(10, client.me, first, 100, "Initial", true)
        history.receiver()!!(Page(listOf(original), true))
        val before = history.state.first { !it.busy }.copy!!
        clock += 50
        val dm = Conversation.Direct.of(listOf(Person(3, "Sam")), client.me)
        val read = MessageUpdate.Flags(emptySet(), MessageUpdate.Flag.Read, true, all = true)
        fun arrival(message: Message) = MessageUpdate.New(message)
        fun deliver(vararg updates: MessageUpdate) = history.apply(setOf(Change.NewMessage, Change.History,
            Change.MessageUpdates(updates.toList())), state)
        deliver(arrival(original.copy(html = "Old echo")), read, arrival(original.copy(id = 11, conversation = dm, html = "DM")))
        deliver(arrival(original.copy(id = 12, conversation = second, html = "<p>New <strong>text</strong></p>")))
        history.confirmed(read.copy(all = false, ids = setOf(12)))
        val after = history.state.first { !it.busy }.copy!!
        assertEquals(before.savedAt, after.savedAt)
        assertEquals(listOf("Initial", "DM", "New text"), after.rows.map { it.text })
        assertEquals(listOf(false, true, false), after.rows.map { it.unread })
        assertSame(dm, after.destinations[dm.key])
        assertEquals(second, after.destinations[second.key])
        deliver(arrival(original.copy(id = 12)))
        history.state.first { !it.busy }
        assertEquals(listOf(before, after), writes)
        assertNull(history.receiver())
        assertEquals(0, client.fetches)
    }

    @Test fun `offline revisions recapture only visible text without renewing expiry or refetching Recent`() = runTest {
        val client = Client()
        var clock = 500L
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, _ -> }) { clock }
        val original = Message(10, client.me, first, 100, "Initial", true)
        val rows = listOf(original, original.copy(id = 11), original.copy(id = 12))
        val joined = client.subscriptions()
        val state = Workspace(messages = rows, mutesLoaded = true, subscriptions = joined.associateBy { it.channel.id })
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet()), Change.Subscriptions(joined)), state)
        history.receiver()!!(Page(rows, true))
        val before = history.state.first { !it.busy }.copy!!
        clock += 50
        val move = MessageMoveUpdate(setOf(10L), channel.id, first.topic, channel.id, second.topic, emptyList())
        val edit = MessageUpdate.Edit(10, MessageFlags(original), "<p><strong>Revised</strong></p>", false, move = move)
        val updates = listOf(edit, edit.copy(id = 11, move = null, flags = edit.flags.copy(collapsed = true)),
            MessageUpdate.Delete(setOf(12L)), MessageUpdate.Flags(setOf(10L), MessageUpdate.Flag.Read, true))
            .resolveMoves(state.subscriptions, rows::messageById)
        history.apply(setOf(Change.History, Change.MessageUpdates(updates)), state)
        val after = history.state.first { !it.busy }.copy!!
        assertEquals(before.savedAt, after.savedAt)
        assertEquals("Revised", after.rows.single().text)
        assertFalse(after.rows.single().unread)
        assertEquals(mapOf(second.key to second), after.destinations)
        assertEquals(0, client.fetches)
    }

    @Test fun `live offline copy matches a full capture including hidden rows and text budget`() = runTest {
        val client = Client()
        val joined = Subscription(channel)
        val muted = Person(3, "Muted")
        val state = Workspace(mutesLoaded = true, mutedUsers = setOf(muted.id), subscriptions = mapOf(channel.id to joined))
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, _ -> }) { 500L }
        history.apply(setOf(Change.Registered, Change.MutedUsers(state.mutedUsers), Change.Subscriptions(listOf(joined))), state)
        val message = Message(1, client.me, first, 100, "Text", true)
        val all = (1L..75L).map { message.copy(id = it, conversation = if (it <= 4) second else first) }.toMutableList()
        history.receiver()!!(Page(all.toList(), false))
        history.state.first { !it.busy }
        suspend fun append(vararg rows: Message): OfflineCopy {
            all.addAll(rows)
            history.apply(setOf(Change.NewMessage, Change.MessageUpdates(rows.map { MessageUpdate.New(it) })), state)
            val saved = history.state.first { !it.busy }.copy!!
            assertEquals(OfflineCopy.capture(all, state.mutedUsers, null, 500L, state.subscriptions, emptyMap()), saved)
            return saved
        }
        val saved = append(message.copy(id = 76, sender = muted), message.copy(id = 77, collapsed = true),
            message.copy(id = 78, conversation = first.copy(channel = Channel(100, "Other"))),
            message.copy(id = 79, conversation = Conversation.Direct.of(listOf(muted), client.me)))
        assertEquals(5L, saved.rows.first().id)
        assertEquals(setOf(first.key), saved.destinations.keys)
        val long = message.copy(html = "x".repeat(70_000))
        append(long.copy(id = 80))
        assertEquals(81L, append(long.copy(id = 81)).rows.single().id)
        assertTrue(append(long.copy(id = 82, html = "x".repeat(132_000))).rows.isEmpty())
        assertEquals(0, client.fetches)
    }

    @Test fun `an unknown earlier arrival reconciles and removal cancels a queued offline update`() = runTest {
        val client = Client()
        val writes = mutableListOf<OfflineCopy?>()
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, copy -> writes.add(copy) })
        val state = Workspace(mutesLoaded = true)
        val message = Message(10, client.me, first, 100, "Current", true)
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), state)
        history.receiver()!!(Page(listOf(message), true))
        history.state.first { !it.busy }
        fun deliver(id: Long) = history.apply(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(message.copy(id = id))))), state)
        deliver(9)
        history.state.first { !it.busy }
        assertEquals(1, client.fetches)
        deliver(11)
        assertTrue(history.state.value.busy)
        history.remove()
        advanceUntilIdle()
        assertNull(writes.last())
        assertNull(history.state.value.copy)
        assertFalse(history.state.value.enabled)
    }

    @Test fun `late offline writes cannot reverse visibility changes and mixed history still revalidates`() = runTest {
        val client = Client()
        val state = Workspace(mutesLoaded = true)
        val finish = CompletableDeferred<Unit>()
        var stored: OfflineCopy? = null
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, value ->
            if (value?.rows?.singleOrNull()?.unread == false) withContext(NonCancellable) { finish.await() }
            stored = value
        })
        val message = Message(10, client.me, first, 100, "Initial", true)
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), state)
        val before = history.receiver()!!
        val read = MessageUpdate.Flags(setOf(10L), MessageUpdate.Flag.Read, true)
        val changes = setOf(Change.History, Change.MessageUpdates(listOf(read)))
        history.apply(changes, state)
        before(Page(listOf(message.copy(id = 9)), true))
        history.receiver()!!(Page(listOf(message), true))
        assertEquals(10L, history.state.first { !it.busy }.copy!!.rows.single().id)
        history.apply(changes, state)
        runCurrent()
        assertFalse(history.state.value.copy!!.rows.single().unread)
        history.apply(changes + Change.MutedUsers(setOf(client.me.id)), state.copy(mutedUsers = setOf(client.me.id)))
        assertNull(history.state.value.copy)
        finish.complete(Unit)
        history.receiver()!!(Page(listOf(message), true))
        history.state.first { !it.busy }
        assertTrue(stored!!.rows.isEmpty())
        history.apply(setOf(Change.History, Change.ReadFlags(listOf(read))), state)
        assertNull(history.state.value.copy)
        assertNotNull(history.receiver())
        history.remove()
    }

    @Test fun `offline capture waits for muted users and cannot return after removal during a slow request`() = runTest {
        val client = Client()
        var stored: OfflineCopy? = null
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, value -> stored = value })
        history.apply(setOf(Change.Registered), Workspace())
        advanceUntilIdle()
        assertNull(stored)
        assertEquals(0, client.fetches)
        history.apply(setOf(Change.MutedUsers(emptySet())), Workspace(mutesLoaded = true))
        advanceTimeBy(800)
        assertEquals(1, client.fetches)
        history.remove()
        advanceUntilIdle()
        assertFalse(history.state.value.enabled)
        assertNull(stored)
    }

    @Test fun `offline visibility follows channel and topic changes and uses fresh memberships after a leave`() = runTest {
        val client = Client()
        val joined = Subscription(channel, ChannelOptions(muted = true))
        val api = object : ChatClient by client { override suspend fun subscriptions() = emptyList<Subscription>() }
        val history = OfflineHistory(api, this, null)
        val state = Workspace(mutesLoaded = true, subscriptions = mapOf(channel.id to joined))
        val message = Message(10, Person(2, "Sam"), first, 100, "Initial", true)
        suspend fun refresh(): List<Long> {
            history.receiver()!!(Page(listOf(message, message.copy(id = 11, conversation = second)), true))
            return history.state.first { !it.busy }.copy!!.rows.map { it.id }
        }
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet()), Change.Subscriptions(listOf(joined))), state)
        history.enable()
        assertTrue(refresh().isEmpty())
        val update = listOf(first.setting(TopicVisibility.Followed))
        val followed = state.copy(topicSettings = state.topicSettings.apply(update))
        history.apply(setOf(Change.Visibility(update)), followed)
        assertEquals(listOf(10L), refresh())
        history.mutesChanged(setOf(2L))
        assertNull(history.state.value.copy)
        assertTrue(refresh().isEmpty())
        history.mutesChanged(emptySet())
        assertEquals(listOf(10L), refresh())
        history.apply(setOf(Change.Channels), followed)
        assertTrue(refresh().isEmpty())
    }

    @Test fun `auto following a visible topic keeps the copy but reverting to a muted channel clears it`() = runTest {
        val client = Client()
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, _ -> }) { 500L }
        val quiet = second.copy(channel = Channel(12, "Quiet"))
        val joined = listOf(Subscription(channel), Subscription(quiet.channel, ChannelOptions(muted = true)))
        val unmute = quiet.setting(TopicVisibility.Unmuted)
        var state = Workspace(mutesLoaded = true, subscriptions = joined.associateBy { it.channel.id },
            topicSettings = TopicSettings().apply(listOf(unmute)))
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet()), Change.Subscriptions(joined)), state)
        val original = Message(10, client.me, first, 100, "Initial", true)
        history.receiver()!!(Page(listOf(original, original.copy(id = 11, conversation = quiet)), true))
        val before = history.state.first { !it.busy }.copy!!
        val follow = listOf(first.setting(TopicVisibility.Followed), quiet.setting(TopicVisibility.Followed))
        state = state.copy(topicSettings = state.topicSettings.apply(follow))
        history.apply(setOf(Change.Visibility(follow)), state)
        assertSame(before, history.state.value.copy)
        val arrival = MessageUpdate.New(original.copy(id = 12, unread = false))
        history.apply(setOf(Change.NewMessage, Change.MessageUpdates(listOf(arrival)), Change.Visibility(follow)), state)
        assertEquals(listOf(10L, 11L, 12L), history.state.first { !it.busy }.copy!!.rows.map { it.id })
        assertEquals(0, client.fetches)
        val reset = listOf(quiet.setting(TopicVisibility.Default))
        history.apply(setOf(Change.Visibility(reset)), state.copy(topicSettings = state.topicSettings.apply(reset)))
        assertNull(history.state.value.copy)
        assertNotNull(history.receiver())
        history.remove()
    }

    @Test fun `restart restores the live list filter and offset without an offline copy and only once`() = runTest {
        val client = Client()
        val registration = setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))),
            Change.MutedUsers(emptySet()), Change.Preferences(emptyMap(), featureLevel = 510))
        var saved: FeedPlace? = null
        val store = WorkspaceStore(client, this, feedStorage = FeedStorage(null) { saved = it })
        val firstQueue = store.startRefreshing()
        runCurrent()
        client.updates.emit(registration)
        advanceUntilIdle()
        val filter = RecentFilter(RecentTopics.All, RecentFolder(null), includeDirect = false, unread = true, query = "Inbox")
        store.dispatch(Action.FilterRecent(filter))
        val position = BrowserPosition(0, 27, first.key)
        store.rememberBrowserPosition(store.state.value.visit, position)
        store.rememberPlace(immediate = true)
        runCurrent()
        assertEquals(FeedPlace(ReadingPlace(), FeedView.Recent(filter), position), saved)
        firstQueue.cancelAndJoin()

        val next = WorkspaceStore(client, this, feedStorage = FeedStorage(saved) { saved = it })
        val queue = next.startRefreshing()
        advanceUntilIdle()
        next.rememberPlace(immediate = true)
        assertEquals(RecentFilter(), next.state.value.recentFilter)
        client.updates.emit(registration)
        advanceUntilIdle()
        assertEquals(filter, next.state.value.recentFilter)
        assertEquals(position, next.state.value.browserPosition)
        assertFalse(next.offlineHistory.state.value.enabled)
        next.dispatch(Action.Select(Tab.Direct))
        client.updates.emit(registration)
        advanceUntilIdle()
        assertEquals(Screen.Home(Tab.Direct), next.state.value.screen)
        assertEquals(FeedView.Direct(""), saved?.view)
        queue.cancelAndJoin()
    }

    @Test fun `restart keeps structural scope and uses the scrolled search result instead of near`() = runTest {
        val client = Client().apply { linked = first }
        val search = Search("near:2 is:starred \"two words\"", first)
        val row = Message(77, client.me, first, 1, "sample", true, starred = true)
        val joined = listOf(Subscription(channel))
        val original = Workspace(Screen.Results(search), listOf(row), subscriptions = joined.associateBy { it.channel.id })
        val place = requireNotNull(original.feedPlace(row.id, 43, null))
        val requests = mutableListOf<Pair<Feed, Position>>()
        client.pageFor = { feed, position ->
            if (feed is Feed.Results) requests.add(feed to position)
            Page(listOf(row), oldest = false, newest = false)
        }
        val store = WorkspaceStore(client, this, feedStorage = FeedStorage(place) {})
        val queue = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(joined), Change.MutedUsers(emptySet()),
            Change.Preferences(mapOf(Preference.HomeView to Setting.Home.Inbox), featureLevel = 510)))
        advanceUntilIdle()
        val restored = store.state.value
        assertEquals(listOf(Feed.Results(search) to Position.Around(77)), requests)
        assertEquals(original.screen, restored.screen)
        assertEquals(77L, restored.feedAnchor)
        assertEquals(43, restored.feedOffset)
        assertTrue(restored.more && restored.newer)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        queue.cancelAndJoin()
    }

    @Test fun `resume pauses automatic reads on feeds until this visit is explicitly resumed`() = runTest {
        val client = Client()
        val place = FeedPlace(ReadingPlace(Tab.Channels, channel.id, 3), FeedView.Timeline, BrowserPosition(0, 9, first.key))
        val store = WorkspaceStore(client, this, feedStorage = FeedStorage(place) {})
        val queue = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        val live = store.state.value
        assertEquals(Screen.Timeline(channel), live.screen)
        assertTrue(live.pausedForLink)
        store.dispatch(Action.ResumeReading(live.visit - 1))
        store.dispatch(Action.Seen(listOf(3L)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        store.dispatch(Action.ResumeReading(live.visit))
        store.dispatch(Action.Seen(listOf(3L)))
        advanceUntilIdle()
        assertEquals(listOf(3L), client.read)
        queue.cancelAndJoin()
    }

    @Test fun `missing moved muted inaccessible and incompatible positions cannot reopen a search`() = runTest {
        val client = Client()
        val live = Workspace(subscriptions = mapOf(channel.id to Subscription(channel)), mutesLoaded = true)
        val place = FeedPlace(ReadingPlace(message = 3), FeedView.Results("with:3", false, emptySet()),
            BrowserPosition(0, 12, first.key))
        assertNull(place.resolve(client, live, 270))
        assertEquals(0, client.fetches)
        assertNotNull(place.resolve(client, live, 510))
        assertNull(place.resolve(client, live.copy(subscriptions = emptyMap()), 510))
        assertNull(place.resolve(client, live.copy(mutedUsers = setOf(client.me.id)), 510))
        assertNull(place.copy(at = ReadingPlace(message = 9)).resolve(client, live, 510))
        assertNull(place.copy(position = BrowserPosition(0, 12, second.key)).resolve(client, live, 510))
        val shared = place.copy(view = FeedView.Results("with:3", false, setOf(client.me.id, 4L)))
        val failure = runCatching { shared.resolve(client, live, 510) }.exceptionOrNull()
        assertEquals(Problem.Forbidden, (failure as? ChatFailure)?.problem)
    }

    @Test fun `a missing anchor falls back to the configured home without automatic reads`() = runTest {
        val client = Client()
        val saved = FeedPlace(ReadingPlace(message = 99), FeedView.Results("sample", false, null), BrowserPosition(0, 5, first.key))
        val store = WorkspaceStore(client, this, feedStorage = FeedStorage(saved) {})
        val queue = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.MutedUsers(emptySet()),
            Change.Preferences(mapOf(Preference.HomeView to Setting.Home.Combined), featureLevel = 510)))
        advanceUntilIdle()
        assertEquals(Screen.Timeline(), store.state.value.screen)
        assertTrue(store.state.value.pausedForLink)
        assertNull(store.state.value.feedAnchor)
        queue.cancelAndJoin()
    }

    @Test fun `navigation or revoked access beats a late restart lookup`() = runTest {
        for (denied in listOf(false, true)) {
            val client = Client().apply { linked = first }
            var saved: FeedPlace? = FeedPlace(ReadingPlace(Tab.Channels, channel.id, 3), FeedView.Thread,
                BrowserPosition(0, 26, first.key))
            val store = WorkspaceStore(client, this, feedStorage = FeedStorage(saved) { saved = it })
            val queue = store.startRefreshing()
            runCurrent()
            client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.MutedUsers(emptySet())))
            runCurrent()
            if (denied) client.updates.emit(setOf(Change.Disconnected, Change.AccessDenied))
            else store.dispatch(Action.Select(Tab.Channels))
            advanceUntilIdle()
            if (denied) {
                assertNull(saved)
                assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
            } else assertEquals(Screen.Home(Tab.Channels), store.state.value.screen)
            queue.cancelAndJoin()
        }
    }

    @Test fun `an explicit offline selection wins over the previous online feed`() = runTest {
        val client = Client()
        val joined = listOf(Subscription(channel))
        val copy = OfflineCopy.capture(listOf(Message(3, client.me, first, 1, "Saved", true)), emptySet(), null,
            System.currentTimeMillis() / 1000, joined.associateBy { it.channel.id }, emptyMap())
        val saved = FeedPlace(ReadingPlace(Tab.Direct), FeedView.Direct("Pat"))
        val store = WorkspaceStore(client, this, offlineStorage = OfflineStorage(OfflineSize.Small) { _, _ -> },
            feedStorage = FeedStorage(saved) {})
        val preview = LaunchPreview(copy)
        store.restorePreview(preview)
        preview.show(ReadingPlace(message = 3))
        val queue = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(joined), Change.MutedUsers(emptySet())))
        runCurrent()
        store.offlineHistory.state.first { !it.busy }
        advanceUntilIdle()
        assertEquals(Screen.Thread(first, 3), store.state.value.screen)
        assertTrue(store.state.value.pausedForLink)
        queue.cancelAndJoin()
    }

    @Test fun `launch shows a saved thread then resumes only its verified message without marking it read`() = runTest {
        val client = Client()
        val joined = listOf(Subscription(channel))
        val registration = setOf(Change.Registered, Change.Subscriptions(joined), Change.MutedUsers(emptySet()))
        val now = System.currentTimeMillis() / 1000
        val original = OfflineCopy.capture(listOf(Message(3, client.me, first, 1, "Saved", true)), emptySet(), null,
            now, joined.associateBy { it.channel.id }, emptyMap()).copy(place = ReadingPlace(Tab.Channels, channel.id, 3))
        var stored: OfflineCopy? = original
        val store = WorkspaceStore(client, this, offlineStorage = OfflineStorage(OfflineSize.Small) { _, value -> stored = value })
        val preview = LaunchPreview(original)
        store.restorePreview(preview)
        assertSame(preview, store.preview.value)
        assertEquals(listOf(channel), preview.channels)
        assertEquals("Saved", preview.threads(preview.place.value).single().latest.text)
        assertTrue(store.state.value.messages.isEmpty())
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(registration); runCurrent()
        assertSame(preview, store.preview.value)
        store.offlineHistory.state.first { !it.busy }; advanceUntilIdle()
        assertNull(store.preview.value)
        val live = store.state.value
        assertEquals(Screen.Thread(first, 3), live.screen)
        assertTrue(live.pausedForLink)
        assertTrue(live.messages.last().unread)
        assertEquals("hello", live.messages.last().html)
        val lifetime = stored!!.savedAt
        store.rememberReadingMessage(live.visit, 2); store.rememberPlace(immediate = true); runCurrent()
        assertEquals(ReadingPlace(Tab.Channels, channel.id, 2), stored!!.place)
        assertEquals(lifetime, stored!!.savedAt)
        store.rememberReadingMessage(live.visit, 3)
        store.offlineHistory.remove(); advanceUntilIdle()
        assertNull(stored)
        sync.cancelAndJoin()
    }

    @Test fun `expired moved removed and muted launch anchors never reopen a destination`() {
        val sender = Person(4, "Pat")
        val original = Message(10, sender, first, 1, "Sample", false)
        val joined = mapOf(channel.id to Subscription(channel))
        fun copy(row: Message, muted: Set<Long> = emptySet()) = OfflineCopy.capture(listOf(row), muted, null, 50, joined, emptyMap())
        val preview = LaunchPreview(copy(original).copy(place = ReadingPlace(message = 10)))
        assertNull(preview.resolve(copy(original), 50 + OfflineCopy.lifetime))
        assertNull(preview.resolve(copy(original.copy(conversation = second)), 51))
        assertNull(preview.resolve(copy(original.copy(id = 11)), 51))
        assertNull(preview.resolve(copy(original, setOf(sender.id)), 51))
        assertNull(preview.resolve(copy(original.copy(collapsed = true)), 51))
        preview.show(ReadingPlace(Tab.Channels, channel.id))
        assertEquals(Screen.Topics(channel), preview.resolve(copy(original), 51))
        preview.show(ReadingPlace(Tab.Direct))
        assertEquals(Screen.Home(Tab.Direct), preview.resolve(copy(original), 51))
        preview.show(ReadingPlace())
        assertEquals(Screen.Home(Tab.Recent), preview.resolve(copy(original), 51))
    }

    @Test fun `late foreground refresh cannot replace navigation or resurrect an access denied preview`() = runTest {
        for (denied in listOf(false, true)) {
            val client = Client()
            val joined = listOf(Subscription(channel))
            val copy = OfflineCopy.capture(listOf(Message(3, client.me, first, 1, "Saved", true)), emptySet(), null,
                System.currentTimeMillis() / 1000, joined.associateBy { it.channel.id }, emptyMap())
            var stored: OfflineCopy? = copy
            val store = WorkspaceStore(client, this, offlineStorage = OfflineStorage(OfflineSize.Small) { _, v -> stored = v })
            store.restorePreview(LaunchPreview(copy.copy(place = ReadingPlace(message = 3))))
            val sync = store.startRefreshing(); runCurrent()
            client.updates.emit(setOf(Change.Registered, Change.Subscriptions(joined), Change.MutedUsers(emptySet()))); runCurrent()
            if (denied) client.updates.emit(setOf(Change.Disconnected, Change.AccessDenied))
            else { store.dispatch(Action.Open(second)); store.dispatch(Action.Edit("Draft")) }
            advanceUntilIdle()
            assertNull(store.preview.value)
            if (denied) {
                assertNull(stored)
                assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
            } else {
                assertEquals(Screen.Thread(second), store.state.value.screen)
                assertEquals("Draft", store.state.value.draft)
            }
            sync.cancelAndJoin()
        }
    }

    @Test fun `notification changes refresh the foreground conversation without moving or sending its draft`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("Keep this draft"))
        val before = store.state.value
        client.newest = 4
        store.notificationChanged(); advanceUntilIdle()
        val after = store.state.value
        assertEquals(4L, after.messages.last().id)
        assertEquals(before.visit, after.visit); assertEquals(before.screen, after.screen)
        assertEquals("Keep this draft", after.draft); assertEquals(0, client.sends)
        sync.cancelAndJoin()
        val count = client.fetches
        store.notificationChanged(); advanceUntilIdle()
        assertEquals(count, client.fetches)
    }

    @Test fun `explicit mark unread saves the confirmed flag without invalidating the copy`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this, offlineStorage = OfflineStorage(OfflineSize.Small) { _, _ -> })
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.MutedUsers(emptySet())))
        runCurrent()
        val history = store.offlineHistory
        val saved = history.state.first { !it.busy }.copy!!
        assertFalse(saved.rows.single { it.id == 2L }.unread)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val count = client.fetches
        store.dispatch(Action.ChangeMessage(2, MessageChange.Unread))
        assertSame(saved, history.state.value.copy)
        advanceUntilIdle()
        val current = history.state.first { !it.busy }.copy!!
        assertTrue(current.rows.single { it.id == 2L }.unread)
        assertEquals(count, client.fetches)
        assertEquals(saved.savedAt, current.savedAt)
        sync.cancelAndJoin()
    }

    @Test fun `confirmation during a Recent fetch rejects the older receiver`() = runTest {
        val client = Client()
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, _ -> })
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), Workspace(mutesLoaded = true))
        val late = history.receiver()!!
        val message = Message(10, client.me, first, 100, "Initial", false)
        history.confirmed(MessageUpdate.Flags(setOf(10L), MessageUpdate.Flag.Read, false))
        late(Page(listOf(message), true))
        history.receiver()!!(Page(listOf(message.copy(unread = true)), true))
        assertTrue(history.state.first { !it.busy }.copy!!.rows.single().unread)
    }

    private suspend fun OfflineHistory.seedEarlier(client: Client, chat: Conversation = first): OfflineCopy {
        val joined = Subscription(channel)
        val state = Workspace(mutesLoaded = true, mutedUsers = setOf(42), subscriptions = mapOf(channel.id to joined))
        apply(setOf(Change.Registered, Change.MutedUsers(state.mutedUsers), Change.Subscriptions(listOf(joined))), state)
        receiver()!!(Page((100L..174L).map { id -> Message(id, client.me, if (id == 174L) chat else second,
            id, "Recent", false, collapsed = id == 100L) }, false))
        return this.state.first { !it.busy }.copy!!
    }

    @Test fun `known oldest and complete cached conversations avoid earlier requests but partial windows still fetch`() = runTest {
        val client = Client()
        val cache = WorkspaceCache()
        cache.clear(registered = true)
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, _ -> }, cache)
        val row = Message(174, client.me, first, 10, "Latest", false)
        var saved = history.seedEarlier(client)
        val exact = Workspace(screen = Screen.Thread(first), messages = listOf(row.copy(id = 5), row.copy(id = 10), row))
        cache.remember(exact, cache.revision)
        history.saveOlder(saved, first.key)
        history.older.first { it.loading == null }
        assertEquals(listOf(5L, 10L), history.state.value.copy!!.rows.take(2).map { it.id })
        assertEquals(0, client.fetches)
        assertEquals(listOf(10L), cache.before(first, 174, 1)!!.messages.map { it.id })
        assertFalse(cache.before(first, 174, 1)!!.oldest)
        cache.remember(exact.copy(more = true), cache.revision)
        assertNull(cache.before(first, 174, 3))
        history.apply(setOf(Change.History), Workspace())
        history.receiver()!!(Page(listOf(row), true))
        saved = history.state.first { !it.busy }.copy!!
        assertEquals(OlderEnd.Oldest, history.older.value.boundary)
        history.saveOlder(saved, first.key)
        assertNull(history.older.value.loading)
        assertEquals(0, client.fetches)
        saved = history.seedEarlier(client)
        client.pageFor = { _, _ -> client.fetches++; Page(listOf(row.copy(id = 8)), true) }
        history.saveOlder(saved, first.key)
        history.older.first { it.loading == null }
        assertEquals(1, client.fetches)
        assertEquals(8L, history.state.value.copy!!.rows.first().id)
        cache.clear()
        assertNull(cache.before(first, 174, 1))
    }

    @Test fun `live changes during an earlier write are applied after storage and invalidation wins over a late write`() = runTest {
        val client = Client()
        var stored: OfflineCopy? = null
        var started = CompletableDeferred<Unit>()
        var finish = CompletableDeferred<Unit>()
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, copy ->
            if (copy?.olderCount == 1) {
                started.complete(Unit)
                withContext(NonCancellable) { finish.await() }
            }
            stored = copy
        })
        val row = Message(98, client.me, first, 10, "Earlier", false)
        client.pageFor = { _, _ -> Page(listOf(row), true) }
        history.saveOlder(history.seedEarlier(client), first.key)
        started.await()
        history.confirmed(MessageUpdate.Flags(setOf(98L), MessageUpdate.Flag.Read, false))
        history.apply(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(row.copy(id = 175))))), Workspace())
        finish.complete(Unit)
        history.older.first { it.loading == null }
        val updated = history.state.first { !it.busy }.copy!!
        assertEquals(updated, stored)
        assertTrue(updated.rows.first().unread)
        assertEquals(175L, updated.rows.last().id)
        started = CompletableDeferred()
        finish = CompletableDeferred()
        history.saveOlder(history.seedEarlier(client), first.key)
        started.await()
        history.mutesChanged(setOf(client.me.id))
        assertNull(history.state.value.copy)
        finish.complete(Unit)
        history.receiver()!!(Page(listOf(row), true))
        history.state.first { !it.busy }
        assertTrue(stored!!.rows.isEmpty())
        assertTrue(history.older.value.pages.isEmpty())
    }

    @Test fun `earlier text for one topic uses the raw window boundary and survives reads and live arrivals`() = runTest {
        val client = Client()
        val writes = mutableListOf<OfflineCopy?>()
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, copy -> writes.add(copy) }) { 500L }
        val original = history.seedEarlier(client)
        val reply = Message(96, client.me, first, 99, "Earlier note", true)
        val wait = CompletableDeferred<Unit>()
        var calls = 0
        client.pageFor = { feed, position ->
            assertEquals(Feed.Chat(first), feed)
            assertEquals(Position.Before(100L), position)
            calls++
            wait.await()
            Page(listOf(reply, reply.copy(id = 97, sender = Person(42, "Muted")), reply.copy(id = 98, collapsed = true),
                reply.copy(id = 99, html = "<div class=\"spoiler-block\"><div class=\"spoiler-header\">Hint</div><div class=\"spoiler-content\">Hidden</div></div>"),
                reply.copy(id = 100)), true, newest = false)
        }
        history.saveOlder(original, first.key)
        history.saveOlder(original, first.key)
        runCurrent()
        assertEquals(first.key, history.older.value.loading)
        val read = MessageUpdate.Flags(setOf(96), MessageUpdate.Flag.Read, true)
        history.confirmed(read)
        fun arrival(id: Long) = history.apply(setOf(Change.NewMessage,
            Change.MessageUpdates(listOf(MessageUpdate.New(reply.copy(id = id, html = "New"))))), Workspace())
        arrival(175L)
        assertEquals(175L, history.state.first { !it.busy }.copy!!.rows.last().id)
        wait.complete(Unit)
        assertEquals(OlderEnd.Oldest, history.older.first { it.loading == null }.pages[first.key]?.end)
        val saved = history.state.value.copy!!
        assertEquals(2, saved.olderCount)
        assertEquals(listOf(96L, 99L) + (101L..175L), saved.rows.map { it.id })
        assertEquals("Hint", saved.rows[1].text)
        assertFalse(saved.rows.first().unread)
        assertTrue(OfflineSearch(saved).find("Earlier note", true).isEmpty())
        history.saveOlder(saved, first.key)
        history.confirmed(read.copy(enabled = false))
        arrival(176L)
        val updated = history.state.first { !it.busy }.copy!!
        assertEquals(updated, writes.last())
        assertEquals(saved.savedAt, updated.savedAt)
        assertEquals(96L, OfflineSearch(updated).find("Earlier note", true).single().latest.id)
        assertEquals(listOf(96L, 99L) + (102L..176L), updated.rows.map { it.id })
        assertEquals(1, calls)
        history.apply(setOf(Change.History), Workspace())
        assertNull(history.state.value.copy)
        assertTrue(history.older.value.pages.isEmpty())
        history.remove()
    }

    @Test fun `older group DM pages skip hidden text reject another audience and retry without replacing Recent`() = runTest {
        val client = Client()
        val dm = Conversation.Direct.of(listOf(Person(9, "Pat"), Person(4, "Pat")), client.me)
        val row = Message(99, client.me, dm, 1, "Earlier", false)
        val history = OfflineHistory(client, this, null)
        history.enable()
        val original = history.seedEarlier(client, dm)
        var calls = 0
        client.pageFor = { feed, position ->
            assertSame(dm, (feed as Feed.Chat).conversation)
            assertEquals(Position.Before(if (calls == 0) 100 else 99), position)
            when (++calls) {
                1 -> Page(listOf(row.copy(collapsed = true)), false, newest = false)
                2 -> Page(listOf(row.copy(id = 98, conversation = Conversation.Direct.of(dm.people.take(1), client.me))), true)
                3 -> throw ChatFailure(Problem.Network)
                else -> Page(listOf(row.copy(id = 98)), true, historyLimited = true)
            }
        }
        suspend fun fetch(): OlderState {
            history.saveOlder(original, dm.key)
            return history.older.first { it.loading == null }
        }
        assertEquals(OlderPage(99, 0), fetch().pages[dm.key])
        assertEquals(Problem.Server, fetch().failure?.second)
        assertEquals(Problem.Network, fetch().failure?.second)
        assertSame(original, history.state.value.copy)
        assertEquals(OlderEnd.Restricted, fetch().pages[dm.key]?.end)
        val saved = history.state.value.copy!!
        assertSame(dm, saved.destinations[dm.key])
        assertEquals(98L, saved.rows.first().id)
    }

    @Test fun `earlier messages share one limit and never displace Recent or renew expired copies`() = runTest {
        val client = Client()
        var clock = 500L
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, _ -> }) { clock }
        val original = history.seedEarlier(client)
        val row = Message(99, client.me, first, 10, "Older", false)
        client.pageFor = { _, _ -> Page(listOf(row.copy(html = "x".repeat(130_000))), false) }
        history.saveOlder(original, first.key)
        assertEquals(OlderEnd.Full, history.older.first { it.loading == null }.pages[first.key]?.end)
        assertSame(original, history.state.value.copy)
        client.pageFor = { _, _ -> Page((25L..99L).map { row.copy(id = it, conversation = second) }, false) }
        history.saveOlder(original, second.key)
        history.older.first { it.loading == null }
        val saved = history.state.value.copy!!
        assertEquals(75, saved.olderCount)
        assertEquals(original.rows, saved.rows.drop(75))
        history.saveOlder(saved, second.key)
        assertNull(history.older.value.loading)
        val next = history.seedEarlier(client)
        clock += OfflineCopy.lifetime
        history.saveOlder(next, first.key)
        assertNull(history.older.value.loading)
    }

    @Test fun `older saves retry a failed write and discard responses after disconnect removal or denial`() = runTest {
        val client = Client()
        var stored: OfflineCopy? = null
        var fail = true
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, copy ->
            if (fail && copy?.olderCount == 1) throw ChatFailure(Problem.Storage)
            stored = copy
        })
        val original = history.seedEarlier(client)
        val row = Message(99, client.me, first, 10, "Older", false)
        client.pageFor = { _, _ -> withContext(NonCancellable) { delay(100) }; Page(listOf(row), false) }
        history.saveOlder(original, first.key)
        assertEquals(Problem.Storage, history.older.first { it.loading == null }.failure?.second)
        assertSame(original, stored)
        fail = false
        history.saveOlder(original, first.key)
        history.older.first { it.loading == null }
        assertEquals(1, stored!!.olderCount)
        val saved = history.seedEarlier(client)
        history.saveOlder(saved, first.key); runCurrent()
        history.disconnect(); advanceUntilIdle()
        assertSame(saved, stored)
        assertFalse(history.older.value.connected)
        history.saveOlder(history.seedEarlier(client), first.key); runCurrent()
        history.remove(); advanceUntilIdle()
        assertNull(stored)
        history.enable()
        client.pageFor = { _, _ -> throw ChatFailure(Problem.Forbidden) }
        history.saveOlder(history.seedEarlier(client), first.key); advanceUntilIdle()
        assertNull(stored)
        assertNull(history.state.value.copy)
    }

    @Test fun `refresh rechecks selected IDs once and keeps only current visible text in the original conversation`() = runTest {
        val source = Client()
        val row = Message(90, source.me, first, 99, "Earlier", true)
        val selected = (90L..96L).map { row.copy(id = it) }
        var calls = 0
        val client = object : ChatClient by source {
            override val supportsMessageIds = true
            override suspend fun messagesById(ids: Set<Long>): List<Message> {
                assertEquals((90L..95L).toSet(), ids)
                calls++
                return listOf(row.copy(id = 95, html = "Edited", unread = false), row.copy(id = 94, conversation = second),
                    row.copy(id = 93, sender = Person(42, "Muted")), row.copy(id = 92, collapsed = true), row)
            }
        }
        var stored: OfflineCopy? = null
        var clock = 500L
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small) { _, copy -> stored = copy }) { clock }
        val original = history.seedEarlier(source)
        source.pageFor = { _, _ -> Page(selected, false) }
        history.saveOlder(original, first.key)
        history.older.first { it.loading == null }
        assertEquals(7, stored!!.olderCount)
        clock++
        source.pageFor = { _, _ -> Page((96L..170L).map { row.copy(id = it, html = "Current", collapsed = it == 96L) }, false) }
        history.enable()
        val fresh = history.state.first { !it.busy }.copy!!
        assertEquals(1, calls)
        assertEquals(fresh, stored)
        assertEquals(clock, fresh.savedAt)
        assertEquals(2, fresh.olderCount)
        assertEquals(listOf(90L, 95L) + (97L..170L), fresh.rows.map { it.id })
        assertEquals("Edited", fresh.rows[1].text)
        assertFalse(fresh.rows[1].unread)
        source.pageFor = { _, position ->
            assertEquals(Position.Before(96), position)
            Page(listOf(row.copy(id = 89), row, row.copy(id = 95)), true)
        }
        history.saveOlder(fresh, first.key)
        val page = history.older.first { it.loading == null }.pages.getValue(first.key)
        assertEquals(1, page.added)
        assertEquals(listOf(89L, 90L, 95L), stored!!.rows.take(stored!!.olderCount).map { it.id })
        assertEquals("Edited", stored!!.rows[2].text)
    }

    @Test fun `restart uses only unexpired selection from storage and retries failed checks without exposing old text`() = runTest {
        val source = Client()
        val dm = Conversation.Direct.of(listOf(Person(9, "Pat")), source.me)
        val old = Message(96, source.me, dm, 10, "Old text", false)
        val disk = OfflineCopy.capture(listOf(old), emptySet(), null, 100, emptyMap(), emptyMap()).copy(olderCount = 1)
        var reads = 0
        var calls = 0
        val client = object : ChatClient by source {
            override val supportsMessageIds = true
            override suspend fun messagesById(ids: Set<Long>): List<Message> {
                assertEquals(setOf(96L), ids)
                return when (++calls) {
                    1 -> throw ChatFailure(Problem.Network)
                    2 -> listOf(old.copy(html = "Revised"))
                    else -> throw ChatFailure(Problem.Forbidden)
                }
            }
        }
        var saved: OfflineCopy? = null
        val storage = OfflineStorage(OfflineSize.Small, restore = { reads++; disk }) { _, copy -> saved = copy }
        val history = OfflineHistory(client, this, storage) { 200L }
        history.mutesChanged(setOf(42))
        val partial = history.seedEarlier(source)
        assertTrue(history.older.value.refreshFailed)
        assertEquals(0, partial.olderCount)
        assertEquals(partial, saved)
        assertTrue(OfflineSearch(partial).find("Old text", false).isEmpty())
        history.disconnect()
        val fresh = history.seedEarlier(source)
        assertFalse(history.older.value.refreshFailed)
        assertEquals("Revised", fresh.rows.first().text)
        assertEquals(dm.key, fresh.destinations[dm.key]?.key)
        assertEquals(1, fresh.olderCount)
        assertEquals(1, reads)
        history.apply(setOf(Change.History), Workspace())
        assertNull(history.state.value.copy)
        history.receiver()!!(Page((100L..174L).map { old.copy(id = it) }, false))
        history.state.first { !it.busy }
        assertNull(saved)
        assertEquals(3, calls)
        assertEquals(0, history.seedEarlier(source).olderCount)
        val expired = OfflineHistory(client, this, storage) { 100L + OfflineCopy.lifetime }
        assertEquals(0, expired.seedEarlier(source).olderCount)
        assertEquals(3, calls)
    }

    @Test fun `older servers and complete Recent pages skip rechecking earlier IDs`() = runTest {
        val source = Client()
        val old = Message(99, source.me, first, 10, "Old text", true)
        val disk = OfflineCopy.capture(listOf(old), emptySet(), null, 100, mapOf(channel.id to Subscription(channel)), emptyMap()).copy(olderCount = 1)
        var supported = false
        var reads = 0
        val client = object : ChatClient by source {
            override val supportsMessageIds get() = supported
            override suspend fun messagesById(ids: Set<Long>): List<Message> = throw AssertionError("Unexpected lookup")
        }
        val storage = OfflineStorage(OfflineSize.Small, restore = { reads++; disk }) { _, _ -> }
        val legacy = OfflineHistory(client, this, storage) { 200L }
        assertEquals(0, legacy.seedEarlier(source).olderCount)
        assertEquals(0, reads)
        supported = true
        val history = OfflineHistory(client, this, storage) { 200L }
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), Workspace())
        history.receiver()!!(Page(listOf(old.copy(id = 120)), oldest = true, historyLimited = true))
        assertEquals(0, history.state.first { !it.busy }.copy!!.olderCount)
        assertEquals(OlderEnd.Restricted, history.older.value.boundary)
        assertEquals(0, history.seedEarlier(source).olderCount)
        assertEquals(1, reads)
    }

    @Test fun `a late revalidation cannot restore earlier history after removal or a revoked subscription`() = runTest {
        val source = Client()
        val old = Message(99, source.me, first, 10, "Old text", true)
        val disk = OfflineCopy.capture(listOf(old), emptySet(), null, 100, mapOf(channel.id to Subscription(channel)), emptyMap()).copy(olderCount = 1)
        for (remove in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            var stored: OfflineCopy? = null
            val client = object : ChatClient by source {
                override val supportsMessageIds = true
                override suspend fun messagesById(ids: Set<Long>): List<Message> {
                    started.complete(Unit)
                    withContext(NonCancellable) { finish.await() }
                    return listOf(old)
                }
            }
            val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Small, restore = { disk }) { _, copy -> stored = copy }) { 200 }
            val request = launch { history.seedEarlier(source) }
            started.await()
            request.cancelAndJoin()
            if (remove) history.remove() else {
                history.apply(setOf(Change.Subscriptions(emptyList())), Workspace())
                history.receiver()!!(Page((100L..174L).map { old.copy(id = it) }, false))
            }
            finish.complete(Unit)
            history.state.first { !it.busy }
            advanceUntilIdle()
            if (remove) assertNull(stored) else assertTrue(stored!!.rows.isEmpty())
            assertEquals(stored, history.state.value.copy)
        }
    }

    @Test fun `removing earlier text is local to one conversation and frees space without changing Recent or expiry`() = runTest {
        val source = Client()
        val dm = Conversation.Direct.of(listOf(Person(9, "Pat")), source.me)
        val old = Message(96, source.me, dm, 10, "Private", false)
        var stored: OfflineCopy? = null
        var calls = 0
        source.pageFor = { feed, _ ->
            calls++
            if (feed == Feed.Chat(second)) Page(listOf(old.copy(id = 97, conversation = second, html = "Earlier")), true)
            else Page(listOf(old), true)
        }
        val history = OfflineHistory(source, this, OfflineStorage(OfflineSize.Small) { _, value -> stored = value }) { 200L }
        val recent = history.seedEarlier(source, dm)
        history.saveOlder(recent, dm.key)
        history.older.first { it.loading == null }
        val firstSave = stored!!
        history.saveOlder(firstSave, second.key)
        history.older.first { it.loading == null }
        val both = stored!!
        assertEquals(2, both.olderCount)
        history.removeOlder(firstSave, dm.key)
        assertSame(both, stored)
        history.removeOlder(both, second.key)
        val reduced = history.state.value.copy!!
        assertEquals(firstSave, reduced)
        assertSame(stored, reduced)
        assertEquals(setOf(dm.key), history.older.value.pages.keys)
        assertEquals(2, calls)
        val onlyDM = reduced.copy(rows = reduced.rows.filter { it.key == dm.key }.take(1) + recent.rows.filter { it.key != dm.key })
        assertFalse(dm.key in onlyDM.withoutEarlier(dm.key).destinations)
        history.saveOlder(reduced, second.key)
        history.older.first { it.loading == null }
        assertEquals(3, calls)
        assertEquals(both, stored)
        history.removeOlder(stored!!, dm.key)
        history.removeOlder(stored!!, second.key)
        assertEquals(recent, stored)
    }

    @Test fun `failed earlier removal rolls back then replays read changes and removal cannot outlive the copy`() = runTest {
        val source = Client()
        val row = Message(96, source.me, first, 10, "Earlier", false)
        source.pageFor = { _, _ -> Page(listOf(row), true) }
        val finish = CompletableDeferred<Unit>()
        var stored: OfflineCopy? = null
        var attempts = 0
        val history = OfflineHistory(source, this, OfflineStorage(OfflineSize.Small) { _, value ->
            if (value?.olderCount == 0 && stored?.olderCount == 1) {
                if (++attempts == 1) {
                    finish.await()
                    throw ChatFailure(Problem.Storage)
                }
                withContext(NonCancellable) { delay(100) }
            }
            stored = value
        })
        history.saveOlder(history.seedEarlier(source), first.key)
        history.older.first { it.loading == null }
        val before = stored!!
        history.removeOlder(before, first.key)
        assertEquals(0, history.state.value.copy!!.olderCount)
        assertTrue(history.state.value.busy)
        history.confirmed(MessageUpdate.Flags(setOf(96), MessageUpdate.Flag.Read, false))
        finish.complete(Unit)
        advanceUntilIdle()
        assertEquals(first.key, history.older.value.removalFailed)
        assertEquals(1, stored!!.olderCount)
        assertTrue(stored!!.rows.first().unread)
        assertEquals(stored, history.state.value.copy)
        history.removeOlder(stored!!, first.key)
        assertEquals(0, history.state.value.copy!!.olderCount)
        history.remove()
        advanceUntilIdle()
        assertNull(stored)
        assertNull(history.state.value.copy)
        assertFalse(history.state.value.enabled)
    }

    @Test fun `first offline save reuses a live Recent window but manual refresh and invalidation fetch again`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val messages = (1L..75L).map { Message(it, client.me, first, 100, "Row $it", true) }
        var fetches = 0
        client.pageFor = { feed, _ ->
            assertEquals(Feed.Recent, feed)
            fetches++
            Page(messages, false)
        }
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()), Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        val count = fetches
        val change = MessageUpdate.Flags(setOf(75), MessageUpdate.Flag.Read, true)
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(change))))
        runCurrent()
        val history = store.offlineHistory
        history.enable()
        val saved = history.state.first { !it.busy }.copy!!
        assertEquals(75, saved.rows.size)
        assertFalse(saved.rows.last().unread)
        assertEquals(count, fetches)
        history.enable()
        history.state.first { !it.busy }
        assertEquals(count + 1, fetches)
        history.remove(); advanceUntilIdle()
        store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
        client.updates.emit(setOf(Change.History)); advanceUntilIdle()
        history.enable()
        history.state.first { !it.busy }
        assertEquals(count + 2, fetches)
        sync.cancelAndJoin()
    }

    @Test fun `explicit offline saves start immediately while automatic refresh can reuse a foreground page`() = runTest {
        val source = Client()
        val limits = mutableListOf<Int>()
        val row = Message(10, source.me, first, 100, "Captured", false)
        val client = object : ChatClient by source {
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                assertEquals(Feed.Recent, feed)
                assertEquals(Position.Latest, position)
                limits += limit
                return Page(listOf(row), oldest = true)
            }
        }
        val history = OfflineHistory(client, this, OfflineStorage(null) { _, _ -> })
        val joined = client.subscriptions()
        val state = Workspace(mutesLoaded = true, subscriptions = joined.associateBy { it.channel.id })
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet()), Change.Subscriptions(joined)), state)
        for (size in listOf(OfflineSize.Small, OfflineSize.Small, OfflineSize.Medium, OfflineSize.Large)) {
            val before = limits.size
            history.enable(size)
            runCurrent()
            assertEquals(before + 1, limits.size)
            assertEquals(size.limit, limits.last())
            assertEquals(10L, history.state.first { !it.busy }.copy!!.rows.single().id)
        }
        history.apply(setOf(Change.History), state)
        advanceTimeBy(500)
        history.receiver()!!(Page(listOf(row.copy(id = 11)), oldest = true))
        assertEquals(11L, history.state.first { !it.busy }.copy!!.rows.single().id)
        assertEquals(listOf(75, 75, 250, 500), limits)
    }

    @Test fun `offline pagination accepts a repeated anchor but retries an incomplete range from newest`() = runTest {
        val client = Client()
        val rows = (1L..300L).map { Message(it, client.me, first, 100, "Row $it", true) }
        val calls = mutableListOf<Position>()
        client.pageFor = { _, position ->
            calls += position
            when (position) {
                Position.Before(226) -> Page(rows.slice(50..224) + rows[225].copy(html = "Stale"), false, newest = false)
                Position.Before(227) -> Page(rows.slice(100..225), false, newest = false)
                Position.Latest -> Page(rows.takeLast(250), false)
                else -> error("unexpected position")
            }
        }
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Medium) { _, _ -> })
        val state = Workspace(mutesLoaded = true)
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), state)
        for (count in listOf(75, 74)) {
            if (count == 74) history.apply(setOf(Change.History), state)
            history.receiver()!!(Page(rows.takeLast(count), false))
            val saved = history.state.first { !it.busy }.copy!!
            assertEquals((51L..300L).toList(), saved.rows.map { it.id })
            assertEquals("Row 226", saved.rows.single { it.id == 226L }.text)
        }
        assertEquals(listOf(Position.Before(226), Position.Before(227), Position.Latest), calls)
    }

    @Test fun `larger offline windows survive short foreground refreshes and shrink before a failed fetch`() = runTest {
        val client = Client()
        val limits = mutableListOf<Int>()
        val messages = (1L..600L).map { Message(it, client.me, first, 100, "Row $it", false) }
        val api = object : ChatClient by client {
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                assertEquals(Feed.Recent, feed)
                limits += limit
                if (position == Position.Before(526)) return Page(messages.dropLast(75).takeLast(limit), oldest = false, newest = false)
                assertEquals(Position.Latest, position)
                if (limit == 75) throw ChatFailure(Problem.Network)
                return Page(messages.takeLast(limit), oldest = false)
            }
        }
        val writes = mutableListOf<Pair<OfflineSize?, OfflineCopy?>>()
        val history = OfflineHistory(api, this, OfflineStorage(OfflineSize.Medium) { size, copy -> writes.add(size to copy) })
        val state = Workspace(mutesLoaded = true)
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), state)
        history.receiver()!!(Page(messages.takeLast(75), oldest = false))
        history.state.first { !it.busy }
        assertEquals((351L..600L).toList(), writes.last().second!!.rows.map { it.id })
        history.enable(OfflineSize.Large)
        history.state.first { !it.busy }
        assertEquals(500, writes.last().second!!.rows.size)
        history.apply(setOf(Change.History), state)
        history.receiver()!!(Page(messages.takeLast(10), oldest = true))
        history.state.first { !it.busy }
        assertEquals(10, writes.last().second!!.rows.size)
        assertEquals(listOf(175, 500), limits)
        history.apply(setOf(Change.NewMessage), state)
        val late = history.receiver()!!
        history.enable(OfflineSize.Small)
        late(Page(messages, oldest = true))
        advanceUntilIdle()
        assertEquals(OfflineSize.Small to null, writes.last())
        assertEquals(OfflineState(OfflineSize.Small, problem = Problem.Network), history.state.value)
        assertEquals(listOf(175, 500, 75), limits)
    }

    @Test fun `turning off offline storage wins over an already committing write`() = runTest {
        val client = Client()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var stored: Pair<OfflineSize?, OfflineCopy?>? = null
        val history = OfflineHistory(client, this, OfflineStorage(OfflineSize.Large) { size, copy ->
            if (copy != null) withContext(NonCancellable) {
                started.complete(Unit)
                finish.await()
            }
            stored = size to copy
        })
        history.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())), Workspace(mutesLoaded = true))
        started.await()
        history.remove()
        finish.complete(Unit)
        advanceUntilIdle()
        assertEquals(null to null, stored)
        assertEquals(OfflineState(null), history.state.value)
    }

    @Test fun `message access respects time limits channel moderators nested groups and current bot ownership`() = runTest {
        val actor = Person(1, "Alex")
        val member = Person(2, "Sam")
        val bot = Person(3, "Build reports")
        var owner = actor.id
        var archived = false
        val permit = GroupPermission(emptySet(), setOf(11L))
        var local = DeleteGroups(own = permit)
        val client = object : ChatClient by Client() {
            override suspend fun channelInfo(id: Long): ChannelInfo {
                if (archived) throw ChatFailure(Problem.Forbidden)
                return ChannelInfo(channel, delete = local)
            }
            override suspend fun groups() = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)),
                UserGroup(12, "Review", "", setOf(actor.id), emptySet()))
            override suspend fun subscriptionUsers(id: Long) = listOf(OrganizationUser(bot, UserRole.Bot, true, owner))
        }
        val policy = MessagePolicy(525, editing = true, editLimit = 60, deleteLimit = 120)
        val message = Message(10, actor, first, policy.now(), "", false)
        assertTrue(policy.editable(message, actor.id, message.timestamp + 59))
        assertFalse(policy.editable(message, actor.id, message.timestamp + 60))
        assertFalse(policy.editable(message, member.id))
        assertEquals(DeleteAccess.Own, client.deleteAccess(message, policy))
        assertEquals(DeleteAccess.None, client.deleteAccess(message.copy(sender = member), policy))
        assertEquals(DeleteAccess.Own, client.deleteAccess(message.copy(sender = bot), policy))
        owner = member.id
        assertEquals(DeleteAccess.None, client.deleteAccess(message.copy(sender = bot), policy))
        val old = message.copy(timestamp = message.timestamp - 120)
        assertEquals(DeleteAccess.None, client.deleteAccess(old, policy))
        local = DeleteGroups(any = permit)
        assertEquals(DeleteAccess.Any, client.deleteAccess(old.copy(sender = member), policy))
        val dm = old.copy(conversation = Conversation.Direct.of(listOf(member), actor))
        assertEquals(DeleteAccess.None, client.deleteAccess(dm, policy))
        assertEquals(DeleteAccess.Any, client.deleteAccess(dm, policy.copy(delete = DeleteGroups(any = permit))))
        assertEquals(DeleteAccess.Own, client.deleteAccess(message, MessagePolicy(245, legacyOwn = 1)))
        assertEquals(DeleteAccess.None, client.deleteAccess(message, MessagePolicy(245, legacyOwn = 4)))
        archived = true
        assertEquals(DeleteAccess.Unavailable, client.deleteAccess(message, policy.copy(delete = DeleteGroups(any = permit))))
    }

    @Test fun `topic deletion requires current admin access and the exact reviewed topic`() = runTest {
        val base = Client().apply { linked = first }
        var channelName = channel.name
        val deleted = mutableListOf<Conversation.Thread>()
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel.copy(name = channelName))
            override suspend fun deleteTopic(thread: Conversation.Thread) { deleted += thread }
        }
        val cleared = mutableListOf<AlertRemoval>()
        val store = WorkspaceStore(client, this, clearAlerts = { cleared += it })
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val review = store.state.value.topicDeletion()!!
        assertFalse(store.canDeleteTopic(review))
        base.admin = true
        assertTrue(store.canDeleteTopic(review))
        base.admin = false
        store.dispatch(Action.DeleteTopic(review))
        advanceUntilIdle()
        base.admin = true
        channelName = "renamed"
        store.dispatch(Action.DeleteTopic(review))
        advanceUntilIdle()
        channelName = channel.name
        base.linked = second
        store.dispatch(Action.DeleteTopic(review))
        advanceUntilIdle()
        base.linked = first
        store.dispatch(Action.DeleteTopic(review))
        runCurrent()
        base.updates.emit(setOf(Change.AccountChanged))
        advanceUntilIdle()
        store.dispatch(Action.DeleteTopic(review))
        advanceUntilIdle()
        assertTrue(deleted.isEmpty())
        assertTrue(cleared.isEmpty())
        store.dispatch(Action.Edit("keep me"))
        store.dispatch(Action.DeleteTopic(store.state.value.topicDeletion()!!))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(listOf(first), deleted)
        assertEquals(listOf(AlertRemoval(topic = AlertTarget.topic(channel.id, first.topic))), cleared)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        store.dispatch(Action.Open(first))
        assertEquals("keep me", store.state.value.draft)
        job.cancel()
    }

    @Test fun `interrupted topic deletion refreshes partial results without replay or navigation`() = runTest {
        val base = Client().apply { linked = first; admin = true }
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun deleteTopic(thread: Conversation.Thread) {
                writes++
                base.newest = 2L
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val review = store.state.value.topicDeletion()!!
        store.dispatch(Action.DeleteTopic(review))
        advanceUntilIdle()
        assertEquals(Problem.TopicDeletion, store.state.value.problem)
        assertEquals(listOf(1L, 2L), store.state.value.messages.map { it.id })
        store.dispatch(Action.DeleteTopic(review))
        advanceUntilIdle()
        assertEquals(1, writes)
        store.dispatch(Action.DeleteTopic(store.state.value.topicDeletion()!!))
        runCurrent()
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(Screen.Thread(second), store.state.value.screen)
        assertNull(store.state.value.problem)
    }

    @Test fun `policy revocation closes confidential details and invalidates pending writes`() = runTest {
        val base = Client().apply { linked = first }
        val writes = mutableListOf<MessageChange>()
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long): ChannelInfo {
                delay(50)
                return base.channelInfo(id)
            }
            override suspend fun change(id: Long, change: MessageChange) { writes += change }
            override suspend fun revisions(id: Long) = listOf(Revision(1, 0, "Inbox", "private"))
        }
        val cleared = mutableListOf<AlertRemoval>()
        val store = WorkspaceStore(client, this, clearAlerts = { cleared += it })
        val job = store.startRefreshing()
        val full = MessagePolicy(525, editing = true, history = HistoryAccess.All, receipts = true,
            delete = DeleteGroups(any = GroupPermission(setOf(1), emptySet())))
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(full)))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.History))
        advanceUntilIdle()
        assertNotNull(store.state.value.inspection)
        base.updates.emit(setOf(Change.MessageRules(full.copy(history = HistoryAccess.Moves))))
        advanceUntilIdle()
        assertNull(store.state.value.inspection)
        store.dispatch(Action.Inspect(3, Detail.History))
        advanceUntilIdle()
        assertNull((store.state.value.inspection!!.info as MessageInfo.History).revisions.single().source)
        store.dispatch(Action.Inspect(3, Detail.Readers))
        advanceUntilIdle()
        assertNotNull(store.state.value.inspection)
        store.dispatch(Action.ChangeMessage(3, MessageChange.Delete))
        runCurrent()
        base.updates.emit(setOf(Change.MessageRules(MessagePolicy(525))))
        advanceUntilIdle()
        assertNull(store.state.value.inspection)
        store.dispatch(Action.Inspect(3, Detail.Edit))
        store.dispatch(Action.Inspect(3, Detail.Readers))
        store.dispatch(Action.Inspect(3, Detail.History))
        store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("old", "new")))
        advanceUntilIdle()
        assertNull(store.state.value.inspection)
        assertTrue(writes.isEmpty())
        base.updates.emit(setOf(Change.MessageRules(full)))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        store.updateEdit(store.state.value.inspection!!, Selection("new", 3))
        store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("original", "new")))
        runCurrent()
        base.updates.emit(setOf(Change.MessageRules(full.copy(editing = false))))
        advanceUntilIdle()
        assertEquals(Detail.Edit, store.state.value.inspection?.detail)
        assertEquals("new", store.state.value.inspection?.edit?.text)
        assertTrue(writes.isEmpty())
        store.dispatch(Action.CloseInspection)
        base.linked = second
        store.dispatch(Action.ChangeMessage(3, MessageChange.Delete))
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        base.linked = first
        assertTrue(cleared.isEmpty())
        store.dispatch(Action.ChangeMessage(3, MessageChange.Delete))
        advanceUntilIdle()
        assertEquals(listOf(MessageChange.Delete), writes)
        assertEquals(listOf(AlertRemoval(setOf(3))), cleared)
        job.cancel()
    }

    @Test fun `removing content requires the exact cleared editor and checks the raw source before editing`() = runTest {
        val base = Client()
        val writes = mutableListOf<MessageChange>()
        var source = "original"
        val client = object : ChatClient by base {
            override suspend fun editSource(id: Long) = MessageInfo.Source(source, first.key)
            override suspend fun change(id: Long, change: MessageChange) { writes += change }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true))))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        fun view() = store.state.value.inspection!!
        store.dispatch(Action.ClearContent(view()))
        store.updateEdit(view(), Selection("", 0))
        val stale = Action.ClearContent(view())
        store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("original", "")))
        store.updateEdit(view(), Selection("new", 3))
        store.updateEdit(view(), Selection("", 0))
        store.dispatch(stale)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        source = "edited elsewhere"
        store.dispatch(Action.ClearContent(view()))
        advanceUntilIdle()
        assertEquals(Problem.EditChanged, store.state.value.problem)
        assertEquals("", view().edit?.text)
        source = "original"
        store.updateEdit(view(), Selection(" \n", 2))
        val clear = Action.ClearContent(view())
        store.dispatch(clear)
        store.dispatch(clear)
        advanceUntilIdle()
        assertEquals(listOf(MessageChange.Edit("original", "")), writes)
        assertEquals("draft", store.state.value.draft)
        assertNull(store.state.value.inspection)
        job.cancelAndJoin()
    }

    @Test fun `edit and delete appear immediately and rollback preserves live reactions and a newer draft`() = runTest {
        val base = Client().apply { linked = first }
        val client = object : ChatClient by base {
            override suspend fun change(id: Long, change: MessageChange) {
                delay(500)
                throw ChatFailure(Problem.Forbidden)
            }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        val rules = MessagePolicy(525, editing = true, delete = DeleteGroups(any = GroupPermission(setOf(1), emptySet())))
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(rules)))
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Edit)); advanceUntilIdle()
        val selection = Selection("**revision**", 2, 10)
        store.updateEdit(store.state.value.inspection!!, selection)
        store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("original", selection.text)))
        assertNull(store.state.value.inspection)
        assertEquals("revision", store.state.value.messages.last().preview)
        assertTrue(store.state.value.messages.last().edited)
        store.dispatch(Action.Edit("new reply"))
        advanceUntilIdle()
        assertEquals(selection, store.state.value.inspection?.edit)
        assertEquals("hello", store.state.value.messages.last().preview)
        assertEquals("new reply", store.state.value.draft)
        store.dispatch(Action.CloseInspection)
        store.dispatch(Action.ChangeMessage(3, MessageChange.Delete))
        assertEquals(listOf(2L), store.state.value.messages.map { it.id })
        val reaction = Reaction(Emoji("tada", "1f389"), 4)
        base.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(MessageUpdate.React(3, reaction, true)))))
        runCurrent()
        assertEquals(listOf(2L), store.state.value.messages.map { it.id })
        advanceUntilIdle()
        assertEquals(listOf(reaction), store.state.value.messages.last().reactions)
        assertEquals("new reply", store.state.value.draft)
        job.cancelAndJoin()
    }

    @Test fun `the edit event can win the race with a successful write without a second history request`() = runTest {
        val base = Client().apply { linked = first }
        val client = object : ChatClient by base, EchoClient {
            override val echoQueue = "live"
            override suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long = error("unexpected send")
            override suspend fun change(id: Long, change: MessageChange) { delay(300) }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true))))
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val before = base.fetches
        val row = store.state.value.messages.last()
        store.dispatch(Action.Inspect(row.id, Detail.Edit)); advanceUntilIdle()
        store.updateEdit(store.state.value.inspection!!, Selection("revision", 8))
        store.dispatch(Action.ChangeMessage(row.id, MessageChange.Edit("original", "revision"))); runCurrent()
        val edit = MessageUpdate.Edit(row.id, MessageFlags(row), "<p>server revision</p>", false)
        base.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(edit))))
        advanceUntilIdle()
        assertEquals(edit.html, store.state.value.messages.last().html)
        assertEquals(before, base.fetches)
        assertNull(store.state.value.inspection)
        sync.cancelAndJoin()
    }

    @Test fun `accepted edits survive a failed reload and a concurrent edit wins over a preview`() = runTest {
        val base = Client().apply { linked = first }
        val store = WorkspaceStore(base, this)
        val job = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true))))
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val message = store.state.value.messages.last()
        val changed = message.copy(html = "revised elsewhere")
        assertSame(changed, ContentChange(message, "local").apply(changed))
        assertSame(changed, ContentChange(message, null).apply(changed))
        store.dispatch(Action.Inspect(3, Detail.Edit)); advanceUntilIdle()
        store.updateEdit(store.state.value.inspection!!, Selection("revised", 7))
        base.pageFor = { _, _ -> throw ChatFailure(Problem.Network) }
        store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("original", "revised")))
        advanceUntilIdle()
        assertEquals("revised", store.state.value.messages.last().preview)
        assertNull(store.state.value.inspection)
        assertEquals(Problem.Network, store.state.value.problem)
        job.cancelAndJoin()
    }

    @Test fun `search edits target the inspected conversation and leave a different reply draft untouched`() = runTest {
        val base = Client().apply { linked = first }
        val writes = mutableListOf<MessageChange>()
        val client = object : ChatClient by base {
            override suspend fun change(id: Long, change: MessageChange) { writes += change }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(second))
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.Find("hello"))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true)),
            Change.PrivacySettings(mapOf(Privacy.ChannelTyping to true), TypingTiming(supportsEdits = true))))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        store.dispatch(Action.Typing(2))
        store.updateEdit(store.state.value.inspection!!, Selection("new", 3))
        runCurrent()
        val change = MessageChange.Edit("original", "new")
        store.dispatch(Action.ChangeMessage(2, change))
        store.dispatch(Action.ChangeMessage(3, change.copy(original = "stale")))
        store.dispatch(Action.ChangeMessage(3, change.copy(replacement = "stale")))
        store.dispatch(Action.ChangeMessage(3, change))
        store.dispatch(Action.ChangeMessage(3, change))
        advanceUntilIdle()
        val target = TypingTarget(first, 3)
        assertEquals(listOf(target to true, target to false), base.indicators)
        assertEquals(listOf(change), writes)
        assertNull(store.state.value.inspection)
        assertTrue(store.state.value.screen is Screen.Results)
        store.dispatch(Action.Back)
        assertEquals("draft", store.state.value.draft)
        job.cancel()
    }

    @Test fun `feed edit rechecks moves content and navigation before saving and never overwrites a remote edit`() = runTest {
        val base = Client()
        var text = "original"
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun editSource(id: Long) = MessageInfo.Source(text, base.messageConversation(id).key)
            override suspend fun change(id: Long, change: MessageChange) { writes++ }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.OpenFeed(channel))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true))))
        advanceUntilIdle()
        fun open() = store.dispatch(Action.Inspect(3, Detail.Edit))
        fun save() = store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("original", "revision")))
        open()
        advanceUntilIdle()
        assertNull(store.state.value.inspection)
        assertEquals(Problem.EditChanged, store.state.value.problem)
        base.linked = first
        open()
        advanceUntilIdle()
        store.updateEdit(store.state.value.inspection!!, Selection("revision", 8))
        val editor = store.state.value.inspection!!
        text = "someone else's revision"
        save()
        advanceUntilIdle()
        assertEquals(Problem.EditChanged, store.state.value.problem)
        assertSame(editor, store.state.value.inspection)
        text = "original"
        base.linked = second
        save()
        advanceUntilIdle()
        assertEquals(Problem.EditChanged, store.state.value.problem)
        base.linked = first
        save()
        runCurrent()
        store.dispatch(Action.Back)
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        assertNull(store.state.value.problem)
        assertNull(store.state.value.inspection)
        assertEquals(0, writes)
        open(); advanceUntilIdle()
        assertSame(editor, store.state.value.inspection)
        assertEquals(Problem.EditInterrupted, store.state.value.problem)
        job.cancel()
    }

    @Test fun `website details update only the open reply or edit preview including races with the render response`() = runTest {
        val base = Client()
        val source = "https://example.com/"
        var requests = 0
        val client = object : ChatClient by base {
            override suspend fun renderPreview(text: String, destination: Conversation?): String {
                assertEquals(first, destination)
                requests++
                withContext(NonCancellable) { delay(100) }
                return "initial"
            }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit(source))
        runCurrent()
        base.updates.emit(setOf(Change.Registered))
        advanceUntilIdle()
        assertEquals(0, requests)
        suspend fun update(vararg changes: Change) {
            base.updates.emit(changes.toSet())
            runCurrent()
        }
        val card = Change.UrlEmbed(source, "card")
        store.composer.preview(source, destination = first)
        runCurrent()
        update(card)
        advanceUntilIdle()
        assertEquals(ComposerPanel.Preview("card"), store.composer.panel.value)
        store.composer.close()
        store.editTools.preview(source, editing = true, destination = first)
        advanceUntilIdle()
        update(Change.UrlEmbed("$source ", "different"))
        assertEquals(ComposerPanel.Preview("initial"), store.editTools.panel.value)
        update(card, Change.UrlEmbed(source, "newer"))
        assertEquals(ComposerPanel.Preview("newer"), store.editTools.panel.value)
        update(Change.Registered)
        update(card)
        assertEquals(ComposerPanel.Preview("newer"), store.editTools.panel.value)
        assertNull(store.composer.panel.value)
        store.editTools.close()
        store.composer.preview(source, destination = first)
        runCurrent()
        store.composer.close()
        update(card)
        advanceUntilIdle()
        assertNull(store.composer.panel.value)
        assertEquals(source, store.state.value.draft)
        assertEquals(3, requests)
        job.cancel()
    }

    @Test fun `edit tools insert after the selection and never append a late upload to another editor or reply`() = runTest {
        val base = Client().apply { linked = first }
        val file = OwnedFile(1, Attachment("note.md", "/user_uploads/1/a/note.md"), 4, 100, emptyList())
        val client = object : ChatClient by base {
            override suspend fun files() = UploadSnapshot(listOf(file))
            override suspend fun upload(file: Upload): Attachment {
                withContext(NonCancellable) { delay(100) }
                return Attachment(file.name, "/user_uploads/1/a/note.md")
            }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("unsent reply"))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true))))
        advanceUntilIdle()
        fun open(): Inspection {
            store.dispatch(Action.Inspect(3, Detail.Edit))
            advanceUntilIdle()
            return store.state.value.inspection!!
        }
        val view = open()
        val selected = Selection("🚀 ok", 0, 2)
        store.updateEdit(view, selected)
        store.uploads.open(UploadView(selected = file.id))
        advanceUntilIdle()
        store.attachUpload(file)
        assertNull(store.uploads.state.value)
        val prefix = "🚀\n[note.md](/user_uploads/1/a/note.md)\n"
        assertEquals(Selection(prefix + " ok", prefix.length), store.state.value.inspection?.edit)
        val command = "/poll Updated?\nYes\nNo"
        store.editTools.preview(command, editing = true)
        advanceUntilIdle()
        assertEquals(ComposerPanel.Preview(command), store.editTools.panel.value)
        store.editTools.close()
        store.editTools.selectFiles(1) { Upload("note.md", null, null) { error("unused") } }
        runCurrent()
        store.dispatch(Action.CloseInspection)
        val reopened = open()
        store.updateEdit(view, selected)
        assertEquals(Selection("original", 8), reopened.edit)
        assertSame(reopened, store.state.value.inspection)
        assertNull(store.editTools.panel.value)
        assertEquals("unsent reply", store.state.value.draft)
        assertEquals(0, base.sends)
        job.cancel()
    }

    @Test fun `task changes serialize, preserve failed input and reconcile other readers without disturbing drafts`() = runTest {
        val client = Client().apply { widget = widgetCommand("/todo Plan\n- Review: Code") }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Unsent"))
        runCurrent()
        fun widget() = store.state.value.messages.last().widget!!
        fun change(action: WidgetAction) = store.dispatch(Action.ChangeMessage(3, MessageChange.Interact(action)))
        store.dispatch(Action.Inspect(3, Detail.Edit))
        assertNull(store.state.value.inspection)
        store.dispatch(Action.Inspect(3, Detail.AddItem))
        runCurrent()
        val editor = store.state.value.inspection!!
        client.fail = true
        val task = WidgetAction.Add(WidgetKind.Tasks, 1, "Ship")
        change(task)
        assertEquals(2, widget().items.size)
        change(task)
        advanceUntilIdle()
        assertEquals(1, client.interactions)
        assertEquals(Problem.Forbidden, store.state.value.problem)
        assertEquals(editor, store.state.value.inspection)
        assertEquals(1, widget().items.size)
        client.fail = false
        change(task)
        advanceUntilIdle()
        assertNull(store.state.value.inspection)
        val strike = WidgetAction.Strike("1,1")
        change(strike)
        change(strike)
        advanceUntilIdle()
        assertTrue(widget().items.last().completed)
        assertEquals(3, client.interactions)
        client.widget = widget().apply(strike, 2, 1)
        client.updates.emit(setOf(Change.History))
        advanceUntilIdle()
        assertFalse(widget().items.last().completed)
        assertEquals("Unsent", store.state.value.draft)
        job.cancel()
    }

    @Test fun `call links retain failed edits, wait for authorization and never follow a change of destination`() = runTest {
        val client = Client().apply { linked = first }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        val calls = store.calls
        runCurrent()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        val zoom = CallOptions(CallProvider.Zoom, voice = true, connected = false)
        client.updates.emit(setOf(Change.Registered, Change.Calls(zoom), Change.MessageRules(MessagePolicy(525, editing = true))))
        calls.open()
        calls.edit("QA", true)
        calls.create()
        assertFalse(calls.editor.value!!.busy)
        client.updates.emit(setOf(Change.Calls(zoom.copy(connected = true))))
        client.fail = true
        calls.create()
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, calls.editor.value!!.problem)
        assertTrue(calls.editor.value!!.voice)
        client.fail = false
        calls.create()
        runCurrent()
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertNull(calls.editor.value)
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Back)
        assertEquals("draft", store.state.value.draft)
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        calls.open(3)
        assertEquals(3L, calls.editor.value?.editing)
        calls.create()
        client.updates.emit(setOf(Change.Calls(CallOptions(CallProvider.Nextcloud))))
        advanceUntilIdle()
        assertNull(calls.editor.value)
        store.dispatch(Action.CloseInspection)
        calls.open()
        calls.edit("ignored", true)
        assertEquals("#design > Inbox", calls.editor.value!!.name)
        assertFalse(calls.editor.value!!.voice)
        calls.create()
        advanceUntilIdle()
        val result = Selection("abc def", 1, 3).insertCall("Join", calls.editor.value!!.url!!)
        assertEquals("abc\n[Join](https://meet.example.org/room)\n def", result.text)
        assertEquals(0, client.sends)
        job.cancel()
    }

    @Test fun `reopening organization users groups and memberships shares only complete directory reads on one queue`() = runTest {
        val source = Client()
        val member = Person(2, "Sam")
        val team = UserGroup(11, "Team", "", setOf(1, 2), emptySet())
        var users = 0
        var groups = 0
        var people = 0
        val client = object : ChatClient by source {
            override suspend fun people(): List<Person> { people++; return listOf(me, member) }
            override suspend fun groups(): List<UserGroup> { groups++; return listOf(team) }
            override suspend fun organizationUsers(): List<OrganizationUser> {
                users++
                return listOf(OrganizationUser(me, UserRole.Owner, true), OrganizationUser(member, UserRole.Member, true))
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        fun open() {
            store.users.open(); store.groups.open(team.id); advanceUntilIdle()
            assertEquals(team, store.groups.state.value.selected)
            assertNull(store.users.state.value!!.edit)
            assertNull(store.groups.state.value.profile)
        }
        fun close() { store.users.close(); store.groups.close() }
        open()
        val index = store.users.state.value!!.users
        val directory = store.groups.state.value.directory
        close()
        repeat(10) {
            open()
            assertSame(index, store.users.state.value!!.users)
            assertSame(directory, store.groups.state.value.directory)
            store.groups.memberships(member)
            assertEquals(team, store.groups.state.value.memberships(1).single().group)
            store.users.begin(index.single { it.person == member }, UserAction.Rename)
            close()
        }
        assertEquals(listOf(1, 1, 1), listOf(users, groups, people))
        open(); store.users.open(); store.groups.load(); advanceUntilIdle(); close()
        assertEquals(listOf(2, 2, 2), listOf(users, groups, people))
        source.updates.emit(setOf(Change.People)); runCurrent()
        open(); close()
        assertEquals(listOf(3, 3, 3), listOf(users, groups, people))
        source.updates.emit(setOf(Change.Disconnected)); runCurrent()
        open(); close(); open(); close()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        open(); close(); open(); close()
        assertEquals(listOf(6, 6, 6), listOf(users, groups, people))
        sync.cancelAndJoin()
    }

    @Test fun `channel selections stage exact direct members and recheck source and muted users before saving`() = runTest {
        val source = Client()
        val team = UserGroup(11, "Team", "", setOf(1), setOf(12))
        val child = UserGroup(12, "Leads", "", setOf(2), emptySet())
        source.groups = listOf(team, child)
        val sam = Person(2, "Sam")
        source.directory = listOf(source.me, sam, Person(3, "Sam"), Person(4, "Hidden"), Person(5, "Other"))
        var ids = setOf(1L, 2L, 3L, 4L, 9L)
        var hidden = setOf(4L)
        var info = ChannelInfo(channel)
        var reads = 0
        val client = object : ChatClient by source {
            override suspend fun channelInfo(id: Long) = info
            override suspend fun subscriberIds(id: Long) = ids.also { reads++ }
        }
        val groups = UserGroups(client, this, muted = { hidden })
        groups.configure(Change.GroupSettings(null, GroupPermission(setOf(1), emptySet())))
        groups.open(11); advanceUntilIdle(); groups.begin(GroupAction.Members)
        groups.update(team.copy(members = team.members + 5L))
        fun picker() = requireNotNull(groups.subscribers.state.value)
        fun edited() = requireNotNull(groups.state.value.edit).input
        groups.browseSubscribers(); advanceUntilIdle()
        val row = picker().sources.first()
        assertEquals(0, reads)
        groups.subscribers.choose(row); advanceUntilIdle()
        val before = picker()
        assertEquals(listOf(2L, 3L), before.matching("sam").map { it.id })
        assertEquals(listOf(sam), before.matching(" #2 "))
        groups.includeSubscribers(before, setOf(4)); assertSame(before, picker())
        groups.back(); groups.subscribers.choose(row); advanceUntilIdle()
        groups.includeSubscribers(before, setOf(3)); assertEquals(setOf(1L, 5L), edited().members)
        groups.includeSubscribers(picker(), setOf(2, 3)); assertNull(groups.subscribers.state.value)
        assertEquals(setOf(1L, 2L, 3L, 5L), edited().members); assertEquals(0, source.groupWrites)
        ids = ids - 2L
        groups.save(); advanceUntilIdle(); assertEquals(Problem.DirectoryChanged, groups.state.value.problem)
        groups.update(edited().copy(members = edited().members - 2L))
        hidden = hidden + 3L
        groups.save(); advanceUntilIdle(); assertEquals(0, source.groupWrites)
        hidden = emptySet()
        info = ChannelInfo(channel.copy(private = true))
        groups.save(); advanceUntilIdle(); assertEquals(0, source.groupWrites)
        info = ChannelInfo(channel); ids = ids + 2L
        groups.save(); groups.save(); advanceUntilIdle()
        assertEquals(1, source.groupWrites)
        assertEquals(team.copy(members = setOf(1, 3, 5)), groups.state.value.selected)
    }

    @Test fun `a new group can cancel channel lookups and never reuses a previous selection`() = runTest {
        val source = Client()
        source.directory = listOf(source.me)
        var fail = true
        val client = object : ChatClient by source {
            override suspend fun subscriberIds(id: Long): Set<Long> {
                delay(500)
                if (fail) throw ChatFailure(Problem.Forbidden)
                return setOf(1)
            }
        }
        val groups = UserGroups(client, this)
        groups.configure(Change.GroupSettings(GroupPermission(setOf(1), emptySet()), null))
        groups.open(); advanceUntilIdle(); groups.begin(GroupAction.Create)
        fun picker() = requireNotNull(groups.subscribers.state.value)
        groups.browseSubscribers(); advanceUntilIdle()
        groups.subscribers.choose(picker().sources.first()); runCurrent()
        groups.back(); advanceUntilIdle(); assertNull(picker().source)
        groups.subscribers.choose(picker().sources.first()); advanceUntilIdle()
        assertEquals(Problem.Forbidden, picker().problem); assertTrue(picker().people.isEmpty())
        fail = false; groups.subscribers.reload(); advanceUntilIdle(); groups.includeSubscribers(picker(), setOf(1))
        assertEquals(setOf(1L), groups.state.value.edit?.input?.members)
        groups.back(); groups.begin(GroupAction.Create)
        assertTrue(groups.state.value.edit!!.input.members.isEmpty()); assertEquals(0, source.groupWrites)
    }

    @Test fun `cached group edits check active permission paths and the people actually selected before writing`() = runTest {
        val source = Client()
        val sam = Person(2, "Sam")
        val grant = GroupPermission(emptySet(), setOf(12))
        val team = UserGroup(11, "Team", "", emptySet(), emptySet(), permissions = GroupPermissions(add = grant))
        val parent = UserGroup(12, "Leads", "", emptySet(), setOf(13))
        val child = UserGroup(13, "Staff", "", setOf(1), emptySet())
        source.groups = listOf(team, parent, child)
        source.directory = listOf(source.me, sam)
        val cache = WorkspaceCache().apply { clear(true) }
        val groups = UserGroups(source, this, cache)
        groups.open(11); advanceUntilIdle(); groups.close()
        groups.open(11); groups.begin(GroupAction.Members)
        val update = team.copy(members = setOf(2))
        groups.update(update)
        source.groups = listOf(team, parent.copy(inactive = true), child)
        groups.save(); advanceUntilIdle()
        assertEquals(Problem.DirectoryChanged, groups.state.value.problem)
        assertEquals(update, groups.state.value.edit?.input)
        assertEquals(0, source.groupWrites)
        source.groups = listOf(team, parent, child)
        source.directory = listOf(source.me, sam.copy(name = "Jo"))
        groups.save(); advanceUntilIdle()
        assertEquals(0, source.groupWrites)
        groups.back(); advanceUntilIdle()
        groups.begin(GroupAction.Members); groups.update(update); groups.save(); advanceUntilIdle()
        assertEquals(1, source.groupWrites)
        groups.close(); groups.open(11)
        assertEquals(update, groups.state.value.selected)
    }

    @Test fun `a profile membership review cannot overwrite a change missed by the queue`() = runTest {
        val source = Client()
        val sam = Person(2, "Sam")
        source.directory = listOf(source.me, sam)
        val team = UserGroup(11, "Team", "", setOf(2), emptySet())
        source.groups = listOf(team)
        val groups = UserGroups(source, this, WorkspaceCache().apply { clear(true) })
        groups.configure(Change.GroupSettings(null, GroupPermission(setOf(1), emptySet())))
        groups.open(); advanceUntilIdle(); groups.close()
        groups.memberships(sam)
        groups.askMembership(groups.state.value.memberships(1).single())
        source.groups = listOf(team.copy(members = emptySet()))
        groups.confirmMembership(); advanceUntilIdle()
        assertEquals(0, source.groupWrites)
        assertEquals(Problem.DirectoryChanged, groups.state.value.profile?.problem)
        assertFalse(groups.state.value.memberships(1).single().direct)
    }

    @Test fun `a cached administrator cannot promote users after a silent role change or mid check event`() = runTest {
        val source = Client()
        val member = OrganizationUser(Person(2, "Sam"), UserRole.Member, true)
        var actor = OrganizationUser(source.me, UserRole.Owner, true)
        var writes = 0
        val client = object : ChatClient by source {
            override suspend fun organizationUsers(): List<OrganizationUser> {
                val rows = listOf(actor, member)
                delay(50)
                return rows
            }
            override suspend fun updateUser(id: Long, change: UserMutation) { writes++ }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        val users = store.users
        users.open(); advanceUntilIdle(); users.close(); users.open()
        users.begin(member, UserAction.ChangeRole)
        val change = UserMutation.ChangeRole(UserRole.Owner)
        actor = actor.copy(role = UserRole.Administrator)
        users.save(change); advanceUntilIdle()
        assertEquals(Problem.DirectoryChanged, users.state.value!!.edit?.problem)
        assertEquals(0, writes)
        actor = actor.copy(role = UserRole.Owner)
        users.open(); advanceUntilIdle(); users.save(change); runCurrent()
        source.updates.emit(setOf(Change.People)); advanceUntilIdle()
        assertEquals(0, writes)
        users.save(change); advanceUntilIdle()
        assertEquals(1, writes)
        sync.cancelAndJoin()
    }

    @Test fun `mention suggestions reuse one live directory across conversations and discard revoked aliases`() = runTest {
        val source = Client()
        var people = 0
        var requests = 0
        val client = object : ChatClient by source {
            override suspend fun mentionPeople(): MentionPeople {
                people++
                delay(10)
                return MentionPeople(listOf(Person(2, "Maya")), mapOf(2L to listOf("alias$people")))
            }
            override suspend fun groups(): List<UserGroup> {
                requests++
                return listOf(UserGroup(11, "Design team", "", setOf(2), emptySet()))
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val groups = store.groups
        groups.suggest(); advanceUntilIdle()
        val directory = groups.state.value.directory!!
        repeat(3) {
            store.dispatch(Action.Back); advanceUntilIdle()
            store.dispatch(Action.Open(first.copy(topic = "Review $it"))); advanceUntilIdle()
            groups.suggest()
            assertSame(directory, groups.state.value.directory)
            assertEquals(listOf("alias1"), groups.state.value.mentionAliases?.get(2))
            assertFalse(groups.state.value.loading)
        }
        assertEquals(1, people)
        assertEquals(1, requests)
        store.dispatch(Action.Back); advanceUntilIdle()
        source.updates.emit(setOf(Change.People)); advanceUntilIdle()
        assertEquals(1, people)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        groups.suggest()
        assertNull(groups.state.value.mentionAliases)
        advanceUntilIdle()
        assertEquals(listOf("alias2"), groups.state.value.mentionAliases?.get(2))
        groups.open(11); advanceUntilIdle()
        assertEquals(3, requests)
        assertNull(groups.state.value.mentionAliases)
        groups.close(); groups.suggest(); advanceUntilIdle()
        assertEquals(3, people)
        source.updates.emit(setOf(Change.Disconnected)); runCurrent()
        assertNull(groups.state.value.mentionAliases)
        assertNull(groups.state.value.directory)
        sync.cancelAndJoin()
    }

    @Test fun `mention lookup drops revoked profile aliases immediately and survives a restricted group directory`() = runTest {
        val source = Client()
        val person = Person(2, "Maya")
        var addresses = mapOf(2L to listOf("pixelmaya"))
        val groups = UserGroups(object : ChatClient by source {
            override suspend fun mentionPeople(): MentionPeople {
                delay(10)
                return MentionPeople(listOf(person), addresses)
            }
            override suspend fun groups(): List<UserGroup> = throw ChatFailure(Problem.Forbidden)
        }, this)
        groups.load()
        advanceUntilIdle()
        assertEquals(addresses, groups.state.value.mentionAliases)
        assertEquals(listOf(person), groups.state.value.directory?.people)
        addresses = emptyMap()
        groups.invalidate()
        assertNull(groups.state.value.mentionAliases)
        advanceUntilIdle()
        assertEquals(addresses, groups.state.value.mentionAliases)
        groups.close()
        assertNull(groups.state.value.mentionAliases)
    }

    @Test fun `profile membership preserves inherited paths and parent browser, rejects stale confirmations and duplicate saves`() = runTest {
        val client = Client()
        val target = Person(2, "Sam")
        client.directory = listOf(client.me, target)
        val team = UserGroup(11, "Team", "", setOf(1, 2), setOf(12))
        val leads = UserGroup(12, "Leads", "", emptySet(), setOf(13))
        val role = UserGroup(13, "Everyone", "", setOf(1, 2), emptySet(), system = true)
        client.groups = listOf(team, leads, role, team.copy(id = 14, inactive = true))
        val groups = UserGroups(client, this)
        val access = Change.GroupSettings(null, GroupPermission(emptySet(), setOf(12)))
        groups.configure(access)
        groups.open(11)
        advanceUntilIdle()
        groups.memberships(target)
        advanceUntilIdle()
        fun rows() = groups.state.value.memberships(client.me.id)
        fun row() = rows().single { it.group.id == team.id }
        assertEquals(listOf(leads, team), rows().map { it.group })
        assertEquals(listOf(leads), row().inherited)
        groups.askMembership(row())
        groups.configure(null)
        groups.confirmMembership()
        assertFalse(row().editable)
        groups.configure(access)
        client.directory = listOf(client.me, target.copy(name = "Jo"))
        groups.invalidate()
        advanceUntilIdle()
        groups.confirmMembership()
        assertTrue(rows().isEmpty())
        assertEquals(0, client.groupWrites)
        groups.backFromProfile()
        client.directory = listOf(client.me, target)
        groups.invalidate()
        advanceUntilIdle()
        groups.askMembership(row())
        client.fail = true
        groups.confirmMembership()
        groups.invalidate()
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, groups.state.value.profile?.problem)
        client.fail = false
        groups.confirmMembership()
        groups.confirmMembership()
        groups.invalidate()
        advanceUntilIdle()
        assertEquals(2, client.groupWrites)
        assertTrue(row().member)
        assertFalse(row().direct)
        assertEquals(setOf(1L), row().group.members)
        groups.backFromProfile()
        assertNull(groups.state.value.profile)
        assertEquals(team.id, groups.state.value.selected?.id)
    }

    @Test fun `self join is not permission to add others from their profiles`() = runTest {
        val client = Client()
        val target = Person(2, "Lee")
        client.directory = listOf(client.me, target)
        client.groups = listOf(UserGroup(11, "Readers", "", emptySet(), emptySet(),
            permissions = GroupPermissions(join = GroupPermission(setOf(1), emptySet()))))
        val groups = UserGroups(client, this)
        groups.memberships(target)
        advanceUntilIdle()
        assertTrue(groups.state.value.memberships(1).isEmpty())
        groups.memberships(client.me)
        advanceUntilIdle()
        groups.askMembership(groups.state.value.memberships(1).single())
        groups.confirmMembership()
        advanceUntilIdle()
        val member = groups.state.value.memberships(1).single()
        assertTrue(member.direct)
        assertFalse(member.editable)
    }

    @Test fun `group editor rejects cycles and duplicates, holds failed edits and serializes saves`() = runTest {
        val client = Client()
        val team = UserGroup(11, "Team", "", setOf(1), setOf(12))
        val leads = UserGroup(12, "Leads", "", setOf(2), emptySet())
        client.groups = listOf(team, leads)
        val groups = UserGroups(client, this)
        groups.configure(Change.GroupSettings(null, GroupPermission(setOf(1), emptySet())))
        groups.open(12)
        runCurrent()
        groups.begin(GroupAction.Members)
        groups.update(leads.copy(subgroups = setOf(11)))
        groups.save()
        groups.back()
        groups.begin(GroupAction.Edit)
        groups.update(leads.copy(name = " team "))
        groups.save()
        assertEquals(0, client.groupWrites)
        groups.update(leads.copy(name = " Crew "))
        client.fail = true
        groups.save()
        groups.invalidate()
        groups.save()
        advanceUntilIdle()
        assertEquals(1, client.groupWrites)
        assertEquals(Problem.Forbidden, groups.state.value.problem)
        assertEquals(" Crew ", groups.state.value.edit!!.input.name)
        client.fail = false
        groups.save()
        advanceUntilIdle()
        assertEquals("Crew", groups.state.value.selected!!.name)
        assertNull(groups.state.value.edit)
    }

    @Test fun `group navigation refreshes nested membership and never addresses a partial audience`() = runTest {
        val client = Client()
        val team = UserGroup(11, "Team", "", setOf(1, 2), setOf(12))
        val leads = UserGroup(12, "Leads", "", setOf(2, 3), emptySet())
        client.groups = listOf(team)
        client.directory = listOf(client.me, Person(2, "Maya"), Person(3, "Theo"))
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        store.groups.open(team.id)
        runCurrent()
        store.dispatch(Action.MessageGroup(team.id))
        assertEquals(team, store.groups.state.value.selected)
        client.groups = listOf(team, leads)
        client.updates.emit(setOf(Change.Groups))
        runCurrent()
        store.groups.select(leads.id)
        assertEquals(leads, store.groups.state.value.selected)
        store.groups.back()
        val directory = store.groups.state.value.directory!!
        assertTrue(directory.recipients(team.id, 1, setOf(3)).isEmpty())
        assertTrue(directory.copy(people = client.directory.take(2)).recipients(team.id, 1, emptySet()).isEmpty())
        store.dispatch(Action.MessageGroup(team.id))
        runCurrent()
        assertEquals(Screen.Directory, store.state.value.screen)
        assertEquals(client.directory.drop(1), store.state.value.recipients)
        assertNull(store.groups.state.value.path)
        assertEquals(0, client.sends)
        job.cancelAndJoin()
    }

    @Test fun `typing starts only after permission and stops on idle, privacy changes and pause`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        val sync = store.startRefreshing()
        runCurrent()
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.Typing())
        runCurrent()
        assertTrue(client.indicators.isEmpty())
        client.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true)),
            Change.PrivacySettings(mapOf(Privacy.ChannelTyping to true), TypingTiming(1000, 800, 2000, true))))
        runCurrent()
        val target = TypingTarget(first)
        store.dispatch(Action.Typing())
        advanceTimeBy(600)
        store.dispatch(Action.Typing())
        advanceTimeBy(801)
        assertEquals(listOf(target to true, target to true, target to false), client.indicators)
        client.linked = first
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        store.dispatch(Action.Typing(3))
        runCurrent()
        client.updates.emit(setOf(Change.PrivacySettings(mapOf(Privacy.ChannelTyping to false))))
        runCurrent()
        store.dispatch(Action.CloseInspection)
        store.dispatch(Action.Typing())
        advanceTimeBy(2000)
        assertEquals(listOf(TypingTarget(first, 3) to true, TypingTarget(first, 3) to false), client.indicators.drop(3))
        client.fail = true
        store.typing.setPrivacy(Privacy.ChannelTyping, true)
        runCurrent()
        assertEquals(Problem.Network, store.typing.privacy.value.problem)
        assertEquals(false, store.typing.privacy.value.settings[Privacy.ChannelTyping])
        client.fail = false
        store.typing.setPrivacy(Privacy.ChannelTyping, true)
        runCurrent()
        store.dispatch(Action.Typing())
        runCurrent()
        sync.cancelAndJoin()
        runCurrent()
        assertEquals(listOf(target to true, target to false), client.indicators.takeLast(2))
        assertEquals("draft", store.state.value.draft)
    }

    @Test fun `typing expiry is per sender and message and does not reload the transcript`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.PrivacySettings(mapOf(Privacy.ReceiveTyping to true), TypingTiming())))
        advanceUntilIdle()
        val before = client.fetches
        val person = Typist(first.key, 2)
        val editor = Typist(first.key, 2, 3)
        client.updates.emit(setOf(Change.Typing(mapOf(person to true, editor to true, Typist(first.key, 1) to true))))
        advanceTimeBy(10_000)
        assertEquals(setOf(person, editor), store.typing.active.value)
        client.updates.emit(setOf(Change.Typing(mapOf(editor to true))))
        advanceTimeBy(5001)
        assertEquals(setOf(editor), store.typing.active.value)
        client.updates.emit(setOf(Change.Typing(mapOf(editor to false))))
        runCurrent()
        assertTrue(store.typing.active.value.isEmpty())
        assertEquals(before, client.fetches)
        sync.cancelAndJoin()
    }

    @Test fun `profile activity survives offline expiry and follows only newer active reports in this queue`() = runTest {
        val client = Client()
        val availability = Availability(client, this) { currentTime / 1000 }
        val profile = Profile(Person(2, "Maya"), accountKind = AccountKind.Human)
        fun observe(source: Availability) = requireNotNull(source.lastActive(profile, profile.accountKind, PrivacyState()))
        val page = PresencePage(mapOf(2L to LastSeen(800, 900)), 1000, 7)
        availability.apply(setOf(Change.Registered, Change.PresenceStart(PresenceConfig(page, 60, 30))))
        assertEquals(Presence.Offline, availability.state.value.presence(2))
        assertEquals(800L, observe(availability).first())
        assertNull(observe(Availability(Client(), this)).first())

        val times = mutableListOf<Long?>()
        val watch = launch { observe(availability).collect { times.add(it) } }
        runCurrent() // First incremental poll reports active at 980, idle at 1000.
        assertEquals(listOf(980L), times)
        fun event(time: LastSeen) = availability.apply(setOf(Change.Online(mapOf(2L to time))))
        event(LastSeen(995, 1000))
        runCurrent()
        event(LastSeen(990, 1000))
        advanceTimeBy(31_000)
        assertEquals(Presence.Offline, availability.state.value.presence(2))
        event(LastSeen(idle = 1031))
        runCurrent()
        assertEquals(Presence.Idle, availability.state.value.presence(2))
        assertEquals(listOf(980L, 995L), times)
        event(LastSeen(1032, 1032)) // One second ahead of the rounded server clock.
        runCurrent()
        assertEquals(listOf(7L to false), client.polls)
        availability.apply(setOf(Change.Registered))
        event(LastSeen(1031, 1031))
        runCurrent()
        assertEquals(listOf(980L, 995L, 1032L, null), times)
        watch.cancelAndJoin()
    }

    @Test fun `profile activity requires an identified active human and visible presence on self`() = runTest {
        val client = Client()
        val availability = Availability(client, this) { currentTime / 1000 }
        val page = PresencePage(mapOf(1L to LastSeen(999), 2L to LastSeen(980), 3L to LastSeen(idle = 999),
            4L to LastSeen(-1), 5L to LastSeen(1100)), 1000, 7)
        availability.apply(setOf(Change.Registered, Change.PresenceStart(PresenceConfig(page, 60, 30))))
        val human = Profile(Person(2, "Maya"), accountKind = AccountKind.Human)
        val hidden = PrivacyState(mapOf(Privacy.Presence to false))
        suspend fun time(profile: Profile, privacy: PrivacyState = hidden) =
            availability.lastActive(profile, profile.accountKind, privacy)?.first()
        assertEquals(980L, time(human))
        assertNull(time(human.copy(accountKind = AccountKind.Bot)))
        assertNull(time(human.copy(role = UserRole.Bot)))
        assertNull(time(human.copy(accountKind = null, role = UserRole.Member)))
        assertNull(time(human.copy(imported = true)))
        assertNull(time(human.copy(active = false)))
        for (id in 3L..6L) assertNull(time(human.copy(person = Person(id, "Other"))))
        val self = human.copy(person = client.me)
        assertNull(time(self))
        assertNull(time(self, PrivacyState()))
        assertEquals(999L, time(self, PrivacyState(mapOf(Privacy.Presence to true))))
        availability.apply(setOf(Change.Disconnected))
        assertNull(time(human))
    }

    @Test fun `presence ages using server time even during failed polls and stops on pause`() = runTest {
        val client = Client()
        val availability = Availability(client, this) { currentTime / 1000 }
        val page = PresencePage(mapOf(3L to LastSeen(998, 999)), 1000, 7)
        availability.interaction()
        availability.apply(setOf(Change.Registered, Change.PresenceStart(PresenceConfig(page, 15, 30))))
        runCurrent()
        assertEquals(Presence.Active, availability.state.value.presence(2))
        assertEquals(Presence.Active, availability.state.value.presence(3))
        client.fail = true
        advanceTimeBy(11_000)
        assertEquals(Presence.Idle, availability.state.value.presence(2))
        availability.apply(setOf(Change.Online(mapOf(3L to LastSeen(1011, 1011)))))
        advanceTimeBy(20_000)
        assertEquals(Presence.Offline, availability.state.value.presence(2))
        assertEquals(Presence.Active, availability.state.value.presence(3))
        availability.reset()
        advanceTimeBy(60_000)
        assertEquals(listOf(7L to true, 8L to false, 8L to false), client.polls)
        assertNull(availability.state.value.presence(3))
    }

    @Test fun `sender emoji change and clear on visible rows without requesting message history`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val art = Emoji("art", "1f3a8")
        val custom = Emoji("art", "42", "realm_emoji")
        fun change(value: UserStatus) = Change.Statuses(mapOf(client.me.id to value))
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), change(UserStatus("Drawing", art))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val requests = client.fetches
        val rows = store.state.value.transcriptMessages()
        fun emoji() = store.state.value.senderDetails(rows.first(), client.organization, store.availability.state.value.statuses).emoji
        assertEquals(art, emoji())
        for (status in listOf(UserStatus(emoji = custom), UserStatus("Text only"), UserStatus(emoji = art), UserStatus())) {
            client.updates.emit(setOf(change(status)))
            advanceUntilIdle()
            assertEquals(status.emoji, emoji())
            assertSame(rows, store.state.value.transcriptMessages())
            assertEquals(requests, client.fetches)
        }
        sync.cancelAndJoin()
    }

    @Test fun `a preset replaces both status fields locally and only an explicit save submits the edited pair`() = runTest {
        val writes = mutableListOf<UserStatus>()
        val client = object : ChatClient by Client() {
            override suspend fun setStatus(status: UserStatus) {
                writes.add(status)
                if (writes.size == 1) throw ChatFailure(Problem.Network)
            }
        }
        val availability = Availability(client, this)
        val original = UserStatus("Back soon", Emoji("calendar", "42", "realm_emoji"))
        val meeting = UserStatus("En una reunión", Emoji("calendar", "1f4c5"))
        availability.apply(setOf(Change.Statuses(mapOf(client.me.id to original))))
        availability.open()
        availability.change(meeting)
        assertEquals(meeting, availability.editor.value?.input)
        availability.close()
        availability.open()
        assertEquals(original, availability.editor.value?.input)
        availability.change(meeting)
        val edited = meeting.copy(text = "En una reunión hasta las 12")
        availability.change(edited)
        runCurrent()
        assertTrue(writes.isEmpty())
        availability.save()
        availability.change(UserStatus())
        availability.close()
        availability.save()
        assertEquals(StatusEditor(edited, saving = true), availability.editor.value)
        runCurrent()
        assertEquals(listOf(edited), writes)
        assertEquals(StatusEditor(edited, problem = Problem.Network), availability.editor.value)
        assertEquals(original, availability.state.value.statuses[client.me.id])
        val revised = edited.copy(emoji = Emoji("headphones", "1f3a7"))
        availability.change(revised)
        availability.save()
        runCurrent()
        assertEquals(listOf(edited, revised), writes)
        assertEquals(revised, availability.state.value.statuses[client.me.id])
        assertNull(availability.editor.value)
    }

    @Test fun `status editing preserves local input on remote updates and failed saves and counts code points`() = runTest {
        val client = Client()
        val availability = Availability(client, this)
        availability.open()
        val status = UserStatus("🎨".repeat(60))
        availability.change(status)
        availability.apply(setOf(Change.Statuses(mapOf(1L to UserStatus("Working")))))
        client.fail = true
        availability.save()
        advanceUntilIdle()
        assertEquals(Problem.Network, availability.editor.value?.problem)
        assertEquals(status, availability.editor.value?.input)
        client.fail = false
        availability.save()
        advanceUntilIdle()
        assertEquals(status, availability.state.value.statuses[1])
        assertNull(availability.editor.value)
    }

    @Test fun `rejected actions roll back only local fields across navigation and live updates`() = runTest {
        val source = Client()
        var reject = true
        val client = object : ChatClient by source {
            override suspend fun change(id: Long, change: MessageChange) {
                delay(500)
                if (reject) throw ChatFailure(Problem.Forbidden)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.CanHideLinkPreviews))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val before = source.fetches
        fun row() = store.state.value.messages.single { it.id == 3L }
        fun change(value: MessageChange) = store.dispatch(Action.ChangeMessage(3, value))
        suspend fun event(vararg updates: MessageUpdate) {
            source.updates.emit(setOf(Change.History, Change.MessageUpdates(updates.toList())))
            runCurrent()
        }
        val emoji = Emoji("tada", "1f389")
        val remote = Reaction(emoji, 2)
        change(MessageChange.React(emoji, true))
        assertEquals(listOf(Reaction(emoji, 1)), row().reactions)
        store.dispatch(Action.Back)
        event(MessageUpdate.React(3, remote, true))
        assertEquals(2, row().reactions.size)
        advanceUntilIdle()
        assertEquals(listOf(remote), row().reactions)
        store.dispatch(Action.Open(first))
        assertEquals(listOf(remote), row().reactions)
        change(MessageChange.Star(true))
        assertTrue(row().starred)
        event(MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Starred, true))
        advanceUntilIdle()
        assertTrue(row().starred)
        change(MessageChange.Collapse(true))
        assertTrue(row().collapsed)
        advanceUntilIdle()
        assertFalse(row().collapsed)
        reject = false
        change(MessageChange.HidePreviews(true))
        assertTrue(row().previewsHidden)
        advanceUntilIdle()
        store.dispatch(Action.Back)
        assertTrue(row().previewsHidden)
        assertEquals(before, source.fetches)
        sync.cancelAndJoin()
    }

    @Test fun `actions on different rows finish independently without dismissing a newer inspection`() = runTest {
        val source = Client()
        val requests = mutableListOf<Long>()
        val client = object : ChatClient by source {
            override suspend fun change(id: Long, change: MessageChange) {
                requests += id
                if (id == 2L) { delay(500); throw ChatFailure(Problem.Forbidden) }
                delay(200)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.StarCount(7), Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val emoji = Emoji("tada", "1f389")
        store.dispatch(Action.ChangeMessage(2, MessageChange.Star(true)))
        store.dispatch(Action.ChangeMessage(2, MessageChange.Collapse(true)))
        store.dispatch(Action.ChangeMessage(3, MessageChange.React(emoji, true)))
        assertEquals(8, store.state.value.starCount)
        assertEquals(setOf(2L, 3L), store.state.value.updating)
        assertTrue(store.state.value.messages.first().starred)
        assertFalse(store.state.value.messages.first().collapsed)
        assertEquals(emoji, store.state.value.messages.last().reactions.single().emoji)
        store.dispatch(Action.Inspect(3, Detail.Source))
        advanceTimeBy(250)
        assertEquals(listOf(2L, 3L), requests)
        assertEquals(setOf(2L), store.state.value.updating)
        assertEquals(Detail.Source, store.state.value.inspection?.detail)
        advanceUntilIdle()
        assertTrue(store.state.value.updating.isEmpty())
        assertEquals(7, store.state.value.starCount)
        assertFalse(store.state.value.messages.first().starred)
        assertEquals(emoji, store.state.value.messages.last().reactions.single().emoji)
        assertEquals(Detail.Source, store.state.value.inspection?.detail)
        sync.cancelAndJoin()
    }

    @Test fun `star totals follow concurrent requests and never count the same queue confirmation twice`() = runTest {
        val source = Client()
        val client = object : ChatClient by source {
            override suspend fun change(id: Long, change: MessageChange) { delay(500) }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.StarCount(7), Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        for (id in 2L..3L) store.dispatch(Action.ChangeMessage(id, MessageChange.Star(true)))
        assertEquals(9, store.state.value.starCount)
        suspend fun star(id: Long, total: Int) {
            val flag = MessageUpdate.Flags(setOf(id), MessageUpdate.Flag.Starred, true)
            source.updates.emit(setOf(Change.History, Change.StarCount(total), Change.MessageUpdates(listOf(flag))))
            runCurrent()
        }
        star(2, 8)
        assertEquals(9, store.state.value.starCount)
        store.dispatch(Action.Back)
        assertEquals(9, store.state.value.starCount)
        advanceUntilIdle()
        assertEquals(9, store.state.value.starCount)
        star(3, 9)
        assertEquals(9, store.state.value.starCount)
        store.dispatch(Action.Open(first))
        assertTrue(store.state.value.messages.all { it.starred })
        sync.cancelAndJoin()
    }

    @Test fun `alerts follow confirmed local reads and live read or delete batches without relying on loaded rows`() = runTest {
        val source = Client()
        val cleared = mutableListOf<AlertRemoval>()
        val store = WorkspaceStore(source, this, clearAlerts = { cleared += it })
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        source.fail = true
        store.dispatch(Action.Read(3)); advanceUntilIdle()
        assertTrue(cleared.isEmpty())
        source.fail = false
        store.dispatch(Action.Seen(listOf(3))); runCurrent()
        assertTrue(cleared.isEmpty())
        advanceUntilIdle()
        assertEquals(listOf(AlertRemoval(setOf(3))), cleared)
        val read = MessageUpdate.Flags(setOf(87), MessageUpdate.Flag.Read, true)
        source.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(read.copy(enabled = false),
            read.copy(flag = MessageUpdate.Flag.Starred)))))
        source.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(read))))
        source.updates.emit(setOf(Change.History, Change.ReadFlags(listOf(read.copy(ids = setOf(42)))),
            Change.MessageLinks(listOf(LinkUpdate(listOf(11, 12), deleted = true), LinkUpdate(listOf(13), edited = 13)))))
        val arrival = MessageUpdate.New(Message(88, Person(2, "Robin"), first, 99, "Example", true))
        source.updates.emit(setOf(Change.History, Change.NewMessage,
            Change.MessageUpdates(listOf(read.copy(ids = emptySet(), all = true), arrival))))
        advanceUntilIdle()
        assertEquals(listOf(AlertRemoval(setOf(3)), AlertRemoval(setOf(87)), AlertRemoval(setOf(11, 12, 42)),
            AlertRemoval(all = true, afterAll = setOf(88))), cleared)
        assertTrue(cleared.last().matches(AlertTarget(87, null)))
        assertFalse(cleared.last().matches(AlertTarget(88, null)))
        sync.cancelAndJoin()
    }

    @Test fun `a page started before confirmed writes cannot undo their flags or reactions`() = runTest {
        val source = Client()
        val store = WorkspaceStore(source, this)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val previous = store.state.value.messages
        source.pageFor = { _, _ -> delay(800); Page(previous, true) }
        store.dispatch(Action.Refresh); runCurrent()
        store.dispatch(Action.ChangeMessage(2, MessageChange.Star(true)))
        val emoji = Emoji("tada", "1f389")
        store.dispatch(Action.ChangeMessage(3, MessageChange.React(emoji, true)))
        store.dispatch(Action.Read(3))
        advanceUntilIdle()
        assertTrue(store.state.value.messages.first().starred)
        assertEquals(emoji, store.state.value.messages.last().reactions.single().emoji)
        assertFalse(store.state.value.messages.last().unread)
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(previous, store.state.value.messages)
    }

    @Test fun `unread totals and exact anchors change before HTTP and roll back over new arrivals after Back`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val other = UnreadRevision(listOf(6L)).row(second)
        fun snapshot(ids: List<Long>) = Change.Unreads(listOf(UnreadRevision(ids, setOf(3L)).row(first), other), incomplete = true)
        val initial = snapshot(listOf(3, 5, 9))
        client.updates.emit(setOf(Change.Registered, initial, Change.Subscriptions(listOf(Subscription(channel))),
            Change.Preferences(emptyMap(), featureLevel = 530)))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        fun inbox() = requireNotNull(store.state.value.inbox(client.me))
        client.fail = true
        store.dispatch(Action.Read(3))
        assertTrue(client.read.isEmpty())
        assertEquals(3, inbox().total)
        assertEquals(0, inbox().mentions)
        assertEquals(5L, inbox().conversations.getValue(first.key).first)
        val review = store.state.value.endRead(530)
        store.dispatch(Action.Edit("draft"))
        assertEquals(review, store.state.value.endRead(530))
        store.dispatch(Action.Back)
        assertEquals(3, store.state.value.channelCounters(inbox(), null).getValue(channel.id).count)
        assertEquals(2, store.state.value.recentRows(1, "").single().count?.count)
        val latest = snapshot(listOf(3, 5, 9, 14))
        client.updates.emit(setOf(latest)); runCurrent()
        assertEquals(4, inbox().total)
        assertEquals(14L, inbox().conversations.getValue(first.key).last)
        assertTrue(inbox().incomplete)
        advanceUntilIdle()
        assertEquals(5, inbox().total)
        assertEquals(1, inbox().mentions)
        assertEquals(3L, inbox().conversations.getValue(first.key).first)
        assertSame(latest, store.state.value.unreads)
        assertEquals(3, initial.rows.first().count)
        sync.cancelAndJoin()
    }

    @Test fun `pending reads skip an empty conversation in next unread and confirmations never double count`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val other = UnreadRevision(listOf(10L)).row(second)
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))),
            Change.Unreads(listOf(other, UnreadRevision(listOf(3L), setOf(3L)).row(first)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Read(3))
        store.dispatch(Action.Back)
        assertEquals(listOf(other), store.state.value.unreads?.rows)
        store.dispatch(Action.NextUnread(UnreadKind.Any))
        assertEquals(Screen.Thread(second, firstUnread = true), store.state.value.screen)
        val incoming = UnreadRevision(listOf(11L)).row(first)
        val flags = MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Read, true)
        val updated = Change.Unreads(listOf(incoming, other))
        client.updates.emit(setOf(updated, Change.History, Change.MessageUpdates(listOf(flags))))
        advanceUntilIdle()
        assertSame(updated, store.state.value.unreads)
        assertEquals(2, store.state.value.inbox(client.me)?.total)
        sync.cancelAndJoin()
    }

    @Test fun `mark unread restores wildcard mentions immediately and a failed request removes only its own count`() = runTest {
        val source = Client()
        source.pageFor = { _, _ -> Page(listOf(Message(7, source.me, first, 1, "hello", false, wildcardMentioned = true)), true) }
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun change(id: Long, change: MessageChange) {
                delay(100)
                if (source.fail) throw ChatFailure(Problem.Forbidden)
            }
        }, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.Unreads(emptyList())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        fun row() = store.state.value.topicUnread(first)
        source.fail = true
        store.dispatch(Action.ChangeMessage(7, MessageChange.Unread))
        assertEquals(1, row()?.mentions)
        val other = UnreadRevision(listOf(12L)).row(first)
        source.updates.emit(setOf(Change.Unreads(listOf(other))))
        runCurrent()
        assertEquals(2, row()?.count)
        assertEquals(7L, row()?.first)
        advanceUntilIdle()
        assertSame(other, row())
        source.fail = false
        store.dispatch(Action.ChangeMessage(7, MessageChange.Unread)); advanceUntilIdle()
        assertEquals(2, row()?.count)
        assertEquals(1, row()?.mentions)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        sync.cancelAndJoin()
    }

    @Test fun `read acknowledgements cannot erase an explicit unread waiting behind them`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))),
            Change.Unreads(listOf(UnreadRevision(listOf(3L)).row(first)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Read(3))
        assertNull(store.state.value.topicUnread(first))
        store.dispatch(Action.ChangeMessage(3, MessageChange.Unread))
        val flag = MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Read, true)
        client.updates.emit(setOf(Change.Unreads(emptyList()), Change.MessageUpdates(listOf(flag)), Change.History))
        runCurrent()
        assertEquals(1, store.state.value.topicUnread(first)?.count)
        assertTrue(store.state.value.messages.last().unread)
        advanceUntilIdle()
        assertEquals(1, store.state.value.topicUnread(first)?.count)
        assertTrue(client.read.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `interior and endpoint reads preserve exact mention membership and ordering across delayed polls`() = runTest {
        val source = Client()
        source.pageFor = { _, _ -> Page(listOf(3L, 4L, 7L, 9L).map {
            Message(it, source.me, first, it, "sample", true, mentioned = it == 7L)
        }, true) }
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing()
        runCurrent()
        val other = UnreadRevision(listOf(8L)).row(second)
        val firstRow = UnreadRevision(listOf(3L, 7L, 9L), setOf(7L)).row(first)
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))),
            Change.Unreads(listOf(firstRow, other))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Read(4)) // Not in the index, despite falling between its endpoints.
        assertSame(firstRow, store.state.value.topicUnread(first))
        store.dispatch(Action.Read(7))
        val middle = requireNotNull(store.state.value.topicUnread(first))
        assertEquals(2, middle.count)
        assertEquals(0, middle.mentions)
        assertNotSame(firstRow.revision, middle.revision)
        store.dispatch(Action.Read(9))
        assertEquals(listOf(8L, 3L), store.state.value.unreads?.rows?.map { it.last })
        advanceUntilIdle()
        val stale = UnreadRevision(listOf(3L, 7L, 9L, 11L), setOf(7L, 11L)).row(first)
        source.updates.emit(setOf(Change.Unreads(listOf(stale, other))))
        runCurrent()
        assertEquals(2, store.state.value.topicUnread(first)?.count)
        assertEquals(1, store.state.value.topicUnread(first)?.mentions)
        val newest = UnreadRevision(listOf(3L, 7L, 11L), setOf(7L, 11L)).row(first)
        source.updates.emit(setOf(Change.Unreads(listOf(newest, other)), Change.ReadFlags(listOf(
            MessageUpdate.Flags(setOf(7, 9), MessageUpdate.Flag.Read, true),
            MessageUpdate.Flags(setOf(7), MessageUpdate.Flag.Read, false)))))
        runCurrent()
        assertSame(newest, store.state.value.topicUnread(first))
        assertTrue(store.state.value.messages.single { it.id == 7L }.unread)
        sync.cancelAndJoin()
    }

    @Test fun `a mixed unread event supersedes a pending read even during an older page request`() = runTest {
        val source = Client()
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing()
        runCurrent()
        val snapshot = Change.Unreads(listOf(UnreadRevision(listOf(3L)).row(first)))
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), snapshot))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Read(3))
        source.pageFor = { _, _ -> delay(250); Page(listOf(Message(3, source.me, first, 3, "sample", false)), true) }
        store.dispatch(Action.Refresh); runCurrent()
        source.updates.emit(setOf(snapshot, Change.ReadFlags(listOf(MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Read, false)))))
        advanceTimeBy(150)
        assertEquals(listOf(3L), source.read)
        assertEquals(1, store.state.value.topicUnread(first)?.count)
        advanceUntilIdle()
        assertTrue(store.state.value.messages.single().unread)
        assertSame(snapshot, store.state.value.unreads)
        sync.cancelAndJoin()
    }

    @Test fun `both HTTP confirmations can precede the echo of the first automatic read`() = runTest {
        val source = Client()
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing()
        runCurrent()
        val snapshot = Change.Unreads(listOf(UnreadRevision(listOf(3L)).row(first)))
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), snapshot))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Read(3))
        store.dispatch(Action.ChangeMessage(3, MessageChange.Unread))
        advanceUntilIdle()
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        suspend fun event(read: Boolean) {
            val flags = MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Read, read)
            source.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(flags)),
                if (read) Change.Unreads(emptyList()) else snapshot))
            advanceUntilIdle()
        }
        event(true)
        assertEquals(1, store.state.value.topicUnread(first)?.count)
        assertTrue(store.state.value.messages.last().unread)
        event(false)
        assertSame(snapshot, store.state.value.unreads)
        event(true)
        assertNull(store.state.value.topicUnread(first))
        assertFalse(store.state.value.messages.last().unread)
        sync.cancelAndJoin()
    }

    @Test fun `a later unread event takes precedence over delayed read success`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Read(3))
        assertFalse(store.state.value.messages.last().unread)
        val unread = MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Read, false)
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(unread))))
        advanceUntilIdle()
        assertTrue(store.state.value.messages.last().unread)
        assertEquals(listOf(3L), client.read)
        sync.cancelAndJoin()
    }

    @Test fun `visible chats load once while browsing and a tap shares the active request and its events`() = runTest {
        val client = Client()
        val direct = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me)
        val topic = Message(10, client.me, first, 101, "Latest", true)
        val rows = listOf(topic, topic.copy(id = 11, conversation = direct), topic.copy(id = 12, conversation = second))
        val reads = mutableListOf<String>()
        client.pageFor = { feed, position ->
            assertEquals(Position.Latest, position)
            if (feed is Feed.Chat) {
                reads.add(feed.conversation.key)
                delay(500)
                Page(rows.filter { it.conversation.key == feed.conversation.key }, true)
            } else Page(rows, true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        val visit = store.state.value.visit
        val visible = listOf(first to 10L, direct to 11L, first to 10L)
        repeat(10) { store.prefetch(visit, visible) }
        // All of this DM's history is already in Recent. A topic can have earlier shared history.
        assertEquals(listOf(first.key), reads)
        assertTrue(client.read.isEmpty())
        assertFalse(store.state.value.loading)
        store.dispatch(Action.Open(first)); assertFalse(store.state.value.loading)
        store.dispatch(Action.Back)
        launch { store.prefetch(store.state.value.visit, listOf(second to 12L, first to 10L)) }
        runCurrent()
        assertEquals(listOf(first.key, second.key), reads)
        val arrival = topic.copy(id = 13, conversation = second)
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(arrival),
            MessageUpdate.Flags(setOf(12L), MessageUpdate.Flag.Read, true)))))
        runCurrent()
        store.dispatch(Action.Open(second)); store.dispatch(Action.Edit("Keep this"))
        advanceUntilIdle()
        assertEquals(listOf(first.key, second.key), reads)
        assertEquals(listOf(12L to false, 13L to true), store.state.value.messages.map { it.id to it.unread })
        assertEquals("Keep this", store.state.value.draft)
        assertTrue(client.read.isEmpty())
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(3, reads.size)
        sync.cancelAndJoin()
    }

    @Test fun `Inbox prepares visible unread windows once and a tap shares the active request without marking read`() = runTest {
        val client = Client()
        val dm = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me)
        val topic = Message(10, client.me, first, 101, "Older", true)
        val direct = topic.copy(id = 12, conversation = dm)
        val requests = mutableListOf<String>()
        client.pageFor = { feed, position ->
            if (feed is Feed.Chat) {
                assertEquals(Position.FirstUnread, position)
                requests += feed.conversation.key
                delay(500)
                if (feed.conversation.key == first.key) Page(listOf(topic.copy(id = 9, unread = false), topic), false, false, 10)
                else Page(listOf(direct), true, anchor = 12)
            } else Page(listOf(topic, direct), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val index = Change.Unreads(listOf(UnreadRow(first, 10, 10, 1, 0), UnreadRow(dm, 12, 12, 1, 0)))
        client.updates.emit(setOf(Change.Registered, index, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.openView(NavigationView("inbox", true)); advanceUntilIdle()
        val visit = store.state.value.visit
        repeat(10) { store.prefetch(visit, listOf(first to 10L, second to 11L)) }
        assertEquals(listOf(first.key), requests)
        assertFalse(store.state.value.loading)
        assertEquals(2, store.state.value.inbox(client.me)?.total)
        store.dispatch(Action.OpenUnread(first.key))
        assertFalse(store.state.value.loading)
        assertTrue(store.state.value.more); assertTrue(store.state.value.newer)
        assertEquals(10L, store.state.value.feedAnchor)
        store.dispatch(Action.Back); advanceUntilIdle()
        launch { store.prefetch(store.state.value.visit, listOf(dm to 12L)) }; runCurrent()
        store.dispatch(Action.OpenUnread(dm.key)); store.dispatch(Action.Edit("Keep this")); runCurrent()
        val star = MessageUpdate.Flags(setOf(12L), MessageUpdate.Flag.Starred, true)
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(star))))
        advanceUntilIdle()
        assertEquals(listOf(first.key, dm.key), requests)
        assertTrue(store.state.value.messages.single().starred)
        assertEquals(12L, store.state.value.feedAnchor)
        assertEquals("Keep this", store.state.value.draft)
        assertTrue(client.read.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `a changed unread boundary during Inbox prefetch requires a fresh anchor even when tapped`() = runTest {
        val client = Client()
        val one = Message(10, client.me, first, 101, "First", true)
        val two = one.copy(id = 11)
        var requests = 0
        client.pageFor = { feed, position ->
            if (feed !is Feed.Chat) Page(listOf(one, two), true)
            else {
                assertEquals(Position.FirstUnread, position)
                if (++requests == 1) { delay(500); Page(listOf(one, two), true, anchor = 10) }
                else Page(listOf(one.copy(unread = false), two), true, anchor = 11)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val index = Change.Unreads(listOf(UnreadRevision(listOf(10L, 11L)).row(first)))
        client.updates.emit(setOf(Change.Registered, index, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.openView(NavigationView("inbox", true)); advanceUntilIdle()
        launch { store.prefetch(store.state.value.visit, listOf(first to 11L)) }; runCurrent()
        store.dispatch(Action.OpenUnread(first.key)); runCurrent()
        val read = MessageUpdate.Flags(setOf(10L), MessageUpdate.Flag.Read, true)
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(read)), Change.Unreads(listOf(UnreadRow(first, 11, 11, 1, 0)))))
        advanceUntilIdle()
        assertEquals(2, requests)
        assertEquals(11L, store.state.value.feedAnchor)
        assertFalse(store.state.value.messages.first().unread)
        sync.cancelAndJoin()
    }

    @Test fun `first unread checks three rows before reusing a downloaded conversation and rejects a different server anchor`() = runTest {
        val client = Client()
        val rows = (1L..75L).map { Message(it, client.me, first, it, "sample", it >= 50) }
        val limits = mutableListOf<Int>()
        var anchor = 50L
        val api = object : ChatClient by client {
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                if (position == Position.Latest) return Page(rows, true)
                assertEquals(Position.FirstUnread, position)
                limits += limit
                val changed = if (anchor == 50L) rows else rows.map { it.copy(unread = it.id >= anchor) }
                if (limit == 3) return Page(changed.filter { it.id in anchor - 1..anchor + 1 }, false, false, anchor)
                return Page(changed, true, anchor = anchor)
            }
        }
        val store = WorkspaceStore(api, this)
        val sync = store.startRefreshing(); runCurrent()
        val index = Change.Unreads(listOf(UnreadRevision((50L..75L).toList()).row(first)))
        client.updates.emit(setOf(Change.Registered, index, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.FirstUnread); advanceUntilIdle()
        assertEquals(listOf(3), limits)
        assertEquals(50L, store.state.value.feedAnchor)
        assertEquals(rows, store.state.value.messages)
        anchor = 53L
        store.dispatch(Action.FirstUnread); advanceUntilIdle()
        assertEquals(listOf(3, 3, 75), limits)
        assertEquals(53L, store.state.value.feedAnchor)
        assertEquals(53L, store.state.value.messages.first { it.unread }.id)
        sync.cancelAndJoin()
    }

    @Test fun `scroll prefetch ignores stale visits mutes failures and disconnected requests`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()), Change.MutedUsers(setOf(8L))))
        advanceUntilIdle()
        val visit = store.state.value.visit
        val muted = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me)
        val before = client.fetches
        store.prefetch(visit + 1, listOf(first to 3L))
        store.prefetch(visit, listOf(muted to 1L, first.copy(channel = Channel(77, "Unknown")) to 5L, second to 0L))
        assertEquals(before, client.fetches)
        client.pageFor = { _, _ -> throw ChatFailure(Problem.Network) }
        store.prefetch(visit, listOf(first to 3L))
        assertNull(store.state.value.problem)
        var requests = 0
        client.pageFor = { _, _ ->
            requests++
            withContext(NonCancellable) { delay(300) }
            Page(listOf(Message(3, client.me, first, 0, "hello", true)), true)
        }
        launch { store.prefetch(visit, listOf(first to 3L, second to 2L)) }; runCurrent()
        client.updates.emit(setOf(Change.Disconnected)); advanceUntilIdle()
        store.prefetch(visit, listOf(first to 3L))
        assertEquals(1, requests)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertEquals(2, requests)
        sync.cancelAndJoin()
    }

    @Test fun `scrolling from an anchor reuses both sides of a live conversation with no duplicate pages`() = runTest {
        val client = Client()
        val rows = (1L..100).map { Message(it, client.me, first, 0, "hello", true) }
        val positions = mutableListOf<Position>()
        client.pageFor = { feed, position ->
            if (feed is Feed.Chat) positions.add(position)
            when (position) {
                Position.Latest -> Page(rows, true)
                Position.Around(90) -> Page(rows.takeLast(40), false)
                Position.Around(50) -> Page(rows.subList(12, 88), false, newest = false)
                else -> error("unexpected request")
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        for (id in listOf(90L, 50L)) {
            store.dispatch(Action.Back); store.dispatch(Action.Open(first, id)); advanceUntilIdle()
            assertTrue(store.state.value.more)
            store.dispatch(Action.Older); advanceUntilIdle()
            if (id == 50L) {
                assertTrue(store.state.value.newer)
                store.dispatch(Action.Newer); advanceUntilIdle()
            }
            assertEquals(rows, store.state.value.messages)
            assertFalse(store.state.value.more || store.state.value.newer)
        }
        assertEquals(listOf(Position.Latest, Position.Around(90), Position.Around(50)), positions)
        sync.cancelAndJoin()
    }

    @Test fun `adjacent pages require a covered boundary and speculative chats leave visited history intact`() {
        val cache = WorkspaceCache()
        cache.clear(registered = true)
        val rows = (1L..100).map { Message(it, Person(1, "Alex"), first, 0, "hello", true) }
        val feed = Feed.Chat(first)
        val page = Page(rows, true, historyLimited = true)
        cache.rememberLatest(feed, page, cache.revision)
        repeat(40) { n ->
            val chat = first.copy(topic = "Visible $n")
            cache.rememberPreview(chat, Page(rows.map { it.copy(conversation = chat) }, true), cache.revision)
        }
        assertEquals(page, cache.latest(feed))
        val earlier = requireNotNull(cache.adjacent(feed, Position.Before(30), 75))
        assertTrue(earlier.oldest && earlier.historyLimited && !earlier.newest)
        assertEquals(rows.take(29), earlier.messages)
        val later = requireNotNull(cache.adjacent(feed, Position.After(40), 75))
        assertTrue(later.newest && !later.oldest && !later.historyLimited)
        assertEquals(rows.drop(40), later.messages)
        assertNull(cache.adjacent(feed, Position.Before(101), 75))
        assertNull(cache.adjacent(feed, Position.After(100), 75))
        assertNull(cache.adjacent(feed, Position.FirstUnread, 75))
        cache.invalidateMessages()
        assertNull(cache.adjacent(feed, Position.Before(30), 75))
    }

    @Test fun `a live queue serves repeated visits and updates cached and visible rows without new requests`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel, ChannelOptions())))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val before = client.fetches
        store.dispatch(Action.Edit("keep"))
        repeat(5) {
            store.dispatch(Action.Back)
            assertFalse(store.state.value.loading)
            store.dispatch(Action.Open(first))
            assertFalse(store.state.value.loading)
            advanceUntilIdle()
        }
        val reaction = Reaction(Emoji("smile", "1f604"), 2)
        val incoming = Message(4, Person(2, "Sam"), first, 101, "new", true)
        val batch = Change.MessageUpdates(listOf(MessageUpdate.New(incoming), MessageUpdate.React(4, reaction, true),
            MessageUpdate.Flags(setOf(4), MessageUpdate.Flag.Read, true)))
        repeat(2) { client.updates.emit(setOf(Change.NewMessage, Change.History, batch)); advanceUntilIdle() }
        assertEquals("keep", store.state.value.draft)
        for (i in 1..2) {
            val row = store.state.value.messages.single { it.id == 4L }
            assertFalse(row.unread)
            assertEquals(listOf(reaction), row.reactions)
            store.dispatch(Action.Back)
            advanceUntilIdle()
        }
        assertEquals(before, client.fetches)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertEquals(before + 1, client.fetches)
        client.updates.emit(setOf(Change.Disconnected))
        advanceUntilIdle()
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(before + 2, client.fetches)
        sync.cancelAndJoin()
    }

    @Test fun `Direct and channel feeds preview Recent then supply missing rows to unopened conversations`() = runTest {
        val client = Client()
        val dm = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me)
        val other = Conversation.Direct.of(listOf(Person(8, "Theo"), Person(9, "Lee")), client.me)
        val topic = Message(10, client.me, first, 101, "Latest", false)
        val direct = topic.copy(id = 11, conversation = dm)
        val calls = mutableListOf<Feed>()
        client.pageFor = { feed, position ->
            calls += feed
            assertEquals(Position.Latest, position)
            delay(300)
            val rows = when (feed) {
                Feed.Recent -> listOf(topic, direct)
                Feed.Directs -> listOf(direct.copy(id = 2), direct.copy(id = 4, conversation = other), direct)
                is Feed.ChannelHistory -> listOf(topic.copy(id = 3), topic.copy(id = 5, conversation = second), topic)
                is Feed.Chat -> if (feed.conversation.key == dm.key) listOf(direct.copy(id = 1), direct.copy(id = 2), direct)
                    else listOf(topic.copy(id = 3), topic.copy(id = 6), topic)
                else -> error("unexpected feed")
            }
            Page(rows, false)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()), Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        calls.clear()
        fun ids() = store.state.value.messages.map { it.id }
        store.dispatch(Action.Select(Tab.Direct))
        assertEquals(listOf(11L), ids())
        assertTrue(store.state.value.loading)
        assertFalse(store.state.value.more)
        advanceUntilIdle()
        store.dispatch(Action.Open(dm))
        assertEquals(listOf(2L, 11L), ids())
        assertFalse(store.state.value.verifiedEmptyDirect)
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L, 11L), ids())
        store.dispatch(Action.OpenFeed(channel))
        assertEquals(listOf(10L), ids())
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        assertEquals(listOf(3L, 10L), ids())
        assertTrue(store.state.value.loading)
        val arrival = MessageUpdate.New(topic.copy(id = 12))
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(arrival))))
        advanceUntilIdle()
        assertEquals(listOf(3L, 6L, 10L, 12L), ids())
        assertTrue(store.state.value.more)
        store.dispatch(Action.Back); store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertEquals(listOf(3L, 6L, 10L, 12L), ids())
        assertEquals(listOf(Feed.Directs, Feed.Chat(dm), Feed.ChannelHistory(channel), Feed.Chat(first)), calls)
        sync.cancelAndJoin()
    }

    @Test fun `a complete channel feed opens unseen topics and lookup with pre-subscription messages and no history requests`() = runTest {
        val client = Client()
        val row = Message(10, Person(2, "Sam"), first, 101, "Latest", true)
        val prior = row.copy(id = 3, conversation = first.copy(topic = "INBOX"), unread = false)
        val other = row.copy(id = 5, conversation = second)
        val calls = mutableListOf<Pair<Feed, Position>>()
        client.pageFor = { feed, position ->
            calls += feed to position
            when (feed) {
                Feed.Recent -> Page(listOf(other, row), true)
                Feed.ChannelHistory(channel) -> Page(listOf(prior, other, row), true, historyLimited = true)
                Feed.Chat(first) -> Page(listOf(prior, row), true)
                else -> error("unexpected feed")
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()), Change.MutedUsers(emptySet())))
        advanceUntilIdle(); calls.clear()
        store.dispatch(Action.OpenFeed(channel)); advanceUntilIdle()
        assertEquals(listOf(Feed.ChannelHistory(channel) to Position.Latest), calls)
        calls.clear()
        store.dispatch(Action.Open(first, row.id))
        assertEquals(Screen.Thread(first, row.id), store.state.value.screen)
        assertEquals(listOf(prior, row), store.state.value.messages)
        assertFalse(store.state.value.loading || store.state.value.more)
        assertTrue(store.state.value.historyLimited)
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.Back)
        assertEquals(row.id, store.state.value.feedAnchor)
        store.dispatch(Action.Open(second))
        assertFalse(store.state.value.loading)
        assertEquals(listOf(other), store.state.value.messages)
        store.lookup.open(); store.lookup.read(row)
        val lookup = requireNotNull(store.lookup.state.value)
        assertEquals(listOf(prior, row), lookup.messages)
        assertTrue(lookup.limited && !lookup.loading)
        store.lookup.close()
        val arrival = row.copy(id = 11)
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(arrival),
            MessageUpdate.Flags(setOf(10), MessageUpdate.Flag.Starred, true)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertEquals(listOf(prior, row.copy(starred = true), arrival), store.state.value.messages)
        assertEquals("draft", store.state.value.draft)
        assertTrue(calls.isEmpty())
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(listOf(Feed.Chat(first) to Position.Latest), calls)
        sync.cancelAndJoin()
    }

    @Test fun `channel reuse respects partial history exact anchors and the selected topic boundary`() {
        val cache = WorkspaceCache()
        val subscriptions = listOf(Subscription(channel))
        cache.invalidate(setOf(Change.Registered, Change.Subscriptions(subscriptions)))
        val state = Workspace(screen = Screen.Thread(first), subscriptions = subscriptions.associateBy { it.channel.id }, mutesLoaded = true)
        val rows = List(75) { Message(10L + it, Person(2, "Sam"), first, 101, "old", false) }
        val unrelated = rows.first().copy(id = 1, conversation = second)
        val feed = Feed.ChannelHistory(channel)
        cache.rememberLatest(feed, Page(listOf(unrelated) + rows.drop(1), false), cache.revision)
        assertNull(cache.restore(state, Landing.Newest))
        cache.rememberLatest(feed, Page(listOf(unrelated) + rows, false), cache.revision)
        val page = requireNotNull(cache.restore(state, Landing.Newest))
        assertTrue(page.more); assertEquals(rows, page.messages)
        assertNull(cache.restore(state.copy(messages = listOf(rows.first().copy(id = 2))), Landing.Newest))
        assertNull(cache.restore(state.copy(screen = Screen.Thread(first, firstUnread = true)), Landing.Newest))
        assertNull(cache.restore(state.copy(screen = Screen.Thread(first, 70)), Landing.Newest))
        assertNull(cache.around(rows[36], state))
        val hit = rows[37].copy(match = SearchMatch("<b>old</b>", null))
        assertEquals(rows, cache.around(hit, state)?.messages)
        assertNull(cache.around(hit.copy(html = "different"), state))
        assertNull(cache.context(hit)); assertNull(cache.before(first, 80, 10))
        assertNull(cache.latest(Feed.Chat(first)))
    }

    @Test fun `stale channel membership topic aliases moves and conflicting snapshots require server history`() {
        val cache = WorkspaceCache()
        val subscriptions = listOf(Subscription(channel))
        cache.invalidate(setOf(Change.Registered, Change.Subscriptions(subscriptions)))
        val state = Workspace(screen = Screen.Thread(first), subscriptions = subscriptions.associateBy { it.channel.id }, mutesLoaded = true)
        val row = Message(10, Person(2, "Sam"), first, 101, "latest", false)
        val feed = Feed.ChannelHistory(channel)
        fun restore(value: Workspace = state) = cache.restore(value, Landing.Newest)
        cache.rememberLatest(feed, Page(listOf(row), true), cache.revision)
        assertNotNull(restore())
        assertNull(restore(state.copy(subscriptions = emptyMap())))
        assertNull(restore(state.copy(mutesLoaded = false)))
        assertNull(restore(state.copy(topicRules = TopicRules(emptyLabel = first.topic))))
        assertNull(restore(state.copy(screen = Screen.Thread(second))))
        val move = TopicMove(first.key, channel.id, second.topic, 10, MoveRange.EntireTopic)
        assertNull(restore(state.copy(topicMoves = mapOf(first.key to move))))
        for (conflict in listOf(row.copy(id = 11), row.copy(html = "edited"), row.copy(collapsed = true))) {
            cache.rememberLatest(Feed.Recent, Page(listOf(conflict), true), cache.revision)
            assertNull(restore())
        }
        cache.rememberLatest(Feed.Recent, Page(listOf(row), true), cache.revision)
        assertNotNull(restore())
        cache.remember(state.copy(screen = Screen.Topics(channel), topics = listOf(Topic("INBOX", 11))), cache.revision)
        assertNull(restore())
        cache.invalidate(setOf(Change.Disconnected)); assertNull(restore())
    }

    @Test fun `Direct and existing DM windows reuse complete Recent including live updates and composer lookup`() = runTest {
        val client = Client()
        val sam = Person(2, "Sam")
        val lee = Person(3, "Lee")
        val dm = Conversation.Direct.of(listOf(sam), client.me)
        val group = Conversation.Direct.of(listOf(lee, sam), client.me)
        val one = Message(10, sam, dm, 101, "Latest", true)
        val two = one.copy(id = 11, conversation = group)
        val topic = one.copy(id = 12, conversation = first)
        val three = one.copy(id = 13)
        val calls = mutableListOf<Pair<Feed, Position>>()
        client.pageFor = { feed, position ->
            calls += feed to position
            when (feed) {
                Feed.Recent -> Page(listOf(one, two, topic), true)
                Feed.Chat(dm) -> Page(listOf(one, three), true)
                else -> error("unexpected feed")
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()), Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        calls.clear()
        fun expect(vararg ids: Long) {
            assertEquals(ids.toList(), store.state.value.messages.map { it.id })
            assertFalse(store.state.value.loading)
            assertFalse(store.state.value.more)
        }
        store.dispatch(Action.Select(Tab.Direct))
        expect(10, 11)
        store.dispatch(Action.Open(group))
        expect(11)
        store.dispatch(Action.Edit("Draft"))
        store.lookup.open()
        store.lookup.read(one)
        assertEquals(listOf(one), store.lookup.state.value!!.messages)
        assertFalse(store.lookup.state.value!!.loading)
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(three),
            MessageUpdate.Flags(setOf(10), MessageUpdate.Flag.Read, true)))))
        advanceUntilIdle()
        assertEquals(listOf(10L, 13L), store.lookup.state.value!!.messages.map { it.id })
        store.lookup.close()
        assertEquals("Draft", store.state.value.draft)
        store.dispatch(Action.Back)
        expect(10, 11, 13)
        store.dispatch(Action.Open(dm))
        expect(10, 13)
        assertFalse(store.state.value.messages.first().unread)
        advanceUntilIdle()
        assertTrue(calls.isEmpty())
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(listOf(Feed.Chat(dm) to Position.Latest), calls)
        sync.cancelAndJoin()
    }

    @Test fun `a full Direct window can supply a DM and keeps the raw pagination anchor`() = runTest {
        val client = Client()
        val dm = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me)
        val one = Message(10, client.me, dm, 101, "Latest", true)
        val rows = List(75) { one.copy(id = it + 10L) }
        val calls = mutableListOf<Pair<Feed, Position>>()
        client.pageFor = { feed, position ->
            calls += feed to position
            when (feed) {
                Feed.Recent -> Page(rows.takeLast(1), false)
                Feed.Directs -> Page(rows, false)
                Feed.Chat(dm) -> Page(listOf(one.copy(id = 9)), true, newest = false, historyLimited = true)
                else -> error("unexpected feed")
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        calls.clear()
        store.dispatch(Action.Select(Tab.Direct)); advanceUntilIdle()
        store.dispatch(Action.Open(dm))
        assertFalse(store.state.value.loading)
        assertTrue(store.state.value.more)
        assertEquals(rows, store.state.value.messages)
        store.dispatch(Action.Older); advanceUntilIdle()
        assertTrue(store.state.value.historyLimited)
        assertEquals(76, store.state.value.messages.size)
        assertEquals(listOf(Feed.Directs to Position.Latest, Feed.Chat(dm) to Position.Before(10)), calls)
        sync.cancelAndJoin()
    }

    @Test fun `DM reuse excludes unknown and new recipients, anchored navigation, incomplete windows and public history`() {
        val cache = WorkspaceCache()
        cache.clear(registered = true)
        val me = Person(1, "Alex")
        val sam = Person(2, "Sam")
        val dm = Conversation.Direct.of(listOf(sam), me)
        val group = Conversation.Direct.of(listOf(sam, Person(4, "Lee")), me)
        val row = Message(10, sam, dm, 101, "Latest", false)
        val state = Workspace(screen = Screen.Thread(dm), mutesLoaded = true)
        fun restore(screen: Screen) = cache.restore(state.copy(screen = screen), Landing.Newest)
        cache.rememberLatest(Feed.Recent, Page(List(74) { row.copy(id = it + 1L) }, false), cache.revision)
        assertNull(restore(state.screen))
        assertNull(restore(Screen.Home(Tab.Direct)))
        cache.rememberLatest(Feed.Recent, Page(listOf(row, row.copy(id = 11, conversation = first)), true, historyLimited = true), cache.revision)
        assertTrue(restore(state.screen)!!.historyLimited)
        assertNull(restore(Screen.Thread(group)))
        assertNull(restore(Screen.Thread(dm, firstUnread = true)))
        assertNull(restore(Screen.Thread(dm, 10)))
        assertNull(restore(Screen.Thread(first)))
        assertNull(restore(Screen.Timeline(channel)))
        assertNull(restore(Screen.Results(Search("is:dm"))))
        assertNull(cache.restore(state, Landing.Conversations))
        assertNull(cache.restore(state.copy(messages = listOf(row.copy(id = 1), row)), Landing.Newest))
        assertNull(cache.context(row))
        cache.rememberLatest(Feed.Directs, Page(listOf(row.copy(id = 7)), true), cache.revision)
        assertNull(restore(state.screen))
        cache.invalidate(setOf(Change.Disconnected))
        assertNull(restore(state.screen))
        assertNull(restore(Screen.Home(Tab.Direct)))
    }

    @Test fun `an HTTP-confirmed DM still checks the server before the queue echo arrives`() = runTest {
        val source = Client()
        val client = object : ChatClient by source, EchoClient {
            override val echoQueue = "live"
            override suspend fun send(to: Conversation, text: String, attempt: SendAttempt) = 11L
        }
        val dm = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me)
        val row = Message(10, client.me, dm, 101, "Latest", false)
        val calls = mutableListOf<Feed>()
        source.pageFor = { feed, _ ->
            calls += feed
            Page(if (feed == Feed.Directs) listOf(row, row.copy(id = 11)) else listOf(row), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        calls.clear()
        store.dispatch(Action.Open(dm))
        store.dispatch(Action.Edit("Reply")); store.dispatch(Action.Send); runCurrent()
        assertEquals(11L, store.state.value.outgoing.single().delivered)
        store.dispatch(Action.Select(Tab.Direct))
        assertTrue(store.state.value.loading)
        assertEquals(11L, store.state.value.outgoing.single().delivered)
        advanceUntilIdle()
        assertEquals(listOf(Feed.Directs), calls)
        assertTrue(store.state.value.outgoing.isEmpty())
        assertEquals(listOf(10L, 11L), store.state.value.messages.map { it.id })
        sync.cancelAndJoin()
    }

    @Test fun `older DMs and suggested groups use exact audiences and do not fetch message pages`() = runTest {
        val sam = Person(4, "Sam Rivera")
        val nora = Person(5, "Nora Park")
        val base = Client()
        var reads = 0
        val client = object : ChatClient by base {
            override suspend fun peopleById(ids: Set<Long>): List<Person> {
                reads++
                return listOf(sam, nora).filter { it.id in ids }
            }
        }
        var state = Workspace(screen = Screen.Home(Tab.Direct), mutesLoaded = true)
        var opened: Conversation.Direct? = null
        val browser = DirectConversations(client, this, WorkspaceCache(), { state }) { opened = it }
        browser.apply(setOf(Change.Registered, Change.DirectHistory(listOf(DirectEntry(5, setOf(4,5)), DirectEntry(6, setOf(5,4)),
            DirectEntry(3, emptySet()), DirectEntry(7, setOf(5,9))))))
        browser.browse(); advanceUntilIdle()
        browser.close(); browser.browse(); advanceUntilIdle()
        assertEquals(1, reads); assertEquals(0, base.fetches)
        val groups = browser.index.value.resolve(client.me, browser.state.value!!.names, emptySet())
        assertEquals(listOf("dm:4,5", "dm:1"), groups.map { it.key })
        assertEquals(listOf(groups.first()), groups.matchingDirects("park, sam", setOf(5)))
        assertTrue(groups.matchingDirects("sam", setOf(8)).isEmpty())
        val input = Selection("dm:nora", 7).searchCompletion(emptyList(), 530)!!
        val data = SearchData(SearchSource.People, listOf(sam, nora))
        val choice = input.options(state, data, "", 1, conversations = groups).single { it.group }
        assertEquals("dm:4,5 ", input.choose(choice).text)
        state = state.copy(mutedUsers = setOf(4))
        browser.choose(groups.first()); assertNull(opened)
        assertFalse(input.options(state, data, "", 1, conversations = groups).any { it.group })
        state = state.copy(mutedUsers = emptySet())
        browser.choose(groups.first()); assertEquals("dm:4,5", opened?.key)
        browser.apply(setOf(Change.Disconnected)); assertFalse(browser.index.value.available)
    }

    @Test fun `conversation search combines joined channels older topics and exact DMs without paging messages`() = runTest {
        val source = Client()
        val history = mutableListOf<Feed>()
        source.pageFor = { feed, _ -> history += feed; Page(emptyList(), true) }
        val studio = Channel(12, "studio", private = true)
        val maya = Person(4, "Maya Design")
        val theo = Person(5, "Theo")
        val topicReads = mutableListOf<Channel>()
        var names = 0
        val client = object : ChatClient by source {
            override suspend fun topics(channel: Channel): List<Topic> {
                topicReads += channel
                return if (channel == studio) listOf(Topic("Design brief", 9), Topic("", 8)) else emptyList()
            }
            override suspend fun peopleById(ids: Set<Long>): List<Person> {
                names++
                return listOf(maya, theo).filter { it.id in ids }
            }
        }
        val store = WorkspaceStore(client, this)
        val live = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel), Subscription(studio))),
            Change.DirectHistory(listOf(DirectEntry(10, setOf(5, 4)), DirectEntry(9, setOf(4)), DirectEntry(8, setOf(4, 6)),
                DirectEntry(7, emptySet()))), Change.Topics(TopicRules(emptyLabel = "General chat"))))
        advanceUntilIdle()
        history.clear()
        store.dispatch(Action.FilterRecent(RecentFilter(query = "original")))
        val search = store.conversationSearch
        search.search("des", "")
        advanceTimeBy(150)
        search.search("design", "")
        assertEquals(listOf(channel), search.state.value!!.channels)
        advanceTimeBy(150)
        assertTrue(topicReads.isEmpty()); assertEquals(0, names)
        advanceUntilIdle()
        val results = search.state.value!!
        assertEquals(listOf(Conversation.Thread(studio, "Design brief")), results.topics)
        assertEquals(listOf("dm:4,5", "dm:4"), results.directs.map { it.key })
        val renamed = Conversation.Thread(studio, "Design Brief")
        val arrival = MessageUpdate.New(Message(20, client.me, renamed, 100, "Hello", false))
        source.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(arrival))))
        advanceUntilIdle()
        assertEquals(listOf(renamed), search.state.value!!.topics)
        search.search("#studio general", ""); advanceUntilIdle()
        assertEquals(Conversation.Thread(studio, ""), search.state.value!!.topics.single())
        search.search("Alex", ""); advanceUntilIdle()
        assertEquals("dm:1", search.state.value!!.directs.single().key)
        search.search("theo, #4", ""); advanceUntilIdle()
        assertEquals(1, names); assertEquals(2, topicReads.size); assertTrue(history.isEmpty())
        val group = search.state.value!!.directs.single()
        search.choose(group); advanceUntilIdle()
        assertEquals(listOf(maya, theo), ((store.state.value.screen as Screen.Thread).chat as Conversation.Direct).people)
        assertNull(search.state.value)
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals("original", store.state.value.recentFilter.query)
        search.search("studio", ""); advanceUntilIdle()
        search.choose(search.state.value!!.channels.single())
        assertEquals(Screen.Topics(studio), store.state.value.screen)
        assertEquals(2, topicReads.size)
        live.cancelAndJoin()
    }

    @Test fun `conversation search rechecks subscriptions topic overrides and every DM participant on live changes`() = runTest {
        val source = Client()
        source.directory = listOf(Person(4, "Sam"), Person(5, "Maya"))
        val privateChannel = Channel(13, "Sam team", private = true)
        val quiet = Channel(14, "Sam quiet")
        val hidden = Channel(15, "Sam hidden", private = true)
        val follows = Conversation.Thread(quiet, "Sam updates")
        val secret = Conversation.Thread(privateChannel, "Sam notes")
        val requests = mutableSetOf<Channel>()
        val client = object : ChatClient by source {
            override suspend fun topics(channel: Channel): List<Topic> {
                requests += channel
                return listOf(Topic("Sam notes", 7), Topic("Sam updates", 6))
            }
        }
        val muted = ChannelOptions(muted = true)
        val joined = listOf(Subscription(privateChannel), Subscription(quiet, muted), Subscription(hidden, muted))
        val store = WorkspaceStore(client, this)
        val live = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(joined), Change.DirectHistory(listOf(DirectEntry(5, setOf(4, 5)))),
            Change.Visibility(listOf(follows.setting(TopicVisibility.Followed),
                Conversation.Thread(privateChannel, follows.topic).setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        val search = store.conversationSearch
        search.search("sam", ""); advanceUntilIdle()
        val before = search.state.value!!
        assertEquals(setOf(privateChannel, quiet), requests)
        assertEquals(listOf(privateChannel), before.channels)
        assertEquals(listOf(secret, follows), before.topics)
        source.updates.emit(setOf(Change.Subscriptions(joined.drop(1)), Change.MutedUsers(setOf(5L))))
        advanceUntilIdle()
        val after = search.state.value!!
        assertTrue(after.channels.isEmpty()); assertTrue(after.directs.isEmpty()); assertEquals(listOf(follows), after.topics)
        search.choose(before.directs.single()); search.choose(secret); search.choose(privateChannel)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        search.choose(follows)
        assertEquals(Screen.Thread(follows), store.state.value.screen)
        live.cancelAndJoin()
    }

    @Test fun `conversation search prioritizes explicit channel names and closing cancels pending matches`() = runTest {
        val source = Client()
        val studio = Channel(20, "studio")
        val joined = (1L..9L).map { Subscription(Channel(it, "archive-$it")) } + Subscription(studio)
        val calls = mutableListOf<Channel>()
        val client = object : ChatClient by source {
            override suspend fun topics(channel: Channel): List<Topic> {
                calls += channel
                withContext(NonCancellable) { delay(100) }
                return listOf(Topic("Archive", 25))
            }
        }
        val store = WorkspaceStore(client, this)
        val live = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(joined)))
        advanceUntilIdle()
        val search = store.conversationSearch
        search.search("archive #studio", ""); advanceTimeBy(260)
        assertEquals(studio, calls.first())
        search.close(); advanceUntilIdle()
        assertNull(search.state.value); assertEquals(2, calls.size)
        search.search("archive #studio", ""); advanceUntilIdle()
        assertEquals(listOf(Conversation.Thread(studio, "Archive")), search.state.value!!.topics)
        assertEquals(2, calls.count { it == studio })
        live.cancelAndJoin()
    }

    @Test fun `conversation search limits topic requests retries failures and cancels late results on disconnect`() = runTest {
        val source = Client()
        val channels = (1L..10L).map { Channel(it, "team-$it") }
        val calls = mutableListOf<Long>()
        var busy = 0
        var peak = 0
        var fail = true
        val client = object : ChatClient by source {
            override suspend fun topics(channel: Channel): List<Topic> {
                calls += channel.id
                peak = maxOf(peak, ++busy)
                withContext(NonCancellable) { delay(100) }
                busy--
                if (fail && channel.id == 1L) throw ChatFailure(Problem.Forbidden)
                return listOf(Topic("Archive", channel.id))
            }
        }
        val store = WorkspaceStore(client, this)
        val live = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(channels.map { Subscription(it) })))
        advanceUntilIdle()
        val search = store.conversationSearch
        search.search("archive", ""); advanceUntilIdle()
        assertEquals(2, peak); assertEquals(8, calls.size)
        assertEquals(7, search.state.value!!.topics.size); assertEquals(2, search.state.value!!.remaining)
        assertEquals(Problem.Forbidden, search.state.value!!.problem)
        fail = false
        search.retry(); advanceUntilIdle()
        assertEquals(9, calls.size); assertNull(search.state.value!!.problem)
        search.more(); advanceUntilIdle()
        assertEquals(10, search.state.value!!.topics.size); assertEquals(0, search.state.value!!.remaining)
        source.updates.emit(setOf(Change.History)); advanceTimeBy(260)
        search.search("unrelated", ""); advanceTimeBy(150)
        assertTrue(search.state.value!!.topics.isEmpty())
        advanceTimeBy(120)
        source.updates.emit(setOf(Change.Disconnected)); advanceUntilIdle()
        assertTrue(search.state.value!!.waiting); assertTrue(search.state.value!!.topics.isEmpty())
        search.close(); assertNull(search.state.value)
        live.cancelAndJoin()
    }

    @Test fun `Direct feed requests first unread independently of the cached list and stays scoped to DMs`() = runTest {
        val client = Client()
        val maya = Person(2, "Maya")
        val theo = Person(3, "Theo")
        val hidden = Person(4, "Hidden")
        val dm = Conversation.Direct.of(listOf(maya), client.me)
        val group = Conversation.Direct.of(listOf(maya, theo), client.me)
        val muted = Conversation.Direct.of(listOf(hidden), client.me)
        val message = Message(10, maya, dm, 101, "Latest", true)
        val ignored = message.copy(id = 9, sender = hidden, conversation = muted)
        val reply = message.copy(id = 11, sender = theo, conversation = group)
        val channelPost = message.copy(id = 12, conversation = first)
        val calls = mutableListOf<Position>()
        client.pageFor = { feed, position ->
            if (feed == Feed.Directs) {
                calls += position
                Page(listOf(ignored, message, reply), true, anchor = 9)
            } else Page(listOf(ignored, message, reply, channelPost), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()), Change.MutedUsers(setOf(hidden.id)),
            Change.Unreads(listOf(ignored, message, reply, channelPost).map { UnreadRow(it.conversation, it.id, it.id, 1, 0) })))
        advanceUntilIdle()
        store.dispatch(Action.Select(Tab.Direct)); advanceUntilIdle()
        calls.clear()
        store.dispatch(Action.DirectFeed); advanceUntilIdle()
        val feed = store.state.value
        assertEquals(listOf(Position.FirstUnread), calls)
        assertEquals(Feed.Directs, feed.feed)
        assertNull(feed.screen.navigationView)
        assertEquals(10L, feed.feedAnchor)
        assertEquals(10L, feed.unreadStart())
        assertEquals(listOf(message, reply), feed.transcriptMessages())
        val review = requireNotNull(feed.endRead(155))
        assertEquals(Feed.Directs, review.target)
        assertEquals(listOf(9L, 10L, 11L), review.rows.map { it.first })
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(channelPost),
            MessageUpdate.New(reply.copy(id = 13))))))
        advanceUntilIdle()
        assertEquals(listOf(10L, 11L, 13L), store.state.value.transcriptMessages().map { it.id })
        store.dispatch(Action.Seen(listOf(9, 10, 12))); advanceUntilIdle()
        assertEquals(listOf(10L), client.read)
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals(Screen.Home(Tab.Direct), store.state.value.screen)
        sync.cancelAndJoin()
    }

    @Test fun `Combined feed reuses live Recent through arrivals reads mute changes and Back while explicit in home searches fetch`() = runTest {
        val client = Client()
        val dm = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me)
        val one = Message(10, client.me, first, 101, "Latest", true)
        val two = one.copy(id = 11, conversation = second)
        val direct = one.copy(id = 12, conversation = dm)
        val calls = mutableListOf<Feed>()
        client.pageFor = { feed, position ->
            calls += feed
            assertEquals(Position.Latest, position)
            Page(listOf(one, two, direct), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val sub = Subscription(channel, ChannelOptions(muted = true))
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(sub)),
            Change.Visibility(listOf(first.setting(TopicVisibility.Followed)))))
        advanceUntilIdle()
        calls.clear()
        fun ids() = store.state.value.transcriptMessages().map { it.id }
        store.openView(NavigationView("feed", true))
        assertEquals(listOf(10L, 12L), ids())
        assertFalse(store.state.value.loading)
        assertFalse(store.state.value.more)
        val arrival = one.copy(id = 13)
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(arrival),
            MessageUpdate.Flags(setOf(10), MessageUpdate.Flag.Read, true)))))
        advanceUntilIdle()
        assertEquals(listOf(10L, 12L, 13L), ids())
        assertFalse(store.state.value.messages.first().unread)
        client.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Muted), second.setting(TopicVisibility.Unmuted)))))
        advanceUntilIdle()
        assertEquals(listOf(11L, 12L), ids())
        store.dispatch(Action.Back)
        store.openView(NavigationView("feed", true))
        advanceUntilIdle()
        assertEquals(listOf(11L, 12L), ids())
        assertTrue(calls.isEmpty())
        store.dispatch(Action.Find("in:home"))
        advanceUntilIdle()
        assertEquals(listOf(Feed.Results(Search("in:home"))), calls)
        store.dispatch(Action.Back)
        assertEquals(listOf(11L, 12L), ids())
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertEquals(2, calls.size)
        sync.cancelAndJoin()
    }

    @Test fun `Combined feed previews partial Recent and keeps older server rows across Back`() = runTest {
        val client = Client()
        val one = Message(10, client.me, first, 101, "Latest", false)
        val muted = one.copy(id = 11, conversation = second)
        val earlier = one.copy(id = 4)
        val calls = mutableListOf<Feed>()
        client.pageFor = { feed, _ ->
            calls += feed
            delay(100)
            if (feed == Feed.Recent) Page(listOf(one, muted), false) else Page(listOf(earlier, one), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()),
            Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        calls.clear()
        store.openView(NavigationView("feed", true))
        assertEquals(listOf(one), store.state.value.messages)
        assertTrue(store.state.value.loading)
        advanceUntilIdle()
        assertEquals(listOf(earlier, one), store.state.value.messages)
        store.dispatch(Action.Open(first, one.id)); advanceUntilIdle()
        store.dispatch(Action.Back)
        assertEquals(listOf(earlier, one), store.state.value.messages)
        assertEquals(one.id, store.state.value.feedAnchor)
        assertFalse(store.state.value.loading)
        store.dispatch(Action.Back)
        store.openView(NavigationView("feed", true))
        assertEquals(listOf(earlier, one), store.state.value.messages)
        assertFalse(store.state.value.loading)
        advanceUntilIdle()
        assertEquals(listOf(Feed.Results(Search("in:home")), Feed.Chat(first)), calls)
        sync.cancelAndJoin()
    }

    @Test fun `exact Combined page keeps flags arrivals and plan boundary until membership changes`() = runTest {
        val client = Client()
        val one = Message(10, client.me, first, 101, "Latest", true)
        val two = one.copy(id = 11, conversation = second)
        val another = two.copy(id = 12)
        val dm = one.copy(id = 13, conversation = Conversation.Direct.of(listOf(Person(8, "Theo")), client.me))
        val home = Feed.Results(Search("in:home"))
        var fetches = 0
        client.pageFor = { feed, _ ->
            if (feed == Feed.Recent) Page(listOf(one, two), false) else {
                assertEquals(home, feed)
                fetches++
                Page(if (fetches == 1) listOf(one) else listOf(one.copy(unread = false), two, another, dm.copy(starred = true)),
                    true, historyLimited = true)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()),
            Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        fun open() = store.openView(NavigationView("feed", true))
        open(); advanceUntilIdle()
        store.dispatch(Action.Back)
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(another),
            MessageUpdate.New(dm), MessageUpdate.Flags(setOf(10), MessageUpdate.Flag.Read, true)))))
        advanceUntilIdle()
        open()
        assertFalse(store.state.value.loading)
        assertTrue(store.state.value.historyLimited)
        assertFalse(store.state.value.more)
        assertEquals(listOf(one.copy(unread = false), dm), store.state.value.messages)
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(MessageUpdate.Flags(setOf(13), MessageUpdate.Flag.Starred, true)))))
        advanceUntilIdle()
        assertTrue(store.state.value.messages.last().starred)
        assertEquals(1, fetches)
        client.updates.emit(setOf(Change.Visibility(listOf(second.setting(TopicVisibility.Unmuted)))))
        advanceUntilIdle()
        assertEquals(2, fetches)
        assertEquals(listOf(10L, 11L, 12L, 13L), store.state.value.messages.map { it.id })
        store.dispatch(Action.Find("in:home")); advanceUntilIdle()
        assertEquals(3, fetches)
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals(3, fetches)
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(4, fetches)
        sync.cancelAndJoin()
    }

    @Test fun `Combined snapshot cannot outlive an in-flight mute or a newly delivered message`() = runTest {
        val client = Client()
        val one = Message(10, client.me, first, 101, "Latest", true)
        val two = one.copy(id = 11, conversation = second)
        val three = one.copy(id = 12)
        var fetches = 0
        client.pageFor = { feed, _ ->
            if (feed == Feed.Recent) Page(listOf(one, two), false) else {
                val request = ++fetches
                delay(100)
                Page(when (request) {
                    1 -> listOf(one, two)
                    2 -> listOf(one)
                    else -> listOf(one, three)
                }, true)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.openView(NavigationView("feed", true)); runCurrent()
        client.updates.emit(setOf(Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        advanceTimeBy(110); runCurrent()
        assertEquals(2, fetches)
        store.dispatch(Action.Back); store.openView(NavigationView("feed", true)); runCurrent()
        assertEquals(3, fetches)
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(three)))))
        advanceUntilIdle()
        assertEquals(4, fetches)
        store.dispatch(Action.Back); store.openView(NavigationView("feed", true)); advanceUntilIdle()
        assertEquals(listOf(one, three), store.state.value.messages)
        assertEquals(4, fetches)
        sync.cancelAndJoin()
    }

    @Test fun `Combined feed needs a full unmuted page or known beginning and preserves navigation and access boundaries`() {
        val cache = WorkspaceCache()
        val sub = Subscription(channel)
        cache.invalidate(setOf(Change.Registered, Change.Subscriptions(listOf(sub))))
        val firstRow = Message(10, Person(1, "Theo"), first, 101, "Latest", false)
        val full = List(75) { firstRow.copy(id = 10L + it) }
        val state = Workspace(screen = Screen.Timeline(), subscriptions = mapOf(channel.id to sub), mutesLoaded = true,
            topicSettings = TopicSettings().apply(listOf(second.setting(TopicVisibility.Muted))))
        fun restore(value: Workspace = state) = cache.restore(value, Landing.Conversations)
        cache.rememberLatest(Feed.Recent, Page(full.dropLast(1) + firstRow.copy(id = 84, conversation = second), false), cache.revision)
        assertNull(restore())
        cache.rememberLatest(Feed.Recent, Page(full, false), cache.revision)
        assertTrue(restore()!!.more)
        assertSame(full.first(), restore()!!.messages.first())
        assertNotNull(restore(state.copy(subscriptions = mapOf(channel.id to Subscription(channel.copy(private = true))))))
        assertNull(restore(state.copy(subscriptions = mapOf(channel.id to Subscription(channel.copy(name = "renamed"))))))
        assertNull(restore(state.copy(messages = listOf(firstRow.copy(id = 9)) + full)))
        assertNull(restore(state.copy(messages = listOf(firstRow.copy(id = 95)))))
        assertNull(restore(state.copy(messages = listOf(firstRow.copy(id = 9), full.last()))))
        cache.rememberLatest(Feed.Recent, Page(listOf(firstRow), true, historyLimited = true), cache.revision)
        assertTrue(restore()!!.historyLimited)
        assertFalse(restore()!!.more)
        for (invalid in listOf(state.copy(mutesLoaded = false), state.copy(subscriptions = emptyMap()), state.copy(jump = 1),
            state.copy(newer = true), state.copy(feedAnchor = 10), state.copy(screen = Screen.Results(Search("in:home"))))) {
            assertNull(restore(invalid))
            assertTrue(cache.preview(invalid, Landing.Newest).isEmpty())
        }
        assertNull(cache.restore(state, Landing.Unread))
        assertTrue(cache.preview(state, Landing.Unread).isEmpty())
        cache.invalidate(setOf(Change.Disconnected))
        assertNull(restore())
        assertTrue(cache.preview(state, Landing.Newest).isEmpty())
    }

    @Test fun `Combined cache rejects partial mismatched lagging and invalidated server windows`() {
        val cache = WorkspaceCache()
        val sub = Subscription(channel)
        cache.invalidate(setOf(Change.Registered, Change.Subscriptions(listOf(sub))))
        val state = Workspace(screen = Screen.Timeline(), subscriptions = mapOf(channel.id to sub), mutesLoaded = true)
        val row = Message(10, Person(1, "Theo"), first, 101, "Latest", false)
        val rows = listOf(row, row.copy(id = 12))
        val page = Page(rows, true)
        cache.rememberLatest(Feed.Recent, page.copy(oldest = false), cache.revision)
        fun restore(value: Workspace = state) = cache.restore(value, Landing.Newest)
        for (invalid in listOf(page.copy(oldest = false), page.copy(newest = false), Page(rows.drop(1), true),
            Page(rows.take(1), true), Page(rows + row.copy(id = 13, conversation = first.copy(channel = Channel(32, "Other"))), true))) {
            cache.rememberCombined(state, invalid, cache.revision)
            assertNull(restore())
        }
        cache.rememberCombined(state.copy(screen = Screen.Results(Search("in:home"))), page, cache.revision)
        assertNull(restore())
        cache.rememberCombined(state, page, cache.revision)
        assertEquals(rows, restore()!!.messages)
        assertNull(restore(state.copy(feedAnchor = 10)))
        assertNull(restore(state.copy(messages = rows, feedAnchor = 11)))
        assertNull(restore(state.copy(messages = listOf(row.copy(id = 9)) + rows, feedAnchor = 10)))
        assertNull(restore(state.copy(jump = 1)))
        assertNull(cache.restore(state, Landing.Unread))
        val started = cache.revision
        cache.invalidateConversation(first)
        cache.rememberCombined(state, page, started)
        assertNull(restore())
        cache.rememberCombined(state, page, cache.revision)
        assertNotNull(restore())
        cache.invalidate(setOf(Change.Disconnected))
        assertNull(restore())
    }

    @Test fun `Combined feed paginates from the first reused message and retains muted DM anchors outside the visible transcript`() = runTest {
        val client = Client()
        val hidden = Person(8, "Theo")
        val dm = Conversation.Direct.of(listOf(hidden), client.me)
        val row = Message(10, client.me, first, 101, "Latest", false)
        val recent = listOf(row.copy(conversation = dm)) + List(74) { row.copy(id = it + 11L) }
        val older = row.copy(id = 9)
        val calls = mutableListOf<Position>()
        client.pageFor = { feed, position ->
            if (feed == Feed.Recent) Page(recent, false) else {
                assertEquals(Feed.Results(Search("in:home")), feed)
                calls += position
                Page(listOf(older), true, newest = false)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()), Change.MutedUsers(setOf(hidden.id))))
        advanceUntilIdle()
        store.openView(NavigationView("feed", true))
        assertTrue(store.state.value.more)
        assertEquals(11L, store.state.value.transcriptMessages().first().id)
        store.dispatch(Action.Older)
        advanceUntilIdle()
        assertEquals(listOf(Position.Before(10)), calls)
        assertFalse(store.state.value.more)
        assertEquals(listOf(older) + recent.drop(1), store.state.value.transcriptMessages())
        sync.cancelAndJoin()
    }

    @Test fun `feed previews respect anchors unread landing and queue invalidation`() {
        val cache = WorkspaceCache()
        cache.clear(registered = true)
        val row = Message(10, Person(1, "Theo"), first, 101, "Latest", false)
        cache.remember(Workspace(messages = listOf(row)), cache.revision)
        val feed = Workspace(screen = Screen.Timeline(channel))
        fun preview(screen: Screen, landing: Landing? = Landing.Newest) = cache.preview(Workspace(screen = screen), landing)
        assertSame(row, preview(feed.screen, Landing.Conversations).single())
        assertTrue(preview(feed.screen, Landing.Unread).isEmpty())
        assertTrue(preview(feed.screen, null).isEmpty())
        assertTrue(preview(Screen.Thread(first), Landing.Conversations).isEmpty())
        assertTrue(preview(Screen.Thread(first, firstUnread = true)).isEmpty())
        assertTrue(preview(Screen.Thread(first, 10)).isEmpty())
        assertTrue(preview(Screen.Timeline()).isEmpty())
        assertTrue(preview(Screen.Timeline(Channel(42, "design"))).isEmpty())
        assertTrue(preview(Screen.Results(Search("channel:design"))).isEmpty())
        assertTrue(cache.preview(feed.copy(feedAnchor = 10L), Landing.Newest).isEmpty())
        cache.invalidate(setOf(Change.Disconnected))
        assertTrue(preview(feed.screen).isEmpty())
        assertTrue(preview(Screen.Thread(first)).isEmpty())
    }

    @Test fun `live topic additions respect the cache budget and cannot revive an invalidated list`() {
        val cache = WorkspaceCache()
        cache.clear(registered = true)
        val started = cache.revision
        val page = Workspace(Screen.Topics(channel), topics = (10000L downTo 1).map { Topic("Topic $it", it) })
        cache.remember(page, started)
        val newer = TopicActivity().apply { record("TOPIC 1", 10001) }
        assertEquals(Topic("TOPIC 1", 10001), cache.updateTopics(mapOf(channel.id to newer), channel)?.first())
        val extra = TopicActivity().apply { record("New", 10002) }
        assertNull(cache.updateTopics(mapOf(channel.id to extra), channel))
        assertNull(cache.restore(page, Landing.Newest))
        cache.invalidate(setOf(Change.History))
        cache.remember(page, started)
        assertNull(cache.restore(page, Landing.Newest))
    }

    @Test fun `topics follow live messages through slow loading, Back and replays without another fetch`() = runTest {
        val base = Client()
        var calls = 0
        val client = object : ChatClient by base {
            override suspend fun topics(channel: Channel): List<Topic> {
                calls++
                val rows = base.topics(channel)
                delay(500)
                return rows
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(base.subscriptions())))
        advanceUntilIdle()
        base.channelTopics = listOf(Topic("Other", 9), Topic("Inbox", 2))
        store.dispatch(Action.OpenChannel(channel)); runCurrent()
        fun incoming(id: Long, name: String, target: Channel = channel) = MessageUpdate.New(
            Message(id, base.me, Conversation.Thread(target, name), 100, "Hello", true))
        suspend fun deliver(vararg rows: MessageUpdate) {
            base.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(rows.toList())))
            runCurrent()
        }
        deliver(incoming(8, "INBOX"), incoming(10, ""), incoming(12, "foreign", Channel(44, "elsewhere")))
        deliver(incoming(5, "inbox"))
        advanceUntilIdle()
        assertEquals(listOf(Topic("", 10), Topic("Other", 9), Topic("INBOX", 8)), store.state.value.topics)
        assertEquals(1, calls)
        deliver(incoming(15, "Typography"), incoming(14, "typography"), incoming(8, "Inbox"))
        assertEquals(Topic("Typography", 15), store.state.value.topics.first())
        store.dispatch(Action.Open(second)); advanceUntilIdle()
        deliver(incoming(16, "Inbox"), incoming(15, "Typography"))
        store.dispatch(Action.Back)
        assertFalse(store.state.value.loading)
        assertEquals(listOf(Topic("Inbox", 16), Topic("Typography", 15), Topic("", 10), Topic("Other", 9)), store.state.value.topics)
        advanceUntilIdle()
        assertEquals(1, calls)
        base.channelTopics = listOf(Topic("Moved", 16))
        base.updates.emit(setOf(Change.History)); advanceUntilIdle()
        assertEquals(base.channelTopics, store.state.value.topics)
        assertEquals(2, calls)
        sync.cancelAndJoin()
    }

    @Test fun `search direct messages and draft destinations share active names but recheck a transfer`() = runTest {
        val source = Client()
        val maya = Person(2, "Maya")
        val sam = Person(3, "Sam")
        source.directory = listOf(sam, maya)
        var calls = 0
        val client = object : ChatClient by source {
            override suspend fun people() = source.directory.also { calls++ }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        val suggestions = store.searchSuggestions
        suggestions.show(SearchSource.People); advanceUntilIdle()
        assertEquals(listOf(maya, sam), suggestions.state.value.people)
        store.dispatch(Action.NewDirect)
        assertFalse(store.state.value.loading)
        assertEquals(listOf(maya, sam), store.state.value.people)
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(2, calls)
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("draft")); advanceUntilIdle()
        suggestions.show(SearchSource.People)
        assertFalse(suggestions.state.value.loading)
        assertEquals(listOf(maya, sam), suggestions.state.value.people)
        suggestions.show(null)
        val picker = store.quotes
        picker.moveDraft(); picker.direct()
        assertFalse(picker.state.value!!.busy)
        assertEquals(listOf(maya, sam), picker.state.value!!.people)
        picker.toggleRecipient(maya)
        picker.reviewPeople(); advanceUntilIdle()
        assertEquals(2, calls)
        source.directory = listOf(sam)
        picker.confirmMove(picker.state.value!!); advanceUntilIdle()
        assertEquals(3, calls)
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        assertEquals("draft", store.state.value.draft)
        picker.back(); advanceUntilIdle()
        assertEquals(listOf(sam), picker.state.value!!.people)
        picker.reviewPeople()
        assertEquals(QuoteStep.People, picker.state.value?.step)
        source.directory = listOf(sam.copy(name = "Sam Lee"))
        source.updates.emit(setOf(Change.People)); advanceUntilIdle()
        assertEquals(source.directory, picker.state.value!!.people)
        assertEquals(5, calls)
        assertEquals(0, source.sends)
        sync.cancelAndJoin()
    }

    @Test fun `overlapping people lookups share one request and revoked names cannot reappear`() = runTest {
        val cache = WorkspaceCache()
        cache.clear(registered = true)
        var calls = 0
        val client = object : ChatClient by Client() {
            override suspend fun people(): List<Person> {
                val count = ++calls
                if (count == 1) withContext(NonCancellable) { delay(300) } else delay(20)
                return listOf(Person(count.toLong(), "Person $count"))
            }
        }
        val stale = async { runCatching { cache.directory.load(client) }.exceptionOrNull() }
        runCurrent()
        cache.invalidate(setOf(Change.People))
        val a = async { cache.directory.load(client) }
        val b = async { cache.directory.load(client) }
        assertSame(a.await(), b.await())
        assertFalse(stale.isCompleted)
        assertEquals(Problem.Network, (stale.await() as ChatFailure).problem)
        assertEquals(2L, cache.directory.cached!!.single().id)
        assertEquals(2, calls)
        cache.invalidate(setOf(Change.Disconnected))
        assertNull(cache.directory.cached)
        cache.directory.load(client)
        assertNull(cache.directory.cached)
    }

    @Test fun `an open directory drops old rows immediately when membership or account access changes`() = runTest {
        val source = Client()
        val maya = Person(2, "Maya")
        val sam = Person(3, "Sam")
        source.directory = listOf(maya, sam)
        val client = object : ChatClient by source {
            override suspend fun people(): List<Person> {
                val rows = source.directory
                withContext(NonCancellable) { delay(100) }
                return rows
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        store.dispatch(Action.NewDirect); advanceUntilIdle()
        store.dispatch(Action.NewGroup)
        store.dispatch(Action.ToggleRecipient(maya)); store.dispatch(Action.ToggleRecipient(sam))
        assertTrue(store.state.value.groupReady)
        store.dispatch(Action.Refresh); runCurrent()
        source.directory = listOf(sam)
        source.updates.emit(setOf(Change.People)); runCurrent()
        assertTrue(store.state.value.people.isEmpty())
        assertFalse(store.state.value.groupReady)
        advanceUntilIdle()
        assertEquals(listOf(sam), store.state.value.people)
        assertEquals(listOf(maya, sam), store.state.value.recipients)
        assertFalse(store.state.value.groupReady)
        source.updates.emit(setOf(Change.Groups)); runCurrent()
        source.updates.emit(setOf(Change.AccessDenied, Change.Disconnected)); advanceUntilIdle()
        assertNull(store.state.value.recipients)
        assertTrue(store.state.value.people.isEmpty())
        assertEquals(Problem.Forbidden, store.state.value.problem)
        sync.cancelAndJoin()
    }

    @Test fun `directory topics and subscriptions reuse registered data and respect invalidations`() = runTest {
        val base = Client()
        var users = 0
        var topics = 0
        var channels = 0
        val client = object : ChatClient by base {
            override suspend fun people() = base.people().also { users++ }
            override suspend fun topics(channel: Channel) = base.topics(channel).also { topics++ }
            override suspend fun subscriptions() = base.subscriptions().also { channels++ }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(base.subscriptions())))
        advanceUntilIdle()
        repeat(3) {
            store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
            store.dispatch(Action.OpenChannel(channel)); advanceUntilIdle()
            store.dispatch(Action.NewDirect); advanceUntilIdle()
        }
        assertEquals(listOf(0, 1, 1), listOf(channels, topics, users))
        base.updates.emit(setOf(Change.People)); advanceUntilIdle()
        assertEquals(2, users)
        store.dispatch(Action.OpenChannel(channel)); advanceUntilIdle()
        base.updates.emit(setOf(Change.History)); advanceUntilIdle()
        assertEquals(3, topics)
        sync.cancelAndJoin()
    }

    @Test fun `live revisions survive older history and keep the surviving reading anchor without a reload`() = runTest {
        val client = Client()
        val positions = mutableListOf<Position>()
        fun row(id: Long) = Message(id, client.me, first, id, "original", false)
        client.pageFor = { feed, position ->
            if (feed == Feed.Recent) Page(emptyList(), true) else {
                positions.add(position)
                if (position is Position.Before) {
                    delay(300)
                    Page((1L..4L).map(::row), true, newest = false)
                } else Page((5L..9L).map(::row), false)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()))); advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("keep my draft"))
        val initial = store.state.value
        store.rememberReadingMessage(initial.visit, 7L)
        store.dispatch(Action.Older); runCurrent()
        val flags = MessageFlags(row(2)).copy(unread = true, mentioned = true)
        val edit = MessageUpdate.Edit(2, flags, "<p>updated</p>", true)
        val reaction = Reaction(Emoji("smile", "1f604"), 4)
        val updates = listOf(MessageUpdate.Flags(setOf(2L), MessageUpdate.Flag.Read, true), edit,
            MessageUpdate.React(2, reaction, true), MessageUpdate.Delete(setOf(3L, 7L)),
            MessageUpdate.Edit(8, flags, "<p>preview</p>", renderingOnly = true),
            MessageUpdate.Flags(setOf(8L), MessageUpdate.Flag.Read, true))
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(updates))); advanceUntilIdle()
        val state = store.state.value
        assertEquals(listOf(Position.Latest, Position.Before(5)), positions)
        assertEquals(listOf(1L, 2L, 4L, 5L, 6L, 8L, 9L), state.messages.map { it.id })
        val changed = state.messages.messageById(2)!!
        assertTrue(changed.edited && changed.unread && changed.mentioned && changed.action)
        assertEquals(listOf(reaction), changed.reactions)
        val preview = state.messages.messageById(8)!!
        assertFalse(preview.edited || preview.unread)
        assertEquals("<p>preview</p>", preview.html)
        assertEquals(initial.jump, state.jump); assertEquals(initial.visit, state.visit)
        assertEquals("keep my draft", state.draft)
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(Position.Around(6), positions.last())
        sync.cancelAndJoin()
    }

    @Test fun `a move into an open destination fetches only missing IDs and back retains the edited row`() = runTest {
        val source = Client()
        val destination = Conversation.Thread(Channel(12, "private", private = true), "Review")
        fun row(id: Long, chat: Conversation) = Message(id, source.me, chat, id, "row $id", false)
        val requests = mutableListOf<Feed>()
        val selected = mutableListOf<Set<Long>>()
        val client = object : ChatClient by source {
            override val supportsMessageIds = true
            override suspend fun messagesById(ids: Set<Long>): List<Message> {
                selected.add(ids)
                return ids.map { row(it, destination) }
            }
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                requests.add(feed)
                return if (feed == Feed.Recent) Page(listOf(row(4, first)), true)
                    else Page(listOf(row(2, destination), row(7, destination)), true)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(source.subscriptions() + Subscription(destination.channel))))
        advanceUntilIdle()
        store.dispatch(Action.Open(destination)); advanceUntilIdle()
        val before = requests.toList()
        val move = MessageMoveUpdate(setOf(5L, 4L), channel.id, first.topic, 12, destination.topic, emptyList())
        val edit = MessageUpdate.Edit(4, MessageFlags(row(4, first)).copy(starred = true), "<p>revised</p>", false, move = move)
        source.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(edit)),
            Change.TopicMoves(listOf(TopicMove(first.key, 12, destination.topic, 4, MoveRange.FromHere)))))
        advanceUntilIdle()
        val rows = store.state.value.messages
        assertEquals(listOf(2L, 4L, 5L, 7L), rows.map { it.id })
        assertEquals(listOf(setOf(5L)), selected)
        assertEquals(destination, rows[1].conversation)
        assertTrue(rows[1].starred && rows[1].edited && rows[1].moved)
        assertFalse(rows[2].starred || rows[2].edited)
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals(rows[1], store.state.value.messages.single())
        assertEquals(before, requests)
        sync.cancelAndJoin()
    }

    @Test fun `reconnection stays at the visible message across a burst without reusing the anchor on another visit`() = runTest {
        val source = Client()
        val requests = mutableListOf<Position>()
        var last = 100L
        var removed: Long? = null
        source.pageFor = { feed, position ->
            val chat = (feed as? Feed.Chat)?.conversation ?: first
            requests.add(position)
            val center = (position as? Position.Around)?.id
            val ids = if (center == null) last - 74..last else center - 37..center + 37
            delay(100)
            Page(ids.filter { it != removed }.map { Message(it, source.me, chat, it, "row", false) },
                oldest = false, newest = ids.last == last)
        }
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("In progress"))
        val before = store.state.value
        store.rememberReadingMessage(before.visit, 68)
        source.updates.emit(setOf(Change.Disconnected)); runCurrent()
        assertTrue(store.disconnected.value)
        last += 500
        removed = 69
        source.updates.emit(setOf(Change.Registered)); runCurrent()
        assertEquals(Position.Around(68), requests.last())
        assertSame(before.messages, store.state.value.messages)
        advanceUntilIdle()
        val after = store.state.value
        assertEquals(before.visit, after.visit)
        assertEquals(before.jump, after.jump)
        assertEquals("In progress", after.draft)
        assertTrue(after.newer)
        assertTrue(after.messages.any { it.id == 68L })
        assertFalse(after.messages.any { it.id == removed })
        store.dispatch(Action.Latest); advanceUntilIdle()
        assertEquals(Position.Latest, requests.last())
        store.rememberReadingMessage(before.visit, 580)
        store.dispatch(Action.Open(second)); advanceUntilIdle()
        store.rememberReadingMessage(before.visit, 590)
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        assertEquals(Position.Latest, requests.last())
        assertEquals(Screen.Thread(second), store.state.value.screen)
        sync.cancelAndJoin()
    }

    @Test fun `registration closes the initial snapshot gap and foreground events preserve drafts`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        advanceUntilIdle()
        assertEquals(2, client.fetches)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("in progress"))
        advanceUntilIdle()
        client.newest = 4
        client.updates.emit(setOf(Change.People))
        advanceUntilIdle()
        assertEquals(3L, store.state.value.messages.last().id)
        client.updates.emit(setOf(Change.NewMessage, Change.History))
        advanceUntilIdle()
        assertEquals(4L, store.state.value.messages.last().id)
        assertEquals("in progress", store.state.value.draft)
        sync.cancelAndJoin()
        client.newest = 5
        client.updates.emit(setOf(Change.NewMessage))
        advanceUntilIdle()
        assertEquals(4L, store.state.value.messages.last().id)
    }

    @Test fun `a changed message limit blocks truncation without losing the reply or scheduled text`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        runCurrent()
        suspend fun register(limit: Int) {
            client.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525, messageLimit = limit)))
            advanceUntilIdle()
        }
        val text = "\n  🌸🚀 \n"
        register(4)
        store.dispatch(Action.Edit(text))
        store.dispatch(Action.SendLater)
        register(3)
        client.updates.emit(setOf(Change.Preferences(mapOf(Preference.EnterSends to Setting.Toggle(true)))))
        advanceUntilIdle()
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(0, client.scheduled)
        assertEquals(text, store.schedule.state.value?.editing?.content)
        store.schedule.back()
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(0, client.sends)
        assertEquals(text, store.state.value.draft)
        assertNull(store.localDrafts.value.single().retry)
        store.dispatch(Action.Edit("\n 🌸🚀 \n"))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(1, client.sends)
        assertEquals("", store.state.value.draft)
        sync.cancelAndJoin()
    }

    @Test fun `an overlong edit stays editable and counts combining characters separately`() = runTest {
        val base = Client().apply { linked = first }
        val writes = mutableListOf<MessageChange>()
        val store = WorkspaceStore(object : ChatClient by base {
            override suspend fun change(id: Long, change: MessageChange) { writes += change }
        }, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true)),
            Change.Preferences(emptyMap(), messageLimit = 2)))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        fun save(text: String) {
            store.updateEdit(store.state.value.inspection!!, Selection(text, text.length))
            store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("original", text)))
            advanceUntilIdle()
        }
        save("e\u0301🚀")
        assertTrue(writes.isEmpty())
        assertEquals("e\u0301🚀", store.state.value.inspection?.edit?.text)
        save("é🚀")
        assertEquals(listOf(MessageChange.Edit("original", "é🚀")), writes)
        sync.cancelAndJoin()
    }

    @Test fun `snippet and reminder editors recheck capabilities without discarding input on reconnect`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        suspend fun register(level: Int) {
            client.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = level, noteLimit = 2)))
            advanceUntilIdle()
        }
        val snippet = SavedText.Snippet(4, "edited", "Title")
        store.library.open(CollectionKind.Snippets)
        store.dispatch(Action.Remind(109))
        assertNull(store.library.state.value)
        assertNull(store.schedule.state.value)
        register(297)
        store.library.edit(snippet)
        assertNull(store.library.state.value)
        store.library.edit(snippet.copy(id = null))
        store.library.save()
        advanceUntilIdle()
        assertEquals("edited", store.library.state.value!!.entries.single().text)
        register(368)
        store.library.edit(snippet)
        register(367)
        store.library.save()
        advanceUntilIdle()
        assertEquals(snippet, store.library.state.value!!.editing)
        store.library.close()
        register(381)
        store.openView(NavigationView("reminders", true))
        assertNull(store.schedule.state.value)
        store.dispatch(Action.Remind(109))
        val reminder = store.schedule.state.value!!.editing!!
        store.schedule.edit(reminder.copy(content = "a"))
        assertEquals("", store.schedule.state.value!!.editing!!.content)
        register(415)
        store.schedule.edit(reminder.copy(content = "📅🌸a"))
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(0, client.scheduled)
        store.schedule.edit(reminder.copy(content = "📅🌸"))
        register(414)
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(0, client.scheduled)
        assertEquals("📅🌸", store.schedule.state.value!!.editing!!.content)
        register(415)
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(1, client.scheduled)
        sync.cancelAndJoin()
    }

    @Test fun `reminder marks sort by delivery not ID and removed marks stay gone after a late create response`() = runTest {
        val store = WorkspaceStore(Client(), this)
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 415), true)
        val schedule = store.schedule
        val later = ReminderMark(3, 109, 300, true)
        val earlier = ReminderMark(8, 109, 200)
        schedule.apply(setOf(Change.Registered, Change.Reminders(mapOf(3L to later, 8L to earlier))))
        assertEquals(listOf(earlier, later), schedule.reminders.value[109L])
        schedule.create(DeliveryTarget.Reminder(111))
        schedule.save()
        advanceTimeBy(50)
        schedule.apply(setOf(Change.Reminders(mapOf(15L to null, 8L to null))))
        advanceUntilIdle()
        assertEquals(15L, schedule.state.value!!.confirmed!!.id)
        assertEquals(mapOf(109L to listOf(later)), schedule.reminders.value)
        schedule.apply(setOf(Change.Registered))
        assertTrue(schedule.reminders.value.isEmpty())
    }

    @Test fun `opening a reminder follows the original after a move and Back restores the list and draft`() = runTest {
        val client = Client()
        val item = Delivery(DeliveryTarget.Reminder(109), "Review", 300, 42)
        client.deliveries = listOf(item)
        val store = WorkspaceStore(client, this)
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 415), true)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        val schedule = store.schedule
        schedule.open(ScheduleKind.Reminders)
        advanceUntilIdle()
        client.fail = true
        schedule.original(item)
        advanceUntilIdle()
        assertEquals(42L, schedule.state.value!!.unavailable)
        assertEquals(Problem.Network, schedule.state.value!!.problem)
        client.fail = false
        schedule.original(item)
        advanceTimeBy(50)
        schedule.back()
        advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertNull(schedule.state.value)
        schedule.open(ScheduleKind.Reminders)
        advanceUntilIdle()
        schedule.original(item)
        advanceUntilIdle()
        assertEquals(Screen.Thread(second, 109), store.state.value.screen)
        assertEquals("", store.state.value.draft)
        assertNull(schedule.state.value)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals("draft", store.state.value.draft)
        assertEquals(42L, schedule.state.value!!.focus)
        assertEquals(listOf(item), schedule.state.value!!.items)
        schedule.original(item)
        advanceTimeBy(50)
        client.deliveries = emptyList()
        schedule.apply(setOf(Change.Pending(ScheduleKind.Reminders), Change.Reminders(mapOf(42L to null))))
        advanceUntilIdle()
        assertTrue(schedule.state.value!!.items.isEmpty())
        assertEquals(Screen.Thread(first), store.state.value.screen)
    }

    @Test fun `a reminder accepted without its note is confirmed once and cannot be resubmitted`() = runTest {
        var submissions = 0
        val client = object : ChatClient by Client() {
            override suspend fun schedule(delivery: Delivery): ScheduleReceipt {
                submissions++
                return ScheduleReceipt(42, noteIgnored = true)
            }
        }
        val store = WorkspaceStore(client, this)
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 415), true)
        store.schedule.create(DeliveryTarget.Reminder(109), "Review")
        store.schedule.save()
        advanceUntilIdle()
        val state = store.schedule.state.value!!
        assertTrue(state.noteIgnored)
        assertEquals("", state.confirmed!!.content)
        assertNull(state.editing)
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(1, submissions)
    }

    @Test fun `four live lists reopen immediately with fresh picker targets and only affected lists reload`() = runTest {
        val source = Client()
        val snippet = SavedText.Snippet(4, "Hi", "Greeting")
        val draft = SavedText.Draft(7, "Server", first, 123)
        val reminder = Delivery(DeliveryTarget.Reminder(109), "Later", 3165826990L, 3)
        source.savedItems = listOf(snippet, draft)
        source.deliveries = listOf(reminder)
        val reads = mutableListOf<String>()
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun saved(kind: CollectionKind) = source.saved(kind).also { reads.add(kind.name) }
            override suspend fun pending(kind: ScheduleKind) = source.pending(kind).also { reads.add(kind.name) }
        }, this)
        val sync = store.startRefreshing(); runCurrent()
        val registration = setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 530))
        source.updates.emit(registration); advanceUntilIdle()
        val library = store.library
        val schedule = store.schedule
        fun visit() {
            for (kind in CollectionKind.entries) {
                library.open(kind); advanceUntilIdle(); library.close()
            }
            for (kind in ScheduleKind.entries) {
                schedule.open(kind); advanceUntilIdle(); schedule.close()
            }
        }
        visit()
        assertEquals(listOf("Drafts", "Snippets", "Messages", "Reminders"), reads); reads.clear()
        val target = SnippetTarget(4, 109, Selection("", 0))
        library.open(CollectionKind.Snippets, target)
        assertSame(target, library.state.value!!.target)
        assertEquals(Selection("Hi ", 3), library.pick(snippet, target))
        library.open(CollectionKind.Drafts)
        assertEquals(LibraryState(CollectionKind.Drafts, listOf(draft)), library.state.value)
        library.close()
        schedule.open(ScheduleKind.Messages)
        assertEquals(ScheduleState(ScheduleKind.Messages), schedule.state.value)
        schedule.open(ScheduleKind.Reminders, 3)
        assertEquals(ScheduleState(ScheduleKind.Reminders, listOf(reminder), focus = 3), schedule.state.value)
        schedule.close()
        repeat(10) { visit() }
        assertTrue(reads.isEmpty())
        source.savedItems = listOf(draft)
        source.deliveries = emptyList()
        source.updates.emit(setOf(Change.Saved(CollectionKind.Snippets), Change.Reminders(mapOf(3L to null))))
        advanceUntilIdle(); assertTrue(reads.isEmpty()); visit()
        assertEquals(listOf("Snippets", "Reminders"), reads); reads.clear()
        source.updates.emit(setOf(Change.People)); advanceUntilIdle(); visit()
        assertEquals(listOf("Drafts", "Messages", "Reminders"), reads); reads.clear()
        source.updates.emit(setOf(Change.Disconnected)); advanceUntilIdle(); visit(); visit()
        assertEquals(8, reads.size); reads.clear()
        source.updates.emit(registration); advanceUntilIdle(); visit(); visit()
        assertEquals(4, reads.size); reads.clear()
        sync.cancelAndJoin(); visit()
        assertEquals(4, reads.size)
    }

    @Test fun `a draft reset and writes evict closed snapshots without caching partial or failed changes`() = runTest {
        val source = Client()
        val draft = SavedText.Draft(7, "Draft", first, 123)
        val snippet = SavedText.Snippet(4, "Hello", "Title")
        source.savedItems = listOf(draft, snippet)
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun delete(kind: CollectionKind, id: Long) { throw ChatFailure(Problem.Network) }
        }, this)
        val sync = store.startRefreshing(); runCurrent()
        val settings = Change.Preferences(mapOf(Preference.DraftSync to Setting.Toggle(true)), featureLevel = 530)
        source.updates.emit(setOf(Change.Registered, settings)); runCurrent()
        val library = store.library
        library.open(CollectionKind.Drafts); runCurrent(); library.close()
        source.savedItems = listOf(snippet)
        source.updates.emit(setOf(settings.copy(draftsCleared = true))); runCurrent()
        library.open(CollectionKind.Drafts); assertTrue(library.state.value!!.busy); runCurrent()
        assertTrue(library.state.value!!.entries.isEmpty())
        library.open(CollectionKind.Snippets); runCurrent(); library.remove(snippet); runCurrent()
        assertEquals(Problem.Network, library.state.value!!.problem)
        library.open(CollectionKind.Snippets); assertTrue(library.state.value!!.busy); runCurrent()
        library.close(); library.edit(snippet.copy(id = null)); library.save(); runCurrent()
        library.open(CollectionKind.Snippets); assertTrue(library.state.value!!.busy); runCurrent()
        assertEquals(listOf(snippet), library.state.value!!.entries)
        sync.cancelAndJoin()
    }

    @Test fun `late reads never pin stale results across events refresh or reconnect`() = runTest {
        val source = Client()
        val old = SavedText.Snippet(4, "Old", "Title")
        val latest = old.copy(text = "New")
        var reads = 0
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun saved(kind: CollectionKind): List<SavedText> {
                val value = if (++reads == 1) old else latest
                delay(100)
                return listOf(value)
            }
        }, this)
        val sync = store.startRefreshing(); runCurrent()
        val kind = CollectionKind.Snippets
        val registration = setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 530))
        source.updates.emit(registration); runCurrent()
        val library = store.library
        library.open(kind); runCurrent()
        source.updates.emit(setOf(Change.Saved(kind))); advanceUntilIdle()
        library.close(); library.open(kind)
        assertEquals(listOf(latest), library.state.value!!.entries); assertEquals(2, reads)
        library.refresh(); runCurrent(); assertEquals(3, reads)
        source.updates.emit(registration); runCurrent()
        advanceTimeBy(110); library.close(); library.open(kind)
        assertTrue(library.state.value!!.busy); advanceUntilIdle(); assertEquals(5, reads)
        sync.cancelAndJoin()
    }

    @Test fun `delivery lists expire at the due time and after cancellation or manual refresh`() = runTest {
        val source = Client()
        val later = Delivery(DeliveryTarget.Message(first), "Later", 3165826990L, 1)
        source.deliveries = listOf(later.copy(at = 1))
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 530))); runCurrent()
        val schedule = store.schedule
        val kind = ScheduleKind.Messages
        schedule.open(kind); runCurrent(); schedule.close()
        source.deliveries = listOf(later)
        schedule.open(kind); assertTrue(schedule.state.value!!.busy); runCurrent()
        assertEquals(listOf(later), schedule.state.value!!.items)
        schedule.close(); schedule.open(kind); assertFalse(schedule.state.value!!.busy)
        schedule.refresh(); assertTrue(schedule.state.value!!.busy); runCurrent()
        schedule.remove(later); runCurrent(); schedule.close()
        source.deliveries = emptyList()
        schedule.open(kind); assertTrue(schedule.state.value!!.busy); runCurrent()
        assertTrue(schedule.state.value!!.items.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `remote updates refresh open lists but wait for editors to close`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 368), true)
        val sync = store.startRefreshing()
        store.library.open(CollectionKind.Snippets)
        advanceUntilIdle()
        val entry = SavedText.Snippet(4, "original", "Welcome")
        client.savedItems = listOf(entry)
        client.updates.emit(setOf(Change.Saved(CollectionKind.Snippets)))
        advanceUntilIdle()
        assertEquals(entry, store.library.state.value?.entries?.single())
        store.library.edit(entry.copy(text = "local"))
        client.savedItems = emptyList()
        client.updates.emit(setOf(Change.Saved(CollectionKind.Snippets)))
        advanceUntilIdle()
        assertEquals("local", store.library.state.value?.editing?.text)
        store.library.back()
        advanceUntilIdle()
        assertEquals(emptyList<SavedText>(), store.library.state.value?.entries)
        store.library.close()
        val delivery = Delivery(DeliveryTarget.Message(first), "later", 3165826990L, 3)
        client.deliveries = listOf(delivery)
        store.schedule.open(ScheduleKind.Messages)
        advanceUntilIdle()
        store.schedule.edit(delivery.copy(content = "unfinished"))
        client.deliveries = emptyList()
        client.updates.emit(setOf(Change.Registered))
        advanceUntilIdle()
        assertEquals("unfinished", store.schedule.state.value?.editing?.content)
        store.schedule.back()
        advanceUntilIdle()
        assertEquals(emptyList<Delivery>(), store.schedule.state.value?.items)
        sync.cancelAndJoin()
    }

    @Test fun `only canonical upload paths at this organization are handled as private files`() {
        val path = "/user_uploads/3/ab/hash/a%20b+notes.txt"
        val file = Attachment("a b+notes.txt", path)
        assertEquals(file, uploadLink("https://chat.example.org$path#section", "chat.example.org"))
        assertEquals(file, uploadLink(path, "chat.example.org"))
        for (invalid in listOf("https://other.example.org$path", "//other.example.org$path", "http://chat.example.org$path",
                "/user_uploads/3/%2e%2e/settings", "/user_uploads/3/x%2Fy", "/user_uploads/temporary/token", "/settings")) {
            assertNull(uploadLink(invalid, "chat.example.org"))
        }
    }

    @Test fun `alert phrases handle duplicates, stale reads, failed writes and removal while typing`() = runTest {
        val client = Client()
        val alerts = AlertWords(client, this)
        alerts.open()
        runCurrent()
        client.alerts = listOf("Mobile")
        alerts.apply(client.alerts)
        advanceUntilIdle()
        assertEquals(listOf("Mobile"), alerts.words.value)
        alerts.edit(" mobile ")
        alerts.add()
        advanceUntilIdle()
        assertEquals(listOf("Mobile"), client.alerts)
        alerts.edit(" Design review ")
        client.fail = true
        alerts.add()
        advanceUntilIdle()
        assertEquals(Problem.Network, alerts.panel.value?.problem)
        assertEquals(" Design review ", alerts.panel.value?.input)
        client.fail = false
        alerts.add()
        alerts.add()
        advanceUntilIdle()
        assertEquals(listOf("Design review", "Mobile"), alerts.words.value)
        alerts.edit("Release")
        alerts.remove("Mobile")
        advanceUntilIdle()
        assertEquals(listOf("Design review"), client.alerts)
        assertEquals("Release", alerts.panel.value?.input)
        alerts.apply(emptyList())
        assertTrue(alerts.words.value.isEmpty())
        assertEquals("Release", alerts.panel.value?.input)
    }

    @Test fun `both alert word entry points reuse a complete live list including an empty one until the queue changes`() = runTest {
        val source = Client()
        var fetches = 0
        val client = object : ChatClient by source {
            override suspend fun alertWords(): List<String> {
                fetches++
                return source.alertWords()
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val alerts = store.alerts
        source.updates.emit(setOf(Change.Registered, Change.Alerts(emptyList()))); advanceUntilIdle()
        alerts.open()
        assertEquals(AlertPanel(), alerts.panel.value)
        alerts.close()
        source.updates.emit(setOf(Change.Alerts(listOf("Mobile", "design", "mobile")))); advanceUntilIdle()
        alerts.open(); advanceUntilIdle()
        assertEquals(listOf("design", "Mobile"), alerts.words.value)
        assertEquals(0, fetches)
        alerts.edit("draft")
        alerts.refresh(); runCurrent()
        assertTrue(alerts.panel.value!!.loading)
        source.updates.emit(setOf(Change.Alerts(listOf("Newer")))); advanceUntilIdle()
        assertEquals(listOf("Newer"), alerts.words.value)
        assertEquals(AlertPanel(input = "draft"), alerts.panel.value)
        alerts.close()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        alerts.open(); advanceUntilIdle()
        assertEquals(source.alerts, alerts.words.value)
        alerts.close(); alerts.open(); advanceUntilIdle()
        assertEquals(2, fetches)
        alerts.close(); sync.cancelAndJoin()
        repeat(2) { alerts.open(); advanceUntilIdle(); alerts.close() }
        assertEquals(4, fetches)
    }

    @Test fun `alert changes appear immediately and a failed write preserves later typing and incoming changes`() = runTest {
        val source = Client()
        val session = Any()
        val alerts = AlertWords(source, this) { session }
        alerts.apply(source.alerts)
        alerts.open(); alerts.edit("Beta"); alerts.add()
        assertEquals(listOf("Beta", "Design"), alerts.words.value)
        assertEquals(listOf("Design"), source.alerts)
        alerts.edit("Next"); alerts.add(); advanceUntilIdle()
        assertEquals(AlertPanel(input = "Next"), alerts.panel.value)
        assertEquals(listOf("Design", "Beta"), source.alerts)
        source.fail = true
        alerts.remove("Beta")
        assertEquals(listOf("Design"), alerts.words.value)
        alerts.edit("Next phrase"); advanceUntilIdle()
        assertEquals(listOf("Beta", "Design"), alerts.words.value)
        assertEquals(AlertPanel(input = "Next phrase", problem = Problem.Network), alerts.panel.value)
        alerts.add()
        assertTrue("Next phrase" in alerts.words.value)
        alerts.apply(listOf("Changed elsewhere")); advanceUntilIdle()
        assertEquals(listOf("Changed elsewhere"), alerts.words.value)
        assertEquals("Next phrase", alerts.panel.value?.input)
        alerts.close(); alerts.open()
        assertEquals(AlertPanel(), alerts.panel.value)
    }

    @Test fun `alert words never cache a delayed lookup under a replacement queue and reconcile conflicting confirmations`() = runTest {
        val source = Client()
        var session = Any()
        val alerts = AlertWords(source, this) { session }
        alerts.open(); runCurrent()
        session = Any(); advanceUntilIdle()
        assertEquals(Problem.Network, alerts.panel.value?.problem)
        assertTrue(alerts.words.value.isEmpty())
        alerts.close(); alerts.open(); advanceUntilIdle()
        alerts.edit("Later"); alerts.add(); runCurrent()
        alerts.apply(listOf("Concurrent"))
        source.alerts = listOf("Concurrent", "More")
        advanceTimeBy(110); runCurrent()
        assertTrue(alerts.panel.value!!.loading)
        assertEquals(listOf("Concurrent"), alerts.words.value)
        advanceUntilIdle()
        assertEquals(listOf("Concurrent", "Later", "More"), alerts.words.value)
        assertEquals(AlertPanel(), alerts.panel.value)
    }

    @Test fun `alert highlighting matches literal phrases at punctuation boundaries`() {
        val text = "C++! (Dark Mode), darker mode. NotC++ or C++builder; dark mode?"
        val ranges = alertRanges(text, listOf("c++", "dark mode", ""))
        assertEquals(listOf("C++", "Dark Mode", "dark mode"), ranges.map { text.substring(it) })
    }

    @Test fun `reporting uses configured reasons, counts code points and keeps failed submissions editable`() = runTest {
        val client = Client()
        val reports = Reports(client, this)
        val message = Message(201, Person(2, "Sam"), first, 0, "hello", false)
        reports.open(message)
        assertNull(reports.state.value)
        reports.configure(mapOf("other" to "Other", "spam" to "Spam"))
        reports.open(message)
        reports.edit("other", " ")
        reports.submit()
        val limit = "🌳".repeat(1000)
        reports.edit("other", limit + "!")
        reports.submit()
        advanceUntilIdle()
        assertEquals(0, client.reports)
        reports.edit("other", limit)
        client.fail = true
        reports.submit()
        reports.submit()
        reports.close()
        advanceUntilIdle()
        assertEquals(1, client.reports)
        assertEquals(Problem.Network, reports.state.value?.problem)
        assertEquals(limit, reports.state.value?.description)
        reports.configure(mapOf("spam" to "Spam"))
        assertFalse(reports.state.value!!.valid)
        reports.edit("spam", "")
        client.fail = false
        reports.submit()
        advanceUntilIdle()
        assertTrue(reports.state.value!!.submitted)
        reports.close()
        reports.open(message)
        reports.configure(emptyMap())
        assertNull(reports.state.value)
    }

    @Test fun `muting follows account snapshots across navigation and dismisses stale confirmations`() = runTest {
        val client = Client()
        val maya = Person(2, "Maya")
        client.directory = listOf(client.me, maya)
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.MutedUsers(setOf(2L))))
        advanceUntilIdle()
        store.dispatch(Action.NewDirect)
        advanceUntilIdle()
        assertEquals(setOf(2L), store.state.value.mutedUsers)
        store.mutes.ask(maya)
        assertEquals(false, store.mutes.panel.value?.mute)
        client.updates.emit(setOf(Change.MutedUsers(emptySet())))
        runCurrent()
        assertNull(store.mutes.panel.value)
        store.dispatch(Action.Back)
        assertTrue(store.state.value.mutedUsers.isEmpty())
        store.mutes.ask(maya)
        client.fail = true
        store.mutes.confirm()
        advanceUntilIdle()
        assertEquals(Problem.Network, store.mutes.panel.value?.problem)
        assertTrue(store.state.value.mutedUsers.isEmpty())
        client.fail = false
        store.mutes.confirm()
        advanceUntilIdle()
        assertEquals(setOf(2L), store.state.value.mutedUsers)
        sync.cancel()
    }

    @Test fun `bot keys stay private across interrupted requests, stale authority and ambiguous rotations`() = runTest {
        val member = OrganizationUser(Person(1, "Alex"), UserRole.Member, true)
        val bot = OrganizationUser(Person(3, "Build"), UserRole.Bot, true, botOwner = 1, botKind = BotKind.Incoming)
        var target = bot
        val requests = mutableListOf<Boolean>()
        var fail = false
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(member, target)
            override suspend fun botKey(id: Long, regenerate: Boolean): BotKey {
                requests.add(regenerate)
                withContext(NonCancellable) { delay(100) }
                if (fail) throw ChatFailure(Problem.Network)
                return BotKey("synthetic-only")
            }
        }
        val users = OrganizationUsers(client, this)
        fun panel() = users.state.value!!.edit!!.keyPanel!!
        users.apply(setOf(Change.UserPolicy(462)))
        users.open()
        advanceUntilIdle()
        users.begin(bot, UserAction.BotKey)
        advanceUntilIdle()
        users.requestBotKey(false)
        users.requestBotKey(true)
        advanceUntilIdle()
        assertTrue(requests.isEmpty())
        users.apply(setOf(Change.UserPolicy(463)))
        advanceUntilIdle()
        users.requestBotKey(false)
        advanceUntilIdle()
        assertNotNull(panel().key)
        assertFalse("synthetic-only" in users.state.value.toString())
        users.forgetBotKey()
        assertNull(panel().key)
        users.confirmKeyReplacement(true)
        users.requestBotKey(true)
        users.requestBotKey(true)
        runCurrent()
        users.forgetBotKey()
        advanceUntilIdle()
        assertNull(panel().key)
        assertTrue(panel().uncertain)
        users.confirmKeyReplacement(true)
        users.requestBotKey(true)
        users.requestBotKey(false)
        advanceUntilIdle()
        assertFalse(panel().uncertain)
        fail = true
        users.confirmKeyReplacement(true)
        users.requestBotKey(true)
        advanceUntilIdle()
        assertTrue(panel().uncertain)
        assertNull(panel().key)
        fail = false
        users.requestBotKey(false)
        runCurrent()
        target = bot.copy(botOwner = 4)
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        users.requestBotKey(false)
        advanceUntilIdle()
        assertEquals(listOf(false, true, false, true, false), requests)
        assertNull(panel().key)
    }

    @Test fun `integration links require a valid current destination and discard delayed keys after changes or dismissal`() = runTest {
        val actor = OrganizationUser(Person(1, "Alex"), UserRole.Member, true)
        var bot = OrganizationUser(Person(7, "Build"), UserRole.Bot, true, botOwner = 1, botKind = BotKind.Incoming)
        val channel = IntegrationChannel(channel, TopicPolicy.RequireName)
        val service = Integration("git", "Git", listOf("push", "issues"), listOf(IntegrationOption("branches", "", IntegrationField.Branches)))
        var catalog = IntegrationCatalog(listOf(service), listOf(channel), 4)
        var reads = 0
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(actor, bot)
            override suspend fun integrations(bot: OrganizationUser) = catalog
            override suspend fun integrationUrl(id: Long, form: IntegrationForm): String {
                assertEquals(7L, id)
                reads++
                withContext(NonCancellable) { delay(10) }
                return "synthetic-only"
            }
        }
        val users = OrganizationUsers(client, this)
        val store = users.integrations
        var copies = 0
        fun copy() = store.copyUrl { copies++ }
        users.apply(setOf(Change.UserPolicy(462)))
        users.open()
        advanceUntilIdle()
        store.open(bot)
        assertNull(store.state.value)
        users.apply(setOf(Change.UserPolicy(463)))
        advanceUntilIdle()
        store.open(bot)
        advanceUntilIdle()
        val form = IntegrationForm(service).destination(channel).copy(mode = IntegrationTopic.Single)
        for (invalid in listOf(form, form.copy(topic = "12345"), form.copy(topic = "news", events = emptySet()),
            form.copy(topic = "news", events = setOf("other")), form.copy(topic = "news").value("branches", "main,"))) {
            store.edit(invalid)
            copy()
        }
        advanceUntilIdle()
        assertEquals(0, reads)
        store.edit(form.copy(topic = "abc🎨"))
        copy()
        copy()
        advanceUntilIdle()
        assertTrue(store.state.value!!.copied)
        assertFalse("synthetic-only" in store.state.value.toString())
        assertEquals(1, copies)
        copy()
        runCurrent()
        catalog = catalog.copy(channels = emptyList())
        users.apply(setOf(Change.Channels))
        advanceUntilIdle()
        assertTrue(store.state.value!!.changed)
        assertNull(store.state.value!!.form)
        store.edit(IntegrationForm(service))
        copy()
        runCurrent()
        store.close()
        advanceUntilIdle()
        assertEquals(1, copies)
        assertNull(store.state.value)
        store.open(bot)
        advanceUntilIdle()
        store.edit(IntegrationForm(service))
        bot = bot.copy(botOwner = 3)
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        copy()
        advanceUntilIdle()
        assertEquals(3, reads)
        assertEquals(1, copies)
    }

    @Test fun `config export rechecks the reviewed bots, includes outgoing tokens and never publishes partial credentials`() = runTest {
        val actor = OrganizationUser(Person(1, "Alex"), UserRole.Member, true)
        val incoming = OrganizationUser(Person(7, "Build"), UserRole.Bot, true, botOwner = 1, botKind = BotKind.Incoming,
            botEmail = "build-bot@example.org")
        fun outgoing(id: Long) = incoming.copy(person = Person(id, "Relay $id"), botKind = BotKind.Outgoing, botEmail = "$id-bot@example.org")
        var rows = listOf(actor, incoming, outgoing(11), outgoing(10))
        val reads = mutableListOf<Long>()
        var failed: Long? = 11L
        val client = object : ChatClient by Client() {
            override val webOrigin = "https://example.org:8443"
            override suspend fun organizationUsers() = rows
            override suspend fun webhooks(ids: Set<Long>): Map<Long, WebhookService> {
                assertEquals(setOf(10L, 11L), ids)
                return ids.associateWith { WebhookService(WebhookConfig("https://example.org/hook", WebhookFormat.Zulip), "token-$it") }
            }
            override suspend fun botKey(id: Long, regenerate: Boolean): BotKey {
                assertFalse(regenerate)
                reads.add(id)
                withContext(NonCancellable) { delay(10) }
                if (failed == id) throw ChatFailure(Problem.Network)
                return BotKey("synthetic-$id")
            }
        }
        val users = OrganizationUsers(client, this)
        users.apply(setOf(Change.UserPolicy(463)))
        users.open()
        advanceUntilIdle()
        val exports = users.exports
        val writes = mutableListOf<String>()
        fun submit() = exports.export(exports.state.value!!, ExportDestination.File) { writes.add(it) }
        exports.open(incoming)
        assertTrue(reads.isEmpty())
        submit()
        submit()
        advanceUntilIdle()
        assertTrue(writes.single() == "[api]\nemail=build-bot@example.org\nkey=synthetic-7\nsite=https://example.org:8443\n")
        assertEquals(ExportDestination.File, exports.state.value!!.completed)
        exports.close()
        writes.clear()
        exports.open()
        submit()
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        assertEquals(Problem.Network, exports.state.value!!.problem)
        failed = null
        submit()
        advanceUntilIdle()
        assertTrue(writes.single() == listOf(10, 11).joinToString("") {
            "[]\nemail=$it-bot@example.org\nkey=synthetic-$it\nsite=https://example.org:8443\ntoken=token-$it\n"
        })
        assertFalse("synthetic-" in exports.state.value.toString() || "token-" in exports.state.value.toString())
        exports.close()
        writes.clear()
        exports.open()
        rows = rows.dropLast(1)
        submit()
        advanceUntilIdle()
        assertTrue(exports.state.value!!.changed)
        assertEquals(listOf(7L, 10L, 11L, 10L, 11L), reads)
        exports.close()
        exports.open(incoming)
        submit()
        runCurrent()
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        assertTrue(exports.state.value!!.changed)
        assertTrue(writes.isEmpty())
        exports.close()
        exports.open(incoming)
        submit()
        runCurrent()
        exports.close()
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        assertNull(exports.state.value)
    }

    @Test fun `bot pictures require a server limit and a current managed bot even after choosing a file`() = runTest {
        val actor = OrganizationUser(Person(1, "Alex"), UserRole.Member, true)
        var bot = OrganizationUser(Person(7, "Build"), UserRole.Bot, true, botOwner = 1, botKind = BotKind.Incoming,
            botAvatar = "/user_avatars/old.png")
        val writes = mutableListOf<Long>()
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(actor, bot)
            override suspend fun updateUser(id: Long, change: UserMutation) {
                writes.add(id)
                assertArrayEquals(byteArrayOf(3), (change as BotEdit.Picture).png)
                bot = bot.copy(botAvatar = "/user_avatars/new.png")
            }
        }
        val users = OrganizationUsers(client, this)
        users.open()
        advanceUntilIdle()
        assertFalse(UserAction.BotPicture in users.state.value!!.actions(1, bot))
        users.apply(setOf(Change.AvatarSettings(1, false)))
        advanceUntilIdle()
        users.begin(bot, UserAction.BotPicture)
        advanceUntilIdle()
        assertArrayEquals(byteArrayOf(1), users.previewBotAvatar(bot))
        users.save(BotEdit.Picture(byteArrayOf()))
        users.save(BotEdit.Picture(ByteArray(1048577)))
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        val bytes = byteArrayOf(3)
        users.save(BotEdit.Picture(bytes))
        bytes[0] = 4
        advanceUntilIdle()
        assertEquals(listOf(7L), writes)
        assertTrue(users.state.value!!.current(bot))
        users.begin(bot, UserAction.BotPicture)
        advanceUntilIdle()
        bot = bot.copy(botOwner = 2)
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        users.save(BotEdit.Picture(bytes))
        advanceUntilIdle()
        assertEquals(listOf(7L), writes)
    }

    @Test fun `webhook editor discards stale loads, blocks conflicting destinations and checks bot ownership`() = runTest {
        val actor = OrganizationUser(Person(1, "Alex"), UserRole.Member, true)
        var bot = OrganizationUser(Person(10, "Bridge"), UserRole.Bot, true, botOwner = 1, botKind = BotKind.Outgoing)
        var current = WebhookConfig("https://example.org/original", WebhookFormat.Slack)
        val next = current.copy(url = "https://example.org/update")
        var reads = 0
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(actor, bot)
            override suspend fun webhook(id: Long): WebhookService {
                assertEquals(10L, id)
                reads++
                val config = current
                withContext(NonCancellable) { delay(50) }
                return WebhookService(config, "synthetic-only")
            }
            override suspend fun updateUser(id: Long, change: UserMutation) {
                writes++
                if (writes == 1) throw ChatFailure(Problem.Network)
                current = (change as BotEdit.Webhook).updated
            }
        }
        val users = OrganizationUsers(client, this)
        fun editor() = users.state.value!!.edit!!
        users.open()
        advanceUntilIdle()
        assertEquals(0, reads)
        users.begin(bot, UserAction.Webhook)
        runCurrent()
        users.dismissWebhook()
        advanceUntilIdle()
        assertNull(users.state.value!!.edit)
        users.begin(bot, UserAction.Webhook)
        advanceUntilIdle()
        assertEquals(current, editor().webhook!!.input)
        assertFalse("synthetic-only" in editor().toString() || "example.org" in editor().toString())
        users.changeWebhook(next)
        users.save(BotEdit.Webhook(current, current.copy(format = WebhookFormat.Zulip)))
        users.apply(setOf(Change.BotService(11)))
        advanceUntilIdle()
        assertEquals(0, writes)
        assertEquals(2, reads)
        val change = editor().webhook!!.change
        users.save(change)
        advanceUntilIdle()
        assertEquals(Problem.Network, editor().problem)
        assertEquals(next, editor().webhook!!.input)
        current = current.copy(format = WebhookFormat.Zulip)
        users.apply(setOf(Change.BotService(10)))
        advanceUntilIdle()
        assertTrue(editor().webhook!!.conflict)
        users.save(editor().webhook!!.change)
        advanceUntilIdle()
        assertEquals(1, writes)
        users.dismissWebhook()
        users.begin(bot, UserAction.Webhook)
        advanceUntilIdle()
        users.changeWebhook(next)
        users.save(editor().webhook!!.change)
        advanceUntilIdle()
        assertEquals(next, current)
        assertNull(users.state.value!!.edit)
        users.begin(bot, UserAction.Webhook)
        advanceUntilIdle()
        bot = bot.copy(botOwner = 2)
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        assertNull(editor().webhook)
        users.save(change)
        advanceUntilIdle()
        assertEquals(2, writes)
    }

    @Test fun `bot creation rechecks permission, protects outgoing details and prevents replay after uncertain creation`() = runTest {
        val actor = OrganizationUser(Person(1, "Alex"), UserRole.Member, true)
        val input = NewBot("  Reports ", " reports ", BotKind.Outgoing, "https://example.org/hook?token=synthetic", WebhookFormat.Slack)
        assertTrue(input.valid)
        assertFalse("synthetic" in input.toString())
        for (invalid in listOf("http://example.org", "https://", "https://user@example.org", "https://example.org/#x", "https://example.org:70000"))
            assertFalse(input.copy(url = invalid).valid)
        var fullAccess = false
        var rows = listOf(actor)
        val writes = mutableListOf<NewBot>()
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = rows
            override suspend fun groups() = listOf(UserGroup(10, "Team", "", if (fullAccess) setOf(1) else emptySet(), emptySet()))
            override suspend fun createBot(input: NewBot): Long {
                writes.add(input)
                delay(50)
                rows = rows + OrganizationUser(Person(10, input.name), UserRole.Bot, true, botOwner = 1,
                    botKind = input.kind, botEmail = input.email("demo.example.org"))
                if (writes.size == 1) throw ChatFailure(Problem.Network)
                return 10
            }
        }
        val users = OrganizationUsers(client, this)
        val policy = BotPolicy(GroupPermission(emptySet(), setOf(10)), GroupPermission(setOf(1), emptySet()), domain = "demo.example.org")
        users.apply(setOf(Change.UserPolicy(510, bots = policy)))
        users.open()
        advanceUntilIdle()
        val bots = users.bots
        bots.open()
        advanceUntilIdle()
        fun setup() = bots.state.value!!
        assertEquals(listOf(BotKind.Incoming), setup().kinds)
        bots.edit(input)
        bots.create()
        assertTrue(writes.isEmpty())
        fullAccess = true
        users.apply(setOf(Change.Groups))
        advanceUntilIdle()
        assertTrue(setup().ready(users.state.value!!))
        bots.create()
        bots.create()
        bots.close()
        advanceUntilIdle()
        assertEquals(listOf(input.normalized), writes)
        assertEquals(Problem.Network, setup().failed)
        assertTrue(setup().nameUsed(users.state.value!!.users))
        assertTrue(setup().emailUsed(users.state.value!!.users))
        bots.create()
        advanceUntilIdle()
        assertEquals(1, writes.size)
        bots.edit(input.copy(name = "Updates", username = "updates", kind = BotKind.Incoming))
        bots.create()
        advanceUntilIdle()
        assertEquals("", writes.last().url)
        assertEquals(10L, setup().created)
        bots.create()
        advanceUntilIdle()
        assertEquals(2, writes.size)
    }

    @Test fun `bot management separates account roles, email usernames and stale ownership choices`() = runTest {
        val own = OrganizationUser(Person(1, "Alex"), UserRole.Owner, true)
        val admin = OrganizationUser(Person(2, "Maya"), UserRole.Administrator, true)
        val member = OrganizationUser(Person(3, "Sam"), UserRole.Member, true)
        val bot = OrganizationUser(Person(4, "Build"), UserRole.Bot, true, botOwner = 3, botKind = BotKind.Generic,
            botRole = UserRole.Member, botEmail = "build-bot@demo.example.org")
        val domain = "demo.example.org"
        val panel = UsersPanel(listOf(own, admin, member, bot), 447).copy(botDomain = domain)
        assertEquals(listOf(bot), panel.matching(UserFilter.MyBots, false, "BUILD-bot@", 3, emptySet()))
        assertEquals("build", bot.botUsername)
        assertTrue(UserAction.Rename in panel.actions(3, bot))
        assertFalse(UserAction.BotOwner in panel.actions(3, bot))
        assertFalse(UserAction.ChangeRole in panel.actions(3, bot))
        assertFalse(UserRole.Owner in panel.roles(2, bot))
        assertTrue(UserRole.Owner in panel.roles(1, bot))
        assertFalse(UserAction.ChangeRole in panel.copy(level = 129).actions(1, bot))
        assertFalse(UserAction.BotAddress in panel.copy(level = 446).actions(1, bot))
        assertTrue(BotEdit.Address("ci.run+1", domain).valid(panel, 3, bot, UserAction.BotAddress))
        for (invalid in listOf("", " ", "build", "a@b", ".a", "a.", "a..b"))
            assertFalse(BotEdit.Address(invalid, domain).valid(panel, 3, bot, UserAction.BotAddress))
        assertFalse(BotEdit.Address("ci", "wrong.org").valid(panel, 3, bot, UserAction.BotAddress))
        assertFalse(BotEdit.Owner(member).valid(panel, 1, bot, UserAction.BotOwner))
        assertFalse(BotEdit.Owner(bot).valid(panel, 1, bot, UserAction.BotOwner))
        assertFalse(admin.copy(active = false).canOwn(bot))
        assertFalse(member.copy(imported = true).canOwn(bot.copy(botOwner = null)))
        var recipient = admin
        val writes = mutableListOf<UserMutation>()
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(own, recipient, member, bot)
            override suspend fun updateUser(id: Long, change: UserMutation) { writes.add(change) }
        }
        val users = OrganizationUsers(client, this)
        users.apply(setOf(Change.UserPolicy(447, bots = BotPolicy(domain = domain))))
        users.open()
        advanceUntilIdle()
        users.begin(bot, UserAction.BotOwner)
        advanceUntilIdle()
        recipient = admin.copy(person = Person(2, "Maya Chen"))
        users.apply(setOf(Change.People))
        users.save(BotEdit.Owner(admin))
        advanceUntilIdle()
        users.save(BotEdit.Owner(admin))
        users.save(BotEdit.Owner(recipient))
        advanceUntilIdle()
        assertEquals(listOf(BotEdit.Owner(recipient)), writes)
    }

    @Test fun `bot owners and administrators can disable bots but restoring requires current creation permission and owner state`() = runTest {
        val member = OrganizationUser(Person(1, "Alex"), UserRole.Member, true)
        val admin = OrganizationUser(Person(2, "Sam"), UserRole.Administrator, true)
        val bot = OrganizationUser(Person(3, "Build"), UserRole.Bot, true, botOwner = 1, botKind = BotKind.Incoming)
        val other = member.copy(person = Person(4, "Lee"))
        val system = bot.copy(person = Person(5, "Zulip"), system = true)
        val rows = listOf(member, admin, bot, other, system)
        val panel = UsersPanel(rows)
        assertEquals(listOf(UserAction.Rename, UserAction.BotKey, UserAction.DeactivateBot), panel.actions(1, bot))
        assertEquals(listOf(UserAction.Rename, UserAction.BotOwner, UserAction.BotKey, UserAction.DeactivateBot), panel.actions(2, bot))
        assertTrue(panel.actions(4, bot).isEmpty())
        assertTrue(panel.actions(2, system).isEmpty())
        assertTrue(BotPolicy(legacy = 2).permits(member, BotKind.Incoming) { error("legacy") })
        assertFalse(BotPolicy(legacy = 2).permits(member, BotKind.Generic) { error("legacy") })
        assertTrue(BotPolicy(legacy = 3).permits(admin, BotKind.Generic) { error("legacy") })
        val target = bot.copy(active = false, botOwner = 4)
        var oldOwner = other.copy(active = false)
        var allowed = true
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(member.copy(role = UserRole.Owner), target, oldOwner)
            override suspend fun groups() = listOf(UserGroup(10, "Team", "", emptySet(), setOf(11)),
                UserGroup(11, "Hooks", "", if (allowed) setOf(1) else emptySet(), emptySet()))
            override suspend fun updateUser(id: Long, change: UserMutation) { writes++ }
        }
        val policy = BotPolicy(incoming = GroupPermission(emptySet(), setOf(10)))
        assertFalse(policy.permits(member, BotKind.Outgoing, client::groups))
        val users = OrganizationUsers(client, this)
        users.apply(setOf(Change.UserPolicy(516, bots = policy)))
        users.open()
        advanceUntilIdle()
        users.begin(target, UserAction.ReactivateBot)
        advanceUntilIdle()
        assertTrue(users.state.value!!.canRestoreBot)
        val transfer = UserMutation.ReactivateBot(BotOwnerState.Transfer)
        allowed = false
        users.apply(setOf(Change.Groups))
        users.save(transfer)
        advanceUntilIdle()
        assertFalse(users.state.value!!.canRestoreBot)
        users.save(transfer)
        allowed = true
        oldOwner = other
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        users.save(transfer)
        advanceUntilIdle()
        assertEquals(0, writes)
        users.save(UserMutation.ReactivateBot(BotOwnerState.Unchanged))
        advanceUntilIdle()
        assertEquals(1, writes)
    }

    @Test fun `managed status edits require admin access, preserve unrelated updates and defer to a newer event during save`() = runTest {
        val admin = OrganizationUser(Person(1, "Alex"), UserRole.Administrator, true)
        val member = OrganizationUser(Person(2, "Sam"), UserRole.Member, true)
        val rows = listOf(admin, member)
        assertFalse(UserAction.Status in UsersPanel(rows, 406).actions(1, member))
        assertFalse(UserAction.Status in UsersPanel(rows, 407).actions(2, admin))
        assertFalse(UserAction.Status in UsersPanel(rows, 407).actions(1, admin))
        val away = UserStatus("Busy", Emoji("car", "1f697"))
        var remote = away
        var rejected = true
        val writes = mutableListOf<UserMutation>()
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = rows
            override suspend fun userStatus(id: Long) = remote
            override suspend fun updateUser(id: Long, change: UserMutation) {
                assertEquals(2L, id)
                writes.add(change)
                delay(50)
                if (rejected) throw ChatFailure(Problem.Forbidden)
            }
        }
        val results = mutableListOf<UserStatus>()
        val users = OrganizationUsers(client, this) { _, status -> results.add(status) }
        users.apply(setOf(Change.UserPolicy(407)))
        users.open()
        advanceUntilIdle()
        users.begin(member, UserAction.Status)
        advanceUntilIdle()
        fun edit() = users.state.value!!.edit!!
        fun status() = edit().status!!
        fun save() = users.save(UserMutation.Status(status().original, status().value))
        fun event(value: UserStatus) {
            remote = value
            users.apply(setOf(Change.Statuses(mapOf(2L to value))))
        }
        assertEquals(away, status().input)
        users.changeStatus(away.copy(text = "🎨".repeat(61)))
        save()
        assertTrue(writes.isEmpty())
        val text = "🎨".repeat(60)
        users.changeStatus(away.copy(text = text))
        event(away.copy(emoji = null))
        assertEquals(UserStatus(text), status().value)
        save()
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, edit().problem)
        assertEquals(UserStatus(text), status().input)
        event(UserStatus("Back"))
        assertTrue(status().conflict)
        save()
        assertEquals(1, writes.size)
        users.cancel()
        rejected = false
        users.begin(member, UserAction.Status)
        advanceUntilIdle()
        users.changeStatus(UserStatus())
        save()
        event(UserStatus("In a meeting"))
        advanceUntilIdle()
        assertEquals(UserMutation.Status(UserStatus("Back"), UserStatus()), writes.last())
        assertTrue(results.isEmpty())
        assertNull(users.state.value!!.edit)
    }

    @Test fun `administrator profile edits merge untouched fields, keep failed changes and stop on conflicting updates`() = runTest {
        val owner = OrganizationUser(Person(1, "Alex"), UserRole.Owner, true)
        val member = OrganizationUser(Person(2, "Sam"), UserRole.Member, true)
        val team = ProfileField(1, "Team", FieldKind.ShortText, "Design", editable = false)
        val title = ProfileField(2, "Title", FieldKind.ShortText, "Lead")
        var fields = listOf(team, title, ProfileField(3, "Future", FieldKind.Unknown, ""))
        val writes = mutableListOf<UserMutation>()
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = listOf(owner, member)
            override suspend fun profile(id: Long) = Profile(member.person, member.role, fields = fields)
            override suspend fun updateUser(id: Long, change: UserMutation) {
                assertEquals(2L, id)
                writes.add(change)
                throw ChatFailure(Problem.Forbidden)
            }
        }
        val users = OrganizationUsers(client, this)
        users.open()
        advanceUntilIdle()
        users.begin(member, UserAction.Profile)
        advanceUntilIdle()
        fun edit() = users.state.value!!.edit!!
        assertEquals(listOf(team, title), edit().profile!!.fields)
        val newTeam = team.copy(value = "Product")
        users.changeField(newTeam)
        fields = listOf(team, title.copy(value = "Manager"))
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        assertEquals(listOf(newTeam, fields[1]), edit().profile!!.fields)
        val change = UserMutation.ProfileData(listOf(newTeam))
        users.save(change)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, edit().problem)
        assertEquals(change.fields, edit().profile!!.changes)
        fields = listOf(team.copy(value = "Engineering"), title)
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        assertTrue(edit().conflict)
        users.save(change)
        advanceUntilIdle()
        assertEquals(listOf(change), writes)
    }

    @Test fun `deactivation gates notification and irreversible actions by version and current nested permissions`() = runTest {
        val admin = OrganizationUser(Person(1, "Alex"), UserRole.Administrator, true)
        val member = OrganizationUser(Person(2, "Sam"), UserRole.Member, true)
        val owner = OrganizationUser(Person(3, "Jo"), UserRole.Owner, true)
        val rows = listOf(admin, member, owner)
        val panel = UsersPanel(rows)
        assertFalse(UserAction.Deactivate in panel.actions(1, admin))
        assertFalse(UserAction.Deactivate in panel.actions(1, owner))
        assertTrue(UserAction.Deactivate in panel.actions(3, admin))
        assertFalse(UserMutation.Deactivate("").valid(panel.copy(level = 134)))
        assertTrue(UserMutation.Deactivate("").valid(panel.copy(level = 135)))
        assertFalse(UserMutation.Deactivate(delete = setOf(UserDeletion.Profile)).valid(panel.copy(level = 458)))
        val remove = UserMutation.Deactivate("📬".repeat(2000), setOf(UserDeletion.PrivateMessages))
        assertFalse(remove.copy(comment = remove.comment + "!").valid(panel.copy(level = 459, deleteMessages = true)))
        var permission = setOf(1L)
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = rows
            override suspend fun groups() = listOf(UserGroup(4, "Parent", "", emptySet(), setOf(5)), UserGroup(5, "Child", "", permission, emptySet()))
            override suspend fun updateUser(id: Long, change: UserMutation) { writes++ }
        }
        val users = OrganizationUsers(client, this)
        users.apply(setOf(Change.UserPolicy(459, GroupPermission(emptySet(), setOf(4)))))
        users.open()
        advanceUntilIdle()
        users.begin(member, UserAction.Deactivate)
        advanceUntilIdle()
        assertTrue(remove.valid(users.state.value!!))
        permission = emptySet()
        users.apply(setOf(Change.Groups))
        users.save(remove)
        advanceUntilIdle()
        users.save(remove)
        advanceUntilIdle()
        assertEquals(0, writes)
        users.save(remove.copy(delete = setOf(UserDeletion.Profile)))
        advanceUntilIdle()
        assertEquals(1, writes)
    }

    @Test fun `administrators cannot grant ownership and role changes stop on stale identity or authority`() = runTest {
        val self = OrganizationUser(Person(1, "Alex"), UserRole.Owner, true)
        val member = OrganizationUser(Person(2, "Sam"), UserRole.Member, true)
        val bot = OrganizationUser(Person(3, "Build"), UserRole.Bot, true)
        val admin = OrganizationUser(Person(4, "Nora"), UserRole.Administrator, true)
        var rows = listOf(self, member, bot, admin)
        val panel = UsersPanel(rows)
        assertTrue(panel.roles(1, self).isEmpty())
        assertTrue(panel.roles(4, self).isEmpty())
        assertTrue(panel.actions(1, bot).isEmpty())
        assertTrue(panel.actions(2, admin).isEmpty())
        assertFalse(UserRole.Owner in panel.roles(4, member))
        assertTrue(UserRole.Owner in panel.roles(1, member))
        assertTrue(UserRole.Member in UsersPanel(rows + admin.copy(person = Person(5, "Jo"), role = UserRole.Owner)).roles(1, self))
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers() = rows
            override suspend fun updateUser(id: Long, change: UserMutation) {
                delay(50)
                if (++writes == 1) throw ChatFailure(Problem.Forbidden)
                rows = listOf(self, member.copy(role = (change as UserMutation.ChangeRole).role))
            }
        }
        val users = OrganizationUsers(client, this)
        users.open()
        advanceUntilIdle()
        users.begin(member, UserAction.ChangeRole)
        val promote = UserMutation.ChangeRole(UserRole.Owner)
        for (changed in listOf(listOf(self, member.copy(person = Person(2, "Renamed"))), listOf(self.copy(role = UserRole.Administrator), member))) {
            rows = changed
            users.invalidate()
            advanceUntilIdle()
            users.save(promote)
            advanceUntilIdle()
            assertEquals(0, writes)
        }
        rows = listOf(self, member)
        users.invalidate()
        advanceUntilIdle()
        users.save(promote)
        users.save(promote)
        users.cancel()
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, users.state.value!!.edit!!.problem)
        users.save(promote)
        users.invalidate()
        advanceUntilIdle()
        assertEquals(2, writes)
        assertNull(users.state.value!!.edit)
        assertEquals(2, users.state.value!!.users.count { it.role == UserRole.Owner })
    }

    @Test fun `organization directory honors role, muted IDs and account state and reconciles a racing refresh`() = runTest {
        var calls = 0
        val client = object : ChatClient by Client() {
            override suspend fun organizationUsers(): List<OrganizationUser> {
                val role = if (++calls == 1) UserRole.Guest else UserRole.Administrator
                withContext(NonCancellable) { delay(100) }
                return listOf(OrganizationUser(Person(2, "Maya"), role, true), OrganizationUser(me, UserRole.Owner, true),
                    OrganizationUser(Person(3, "May"), UserRole.Member, false), OrganizationUser(Person(4, "Build"), UserRole.Bot, true, 1),
                    OrganizationUser(Person(5, "Deploy"), UserRole.Bot, true, 2))
            }
        }
        val users = OrganizationUsers(client, this)
        users.invalidate()
        assertNull(users.state.value)
        users.open()
        runCurrent()
        repeat(3) { users.invalidate() }
        advanceUntilIdle()
        assertEquals(2, calls)
        val panel = users.state.value!!
        fun ids(filter: UserFilter, search: String = "", inactive: Boolean = false, muted: Set<Long> = emptySet()) =
            panel.matching(filter, inactive, search, 1, muted).map { it.person.id }
        assertEquals(listOf(1L, 2L), ids(UserFilter.Administrators))
        assertEquals(listOf(1L), ids(UserFilter.Administrators, muted = setOf(2)))
        assertEquals(listOf(2L), ids(UserFilter.People, "#2"))
        assertEquals(listOf(3L), ids(UserFilter.People, " MAY ", inactive = true))
        assertEquals(listOf(4L), ids(UserFilter.MyBots))
        assertEquals(listOf(4L, 5L), ids(UserFilter.Bots))
        users.invalidate()
        runCurrent()
        users.close()
        advanceUntilIdle()
        assertNull(users.state.value)
    }

    @Test fun `personal keys reject stale unlocks and recheck identity before exposing or replacing anything`() = runTest {
        val base = Client()
        val self = base.myAccount()
        var profile = self
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun myAccount() = profile
        }
        val account = AccountDetails(client, this, KeyStorage { api, reviewed ->
            assertSame(client, api)
            writes++
            KeyReplacement(api.regeneratePersonalKey(reviewed), false)
        })
        val keys = account.keys
        fun panel() = keys.state.value!!
        account.open()
        advanceUntilIdle()
        account.openKeys()
        val stale = panel()
        keys.back()
        account.openKeys()
        keys.deviceAuthenticated(stale)
        assertEquals(KeyStep.Locked, panel().step)
        profile = self.copy(person = Person(42, "Other"))
        keys.deviceAuthenticated(panel())
        advanceUntilIdle()
        assertNull(panel().key)
        assertEquals(Problem.Credentials, panel().problem)
        profile = self
        keys.password(panel(), "alex", "do-not-retain")
        advanceUntilIdle()
        assertEquals(KeyStep.Unlocked, panel().step)
        assertFalse(panel().toString().contains("synthetic-current"))
        assertFalse(panel().toString().contains("do-not-retain"))
        keys.review()
        val canceled = panel()
        keys.back()
        keys.review()
        keys.replace(canceled)
        assertEquals(KeyStep.Review, panel().step)
        profile = self.copy(active = false)
        keys.replace(panel())
        advanceUntilIdle()
        assertEquals(0, writes)
        assertNull(panel().key)
        profile = self
        keys.deviceAuthenticated(panel())
        advanceUntilIdle()
        keys.review()
        val reviewed = panel()
        keys.replace(reviewed)
        keys.replace(reviewed)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(KeyStep.Replaced, panel().step)
        assertEquals(Problem.Storage, panel().problem)
        assertEquals("synthetic-next", panel().key!!.value)
        assertEquals(1, keys.generation.value)
        account.apply(setOf(Change.AccountChanged))
        advanceUntilIdle()
        assertNull(keys.state.value)
    }

    @Test fun `key replacement completes after pause without leaking a late result or replaying an uncertain request`() = runTest {
        val client = Client()
        var writes = 0
        var committed = false
        val keys = PersonalKeys(client, this, KeyStorage { api, reviewed ->
            writes++
            delay(100)
            if (writes == 1) throw ChatFailure(Problem.Network)
            committed = true
            KeyReplacement(api.regeneratePersonalKey(reviewed), true)
        })
        fun panel() = keys.state.value!!
        suspend fun submit() {
            keys.open(client.myAccount())
            keys.deviceAuthenticated(panel())
            advanceUntilIdle()
            keys.review()
            keys.replace(panel())
            runCurrent()
        }
        submit()
        advanceUntilIdle()
        assertEquals(KeyStep.Unconfirmed, panel().step)
        assertEquals(KeyNotice.Unconfirmed, keys.notice.value)
        assertNull(panel().key)
        keys.review()
        keys.replace(panel())
        advanceUntilIdle()
        assertEquals(1, writes)
        keys.back()
        submit()
        keys.clear()
        assertNull(panel().key)
        advanceUntilIdle()
        assertTrue(committed)
        assertEquals(2, writes)
        assertNull(keys.state.value)
        assertEquals(KeyNotice.Replaced, keys.notice.value)
        keys.dismissNotice()
        assertNull(keys.notice.value)
    }

    @Test fun `organization deletion choices enforce both bounds and the remaining demo lifetime`() {
        val restricted = DeletionPolicy(14, 30)
        assertFalse(restricted.allows(null)); assertFalse(restricted.allows(0)); assertFalse(restricted.allows(13))
        assertTrue(restricted.allows(14)); assertTrue(restricted.allows(30)); assertFalse(restricted.allows(31))
        assertTrue(DeletionPolicy(14, null).allows(null)); assertTrue(DeletionPolicy(null, 30).allows(0))
        assertFalse(DeletionPolicy(0, null).valid); assertFalse(DeletionPolicy(20, 10).valid)
        val demo = DeletionPolicy(null, null, 3 * 86400L)
        val configured = demo.limits(1, true)!!
        assertFalse(configured.allows(null)); assertTrue(configured.allows(0)); assertTrue(configured.allows(2)); assertFalse(configured.allows(3))
        assertEquals(0, demo.limits(1, false)!!.maximum)
        assertNull(demo.limits(3 * 86400L, true))
    }

    @Test fun `organization deactivation requires the reviewed host policy and fresh owner identity`() = runTest {
        var actor = Profile(Person(1, "Alex"), UserRole.Owner)
        var policy = DeletionPolicy(14, null)
        val writes = mutableListOf<Int?>()
        var exits = 0
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = actor.role
            override suspend fun myAccount() = actor
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, true),
                level = 332, profile = OrganizationProfile("Office", ""), deletion = policy)
            override suspend fun deactivateOrganization(days: Int?) { writes.add(days); delay(100) }
        }
        val settings = OrganizationSettings(client, this) {}
        val editor = settings.deactivation
        fun panel() = editor.state.value!!
        fun start() {
            settings.open(); advanceUntilIdle()
            settings.openDeactivation(settings.state.value!!); advanceUntilIdle()
        }
        fun submit() = editor.submit(panel()) { exits++ }
        start()
        assertEquals(ClosureStage.Choose, panel().stage)
        editor.choose(DeletionChoice.Later, "13"); editor.review(); assertFalse(panel().valid)
        editor.choose(DeletionChoice.Later, "0"); editor.review(); assertFalse(panel().valid)
        editor.choose(DeletionChoice.Immediately); editor.review(); assertFalse(panel().valid)
        editor.choose(DeletionChoice.Keep); editor.review(); editor.confirm("wrong"); submit()
        assertFalse(panel().confirmed)
        editor.confirm(panel().host); val stale = panel(); editor.back(); editor.review()
        assertTrue(panel().confirmation.isEmpty()); editor.submit(stale) { exits++ }
        editor.confirm(panel().host); policy = DeletionPolicy(14, 30); submit(); advanceUntilIdle()
        assertEquals(ClosureStage.Changed, panel().stage)
        editor.back(); start(); editor.choose(DeletionChoice.Later, "21"); editor.review(); editor.confirm(panel().host)
        actor = actor.copy(person = Person(2, "Someone else")); submit(); advanceUntilIdle()
        assertEquals(ClosureStage.Changed, panel().stage); assertTrue(writes.isEmpty())
        actor = actor.copy(person = client.me, role = UserRole.Administrator); editor.back(); start()
        assertNull(editor.state.value); assertNull(settings.state.value!!.deletion)
        actor = actor.copy(role = UserRole.Owner); start()
        editor.choose(DeletionChoice.Later, "21"); editor.review(); editor.confirm(panel().host)
        submit(); submit(); runCurrent(); editor.back(); settings.close(); settings.apply(setOf(Change.AccessDenied))
        assertEquals(ClosureStage.Submitting, panel().stage); assertEquals(0, exits)
        advanceUntilIdle(); submit(); assertEquals(ClosureStage.Done, panel().stage)
        assertEquals(listOf(21), writes); assertEquals(1, exits)
    }

    @Test fun `a changed review or lost organization deactivation response never resends`() = runTest {
        val defaults = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, true), level = 530,
            profile = OrganizationProfile("Office", ""), deletion = DeletionPolicy(null, null))
        var calls = 0
        val client = object : ChatClient by Client() {
            override suspend fun myAccount() = Profile(me, UserRole.Owner)
            override suspend fun organizationDefaults() = defaults
            override suspend fun deactivateOrganization(days: Int?) {
                calls++; assertNull(days); throw ChatFailure(Problem.Network)
            }
        }
        val editor = OrganizationDeactivation(client, this, { 100L }) {}
        fun open(): ClosurePanel {
            editor.open(OrganizationPanel(owner = true, profile = defaults.profile, deletion = defaults.deletion))
            advanceUntilIdle(); editor.choose(DeletionChoice.Keep); editor.review(); editor.confirm(editor.state.value!!.host)
            return editor.state.value!!
        }
        val first = open(); editor.invalidate(); editor.submit(first) { fail() }; advanceUntilIdle()
        assertEquals(0, calls); editor.back()
        val second = open(); editor.submit(second) { fail() }; advanceUntilIdle()
        assertEquals(ClosureStage.Unconfirmed, editor.state.value!!.stage)
        editor.submit(second) { fail() }; editor.submit(editor.state.value!!) { fail() }; advanceUntilIdle()
        assertEquals(1, calls)
    }

    @Test fun `self deactivation needs confirmation and signs out just once after a successful response`() = runTest {
        var requests = 0
        var exits = 0
        val client = object : ChatClient by Client() {
            override suspend fun deactivateSelf() {
                delay(50)
                if (++requests == 1) throw ChatFailure(Problem.LastOwner)
            }
        }
        val details = AccountDetails(client, this)
        details.open()
        advanceUntilIdle()
        details.confirmDeactivation()
        details.back()
        advanceUntilIdle()
        details.deactivate { exits++ }
        advanceUntilIdle()
        assertEquals(0, requests)
        details.confirmDeactivation()
        details.deactivate { exits++ }
        details.back()
        details.apply(setOf(Change.AccountChanged))
        advanceUntilIdle()
        assertEquals(Problem.LastOwner, details.panel.value!!.problem)
        assertEquals(0, exits)
        details.back()
        advanceUntilIdle()
        details.confirmDeactivation()
        details.deactivate { exits++ }
        details.close()
        details.deactivate { exits++ }
        advanceUntilIdle()
        assertEquals(Deactivation.Done, details.panel.value!!.deactivation)
        details.deactivate { exits++ }
        advanceUntilIdle()
        assertEquals(2, requests)
        assertEquals(1, exits)
    }

    @Test fun `account edits recheck rules and reject silently ignored renames`() = runTest {
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun changeName(name: String): Profile {
                writes++
                delay(50)
                return if (writes == 1) myAccount() else myAccount().copy(person = me.copy(name = name))
            }
        }
        val details = AccountDetails(client, this)
        val rules = AccountRules(false, false, true, 8, 24)
        details.open()
        advanceUntilIdle()
        details.edit(AccountField.Name)
        assertNull(details.panel.value!!.field)
        details.apply(setOf(Change.AccountPolicy(rules)))
        details.edit(AccountField.Name)
        for (invalid in listOf(" ", "a@b", "Alex|12", "A\u200bB", "🎉".repeat(101))) details.saveName(invalid)
        advanceUntilIdle()
        assertEquals(0, writes)
        val locked = rules.copy(nameRestricted = true, emailRestricted = true)
        assertTrue(locked.allows(client.myAccount().copy(role = UserRole.Owner), AccountField.Email))
        details.apply(setOf(Change.AccountPolicy(locked)))
        details.saveName("New name")
        advanceUntilIdle()
        assertEquals(0, writes)
        details.apply(setOf(Change.AccountPolicy(rules)))
        details.saveName("New name")
        details.saveName("Second tap")
        details.back()
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, details.panel.value!!.problem)
        assertEquals(AccountField.Name, details.panel.value!!.field)
        assertEquals("Alex", details.name.value)
        details.saveName("  New name ")
        advanceUntilIdle()
        assertEquals("New name", details.name.value)
        assertEquals(AccountField.Name, details.panel.value!!.completed)
    }

    @Test fun `confirmation requests retain the verified address and password limits count unicode characters`() = runTest {
        var passwords = 0
        val emails = mutableListOf<String>()
        val client = object : ChatClient by Client() {
            override suspend fun requestEmail(email: String) { emails.add(email) }
            override suspend fun changePassword(current: String, replacement: String) { passwords++ }
        }
        val details = AccountDetails(client, this)
        details.apply(setOf(Change.AccountPolicy(AccountRules(false, false, true, 8, 10))))
        details.open()
        advanceUntilIdle()
        details.edit(AccountField.Email)
        for (email in listOf("bad", "alex@example.org", " new@example.org ")) {
            details.requestEmail(email)
            advanceUntilIdle()
        }
        assertEquals(listOf("new@example.org"), emails)
        assertEquals("alex@example.org", details.panel.value!!.profile!!.email)
        details.edit(AccountField.Password)
        details.savePassword("demo", "🎉".repeat(6))
        details.savePassword("demo", "x".repeat(11))
        details.savePassword("demo", "🎉".repeat(8))
        advanceUntilIdle()
        assertEquals(1, passwords)
        assertEquals(AccountField.Password, details.panel.value!!.completed)
    }

    @Test fun `profile references use exact visible IDs and Back reloads the previous person even after a failed lookup`() = runTest {
        val maya = Person(2, "Maya")
        val lee = Person(6, "Lee")
        val hidden = Person(7, "#7")
        val team = ProfileField(3, "Team", FieldKind.People, "[2,6,7]", people = listOf(maya, lee, hidden), unresolvedPeople = setOf(7L))
        val site = ProfileField(4, "Site", FieldKind.External, "alex", provider = "directory")
        var email: String? = "alex@example.org"
        val reads = mutableListOf<Long>()
        val client = object : ChatClient by Client() {
            override suspend fun profile(id: Long): Profile {
                reads.add(id)
                return when (id) {
                    me.id -> Profile(me, fields = listOf(team, site), email = email)
                    maya.id -> Profile(maya, avatar = "/avatar", fields = listOf(team))
                    else -> Profile(maya)
                }
            }
        }
        val profiles = Profiles(client, this)
        profiles.open(1)
        advanceUntilIdle()
        profiles.openPerson(1, team, maya)
        assertNull(profiles.website(1, site))
        profiles.apply(setOf(Change.Registered, Change.MutedUsers(setOf(6L)), Change.ExternalAccounts(
            mapOf("directory" to "https://example.org/%(username)s"))))
        advanceUntilIdle()
        assertEquals("https://example.org/alex", profiles.website(1, site)?.url)
        assertNull(profiles.website(1, site.copy(value = "other")))
        assertEquals(listOf(maya), profiles.fieldLinks.value!!.people(1, team))
        profiles.openPerson(1, team, lee)
        profiles.openPerson(1, team, hidden)
        profiles.openPerson(1, team, maya.copy(name = "other"))
        profiles.openPerson(2, team, maya)
        assertEquals(1L, profiles.state.value?.profile?.person?.id)
        profiles.openPerson(1, team, maya)
        advanceUntilIdle()
        assertEquals(maya, profiles.state.value?.profile?.person)
        profiles.picture()
        profiles.back()
        profiles.muted(emptySet())
        profiles.openPerson(2, team, lee)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, profiles.state.value?.problem)
        assertNull(profiles.state.value?.profile)
        profiles.back()
        advanceUntilIdle()
        assertEquals(maya, profiles.state.value?.profile?.person)
        email = null
        profiles.back()
        advanceUntilIdle()
        assertEquals(client.me, profiles.state.value?.profile?.person)
        assertNull(profiles.state.value?.profile?.email)
        assertEquals(listOf(1L, 1L, 2L, 6L, 2L, 1L), reads)
        profiles.back()
        assertNull(profiles.state.value)
    }

    @Test fun `profile websites require current field data and the active registration`() = runTest {
        val client = Client()
        val site = ProfileField(4, "Site", FieldKind.External, "alex", provider = "directory")
        client.fields = listOf(site)
        client.directory = listOf(client.me)
        val profiles = Profiles(client, this)
        val ready = setOf(Change.Registered, Change.MutedUsers(emptySet()))
        val patterns = Change.ExternalAccounts(mapOf("directory" to "https://example.org/%(username)s"))
        profiles.apply(ready + patterns)
        profiles.open(1)
        advanceUntilIdle()
        assertNotNull(profiles.website(1, site))
        val updated = site.copy(value = "alexander")
        client.fields = listOf(updated)
        profiles.apply(setOf(Change.ProfileFields))
        assertNull(profiles.website(1, site))
        advanceUntilIdle()
        assertNull(profiles.website(1, site))
        assertNotNull(profiles.website(1, updated))
        profiles.apply(setOf(Change.Disconnected))
        assertNull(profiles.website(1, updated))
        profiles.apply(ready)
        advanceUntilIdle()
        assertNull(profiles.website(1, updated))
        profiles.apply(setOf(Change.Registered, patterns))
        advanceUntilIdle()
        assertNull(profiles.fieldLinks.value)
    }

    @Test fun `Back mutes and lost access cancel late responses from profile fields`() = runTest {
        val client = Client()
        val maya = Person(2, "Maya")
        val team = ProfileField(3, "Team", FieldKind.People, "[2]", people = listOf(maya))
        client.fields = listOf(team)
        client.directory = listOf(client.me, maya)
        val profiles = Profiles(client, this)
        profiles.apply(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        profiles.open(1)
        advanceUntilIdle()
        profiles.openPerson(1, team, maya)
        runCurrent()
        profiles.back()
        advanceUntilIdle()
        assertEquals(client.me, profiles.state.value?.profile?.person)
        profiles.openPerson(1, team, maya)
        runCurrent()
        profiles.muted(setOf(2L))
        advanceUntilIdle()
        assertNull(profiles.state.value)
        profiles.muted(emptySet())
        profiles.open(1)
        advanceUntilIdle()
        profiles.openPerson(1, team, maya)
        runCurrent()
        profiles.apply(setOf(Change.AccessDenied, Change.Disconnected))
        advanceUntilIdle()
        assertNull(profiles.state.value)
        assertNull(profiles.fieldLinks.value)
    }

    @Test fun `profile owners use the current directory and never substitute missing private muted or deleted identities`() = runTest {
        val owner = OrganizationUser(Person(8, "Robin"), UserRole.Member, active = false)
        val bot = Profile(Person(9, "Reports"), UserRole.Bot, accountKind = AccountKind.Bot,
            bot = ProfileBot(BotKind.Generic, ProfileOwner.Assigned(8)))
        var rows: List<OrganizationUser>? = null
        var reads = 0
        val client = object : ChatClient by Client() {
            override suspend fun profileByEmail(email: String) = bot
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
                assertEquals(setOf(8L), ids)
                reads++
                return rows ?: throw ChatFailure(Problem.Forbidden)
            }
        }
        val cache = WorkspaceCache().apply { clear(registered = true); users = UserIndex(listOf(owner)) }
        var muted: Set<Long>? = emptySet()
        val profiles = Profiles(client, this, cache) { muted }
        fun lookup(): ProfileOwner {
            profiles.lookup("reports-bot@demo.example.org")
            advanceUntilIdle()
            val panel = requireNotNull(profiles.state.value)
            assertNull(panel.problem)
            assertEquals(bot.person, panel.profile?.person)
            return requireNotNull(panel.profile?.bot?.owner)
        }
        assertEquals(ProfileOwner.Visible(owner.person, false), lookup())
        cache.clearDirectories()
        for (hidden in listOf(null, setOf(8L), setOf(9L))) {
            muted = hidden
            assertEquals(ProfileOwner.Unavailable, lookup())
        }
        assertEquals(0, reads)
        muted = emptySet()
        for (result in listOf(null, emptyList(), listOf(owner, owner), listOf(owner.copy(person = client.me)),
                listOf(owner.copy(deleted = true)), listOf(owner.copy(imported = true)), listOf(owner.copy(system = true)),
                listOf(owner.copy(role = UserRole.Bot)), listOf(owner.copy(botIdentityKnown = false)))) {
            rows = result
            assertEquals(ProfileOwner.Unavailable, lookup())
        }
        rows = listOf(owner.copy(active = true))
        assertEquals(ProfileOwner.Visible(owner.person, true), lookup())
    }

    @Test fun `a live ownership change replaces a delayed owner and access loss clears the profile`() = runTest {
        val base = Client()
        var owner = Person(2, "Maya")
        val client = object : ChatClient by base {
            override suspend fun profile(id: Long) = Profile(Person(id, "Reports"), UserRole.Bot, accountKind = AccountKind.Bot,
                bot = ProfileBot(BotKind.Incoming, ProfileOwner.Assigned(owner.id)))
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
                val person = owner
                if (person.id == 2L) withContext(NonCancellable) { delay(300) }
                return listOf(OrganizationUser(person, UserRole.Member, true))
            }
        }
        val store = WorkspaceStore(client, this)
        val queue = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        val profiles = store.profiles
        profiles.open(7, linked = true)
        runCurrent()
        fun ownerOnCard() = profiles.state.value?.profile?.bot?.owner
        assertEquals(ProfileOwner.Assigned(2), ownerOnCard())
        owner = Person(3, "Sam")
        base.updates.emit(setOf(Change.People))
        advanceUntilIdle()
        assertEquals(ProfileOwner.Visible(owner, true), ownerOnCard())
        assertEquals(7L, profiles.state.value?.linkedId)
        store.mutes.apply(setOf(owner.id))
        assertEquals(ProfileOwner.Unavailable, ownerOnCard())
        base.updates.emit(setOf(Change.Disconnected))
        runCurrent()
        assertNull(ownerOnCard())
        base.updates.emit(setOf(Change.Registered, Change.MutedUsers(setOf(3L))))
        advanceUntilIdle()
        assertEquals(ProfileOwner.Unavailable, ownerOnCard())
        base.updates.emit(setOf(Change.AccessDenied))
        runCurrent()
        assertNull(profiles.state.value)
        queue.cancelAndJoin()
    }

    @Test fun `email visibility revocation wins over a delayed profile lookup and channel navigation`() = runTest {
        val client = object : ChatClient by Client() {
            override suspend fun profile(id: Long): Profile {
                delay(100)
                return Profile(Person(id, "Maya"), email = "maya@example.org")
            }
        }
        val profiles = Profiles(client, this)
        profiles.open(2)
        runCurrent()
        profiles.emails(mapOf(2L to null))
        advanceUntilIdle()
        assertNull(profiles.state.value!!.profile!!.email)
        profiles.emails(mapOf(2L to "updated@example.org"))
        assertEquals("updated@example.org", profiles.state.value!!.profile!!.email)
        profiles.channels()
        profiles.emails(mapOf(2L to null))
        advanceUntilIdle()
        profiles.back()
        assertNull(profiles.state.value!!.profile!!.email)
    }

    @Test fun `profile pictures enforce account limits and retain the editor after a failed upload`() = runTest {
        val client = Client()
        val profiles = Profiles(client, this)
        profiles.configure(Change.AvatarSettings(1, false))
        profiles.open(client.me.id)
        advanceUntilIdle()
        profiles.picture()
        profiles.savePicture(ByteArray(1048577))
        profiles.configure(Change.AvatarSettings(1, true))
        profiles.savePicture(byteArrayOf(1))
        advanceUntilIdle()
        assertEquals(0, client.pictures)
        profiles.configure(Change.AvatarSettings(1, false))
        client.fail = true
        profiles.savePicture(byteArrayOf(1))
        advanceUntilIdle()
        assertTrue(profiles.state.value!!.picture)
        assertEquals(Problem.Forbidden, profiles.state.value!!.problem)
        client.fail = false
        profiles.savePicture(byteArrayOf(1))
        advanceUntilIdle()
        assertEquals("/user_avatars/1.png", profiles.state.value!!.profile!!.avatar)
        profiles.picture()
        profiles.savePicture(null)
        advanceUntilIdle()
        assertNull(profiles.state.value!!.profile!!.avatar)
        assertFalse(profiles.canChangePicture(Profile(Person(2, "Sam"), UserRole.Owner), profiles.avatarSettings.value))
    }

    @Test fun `reader retry filters muted people and late receipts cannot reopen after access is revoked`() = runTest {
        val base = Client()
        var calls = 0
        val client = object : ChatClient by base {
            override suspend fun readers(id: Long): Set<Long> {
                calls++
                if (calls == 1) throw ChatFailure(Problem.Network)
                withContext(NonCancellable) { delay(100) }
                return setOf(1, 2, 3)
            }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, receipts = true))))
        advanceUntilIdle()
        val inspect = Action.Inspect(3, Detail.Readers)
        store.dispatch(inspect)
        advanceUntilIdle()
        assertEquals(Problem.Network, (store.state.value.inspection!!.info as MessageInfo.Readers).problem)
        store.dispatch(inspect)
        advanceUntilIdle()
        val message = store.state.value.messages.single { it.id == 3L }
        val view = store.state.value.inspection!!
        assertEquals(setOf(3L), view.participants(message, setOf(2))!!.ids)
        assertNull(view.participants(message.copy(id = 9), emptySet()))
        store.dispatch(inspect)
        runCurrent()
        base.updates.emit(setOf(Change.MessageRules(MessagePolicy(525))))
        advanceUntilIdle()
        assertNull(store.state.value.inspection)
        assertEquals(3, calls)
        job.cancel()
    }

    @Test fun `voter inspection follows the chosen option across vote changes and hides collapsed polls`() {
        val view = Inspection(3, Detail.Voters, item = "canned,2")
        val option = WidgetItem("canned,2", "Blue", voters = setOf(2, 3))
        val poll = MessageWidget(WidgetKind.Poll, "Color", listOf(WidgetItem("canned,1", "Green", voters = setOf(4)), option))
        val message = Message(3, Person(1, "Alex"), first, 0, "", false, widget = poll)
        assertEquals(MessageParticipants(setOf(3), "Blue"), view.participants(message, setOf(2)))
        val updated = message.copy(widget = poll.apply(WidgetAction.Vote(option.key, true), 1, 1))
        assertEquals(setOf(1L, 3L), view.participants(updated, setOf(2))!!.ids)
        assertNull(view.participants(updated.copy(collapsed = true), emptySet()))
        assertNull(view.participants(updated.copy(widget = null), emptySet()))
    }

    @Test fun `reaction identities group aliases but separate reused names and hide muted people`() {
        val old = Emoji("ship", "5", "realm_emoji")
        val new = old.copy(code = "7")
        val message = Message(10, Person(1, "Alex"), first, 0, "hello", true, reactions = listOf(
            Reaction(old, 1), Reaction(old.copy(name = "boat"), 2), Reaction(new, 3)))
        assertTrue(message.inlineReactions())
        assertEquals(mapOf(old to listOf(1L, 2L), new to listOf(3L)), message.reactors(emptySet()))
        assertEquals(mapOf(old to listOf(1L)), message.reactors(setOf(2, 3)))
        assertFalse(message.copy(reactions = message.reactions + Reaction(new, 4)).inlineReactions())
        assertTrue(message.copy(collapsed = true).reactors(emptySet()).isEmpty())
        assertTrue(MessagePolicy(receipts = false).canInspect(message, 1, Detail.Reactions))
        assertFalse(MessagePolicy().canInspect(message.copy(collapsed = true), 1, Detail.Reactions))
        val values = mapOf(Preference.ReactionNames to Setting.Toggle(true))
        assertNull(PreferenceState(values, featureLevel = 124).reactionNames)
        assertEquals(true, PreferenceState(values, featureLevel = 125).reactionNames)
    }

    @Test fun `enter to send requires a supported account value and a live change supersedes an in-flight save`() = runTest {
        val settings = Preferences(Client(), this)
        val key = Preference.EnterSends
        fun snapshot(level: Int) = settings.apply(Change.Preferences(mapOf(key to Setting.Toggle(false)), featureLevel = level), true)
        assertNull(settings.state.value.enterSends)
        snapshot(80)
        settings.set(key, Setting.Toggle(true))
        assertNull(settings.state.value.saving)
        assertNull(settings.state.value.enterSends)
        snapshot(81)
        settings.set(key, Setting.Toggle(true))
        runCurrent()
        assertEquals(key, settings.state.value.saving)
        assertEquals(true, settings.state.value.enterSends)
        settings.apply(Change.Preferences(mapOf(key to Setting.Toggle(false))), false)
        advanceUntilIdle()
        assertEquals(false, settings.state.value.enterSends)
        settings.set(key, Setting.Toggle(true))
        advanceUntilIdle()
        assertEquals(true, settings.state.value.enterSends)
    }

    @Test fun `unstar reviews bind the exact scope visit and total and reconcile an interrupted write only once`() = runTest {
        val source = Client()
        val attempts = mutableListOf<StarScope>()
        val client = object : ChatClient by source {
            override suspend fun unstar(scope: StarScope) {
                attempts += scope
                delay(50)
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 155),
            Change.MutedUsers(emptySet()), Change.StarCount(3)))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("preserve"))
        advanceUntilIdle()
        fun review() = requireNotNull(store.state.value.starReview(155))
        val previous = review()
        assertNull(store.state.value.starReview(154))
        assertEquals(StarScope.Topic(first), previous.scope)
        source.updates.emit(setOf(Change.StarCount(4)))
        runCurrent()
        store.dispatch(Action.Unstar(previous))
        val before = review()
        store.dispatch(Action.Find("is:starred sender:me"))
        advanceUntilIdle()
        assertNull(store.state.value.starReview(155))
        store.dispatch(Action.Back)
        advanceUntilIdle()
        store.dispatch(Action.Unstar(before))
        assertTrue(attempts.isEmpty())
        val action = Action.Unstar(review())
        val fetches = source.fetches
        repeat(2) { store.dispatch(action) }
        advanceUntilIdle()
        assertEquals(listOf(StarScope.Topic(first)), attempts)
        assertEquals(fetches + 1, source.fetches)
        assertEquals(Problem.Unstar, store.state.value.problem)
        assertEquals("preserve", store.state.value.draft)
        store.dispatch(Action.Find("is:starred"))
        advanceUntilIdle()
        assertEquals(StarScope.Account, review().scope)
        job.cancel()
    }

    @Test fun `star count follows the active registration across navigation rather than loaded pages`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.StarCount(1042)))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        assertEquals(1042, store.state.value.starCount)
        client.updates.emit(setOf(Change.StarCount(1041)))
        advanceUntilIdle()
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(1041, store.state.value.starCount)
        client.updates.emit(setOf(Change.Registered))
        advanceUntilIdle()
        assertNull(store.state.value.starCount)
        job.cancel()
    }

    @Test fun `emoticon settings are available independently of reaction name support`() {
        val values = mapOf(Preference.Emoticons to Setting.Toggle(false))
        assertFalse(PreferenceState(values, featureLevel = 79).available(Preference.Emoticons))
        val state = PreferenceState(values, featureLevel = 80)
        assertTrue(state.emojiSettings)
        assertEquals(false, state.emoticons)
        assertNull(state.reactionNames)
        assertFalse(PreferenceState(featureLevel = 525).emojiSettings)
    }

    @Test fun `reaction names batch visible IDs, cancel stale loads and recover without losing identities`() = runTest {
        val calls = mutableListOf<Set<Long>>()
        var fail = false
        val client = object : ChatClient by Client() {
            override suspend fun peopleById(ids: Set<Long>): List<Person> {
                calls += ids
                delay(500)
                if (fail) throw ChatFailure(Problem.Network)
                return ids.filterNot { it == 9L }.map { Person(it, "User $it") }
            }
        }
        val names = TranscriptPeople(client, this)
        names.show(setOf(1, 2, 3))
        advanceTimeBy(300)
        names.show(setOf(1, 4, 9))
        advanceUntilIdle()
        assertEquals(listOf(setOf(2L, 3L), setOf(4L, 9L)), calls)
        assertEquals(setOf(1L, 4L), names.state.value.people.keys)
        fail = true
        names.show(setOf(4, 5, 9))
        advanceUntilIdle()
        assertEquals(setOf(5L), calls.last())
        assertEquals(Problem.Network, names.state.value.problem)
        assertEquals(setOf(4L), names.state.value.people.keys)
        fail = false
        names.resolve()
        advanceUntilIdle()
        assertNull(names.state.value.problem)
        assertEquals(setOf(4L, 5L), names.state.value.people.keys)
        names.invalidate()
        advanceUntilIdle()
        assertEquals(setOf(4L, 5L, 9L), calls.last())
        names.show(emptySet())
        assertTrue(names.state.value.people.isEmpty())
    }

    @Test fun `notification preferences reject unavailable choices and out of range batching times`() = runTest {
        val preferences = Preferences(Client(), this)
        val options = NotificationOptions(listOf("ding", "upstairs"), push = false, digest = true, cloud = false)
        val values = mapOf(Preference.DirectPush to Setting.Toggle(false), Preference.DesktopSound to Setting.Sound("ding"),
            Preference.EmailDelay to Setting.Delay(120), Preference.AutoFollow to Setting.Policy.Send)
        preferences.apply(Change.Preferences(values, options), replace = true)
        preferences.set(Preference.DirectPush, Setting.Toggle(true))
        preferences.set(Preference.AutoFollow, Setting.Policy.AllUnread)
        preferences.set(Preference.DesktopSound, Setting.Sound("other"))
        preferences.set(Preference.EmailDelay, Setting.Delay(604801))
        assertNull(preferences.state.value.saving)
        preferences.set(Preference.EmailDelay, Setting.Delay(604800))
        advanceUntilIdle()
        assertEquals(Setting.Delay(604800), preferences.state.value.values[Preference.EmailDelay])
    }

    @Test fun `emoji sets require advertised choices and a newer registration supersedes a pending write`() = runTest {
        val preferences = Preferences(Client(), this)
        val key = Preference.EmojiSet
        val choices = listOf(Setting.EmojiSet.Google, Setting.EmojiSet.Text)
        val initial = Change.Preferences(mapOf(key to Setting.EmojiSet.Google), featureLevel = 80, emojiChoices = choices)
        preferences.apply(initial.copy(featureLevel = 79), replace = true)
        assertFalse(preferences.state.value.emojiSettings)
        preferences.apply(initial, replace = true)
        preferences.set(key, Setting.EmojiSet.Twitter)
        assertNull(preferences.state.value.saving)
        preferences.set(key, Setting.EmojiSet.Text)
        assertEquals(key, preferences.state.value.saving)
        preferences.apply(initial.copy(emojiChoices = emptyList()), replace = true)
        advanceUntilIdle()
        assertEquals(Setting.EmojiSet.Google, preferences.state.value.emojiSet)
        assertFalse(preferences.state.value.emojiSettings)
        preferences.apply(initial, replace = true)
        preferences.apply(Change.Preferences(mapOf(key to Setting.EmojiSet.Text)), replace = false)
        assertEquals(choices, preferences.state.value.emojiChoices)
        assertEquals(Setting.EmojiSet.Text, preferences.state.value.emojiSet)
    }

    @Test fun `time zone writes require a supported zone and respect a concurrent profile change`() = runTest {
        val preferences = Preferences(Client(), this)
        val zone = Preference.ProfileZone
        preferences.apply(Change.Preferences(mapOf(zone to Setting.TimeZone(""))), replace = true)
        preferences.set(zone, Setting.TimeZone("Mars/Olympus"))
        preferences.set(Preference.Clock24, Setting.Toggle(true))
        assertNull(preferences.state.value.saving)
        preferences.set(zone, Setting.TimeZone("Asia/Kolkata"))
        assertEquals(zone, preferences.state.value.saving)
        preferences.apply(Change.Preferences(mapOf(zone to Setting.TimeZone("Pacific/Auckland"))), replace = false)
        advanceUntilIdle()
        assertEquals("Pacific/Auckland", preferences.state.value.profileZone)
    }

    @Test fun `preferences respect remote changes during writes and retain saved values on failure`() = runTest {
        val client = Client()
        val preferences = Preferences(client, this)
        val inbox = Preference.InboxFolders
        val channels = Preference.ChannelFolders
        val off = Setting.Toggle(false)
        val on = Setting.Toggle(true)
        preferences.apply(Change.Preferences(mapOf(inbox to off, channels to on)), replace = true)
        preferences.set(inbox, on)
        preferences.apply(Change.Preferences(mapOf(inbox to off)), replace = false)
        advanceUntilIdle()
        assertEquals(false, preferences.state.value.enabled(inbox))
        client.fail = true
        preferences.set(channels, off)
        assertEquals(false, preferences.state.value.enabled(channels))
        advanceUntilIdle()
        assertEquals(Problem.Network, preferences.state.value.problem)
        assertEquals(true, preferences.state.value.enabled(channels))
        client.fail = false
        preferences.set(channels, off)
        preferences.apply(Change.Preferences(mapOf(inbox to on)), replace = false)
        advanceUntilIdle()
        assertEquals(mapOf(inbox to on, channels to off), preferences.state.value.values)
        assertNull(preferences.state.value.problem)
    }

    @Test fun `custom emoji permissions follow group membership and preserve failed uploads through policy changes`() = runTest {
        val client = Client()
        val manager = EmojiManager(client, this)
        val file = Upload("image.png", "image/png", 1) { byteArrayOf(1).inputStream() }
        client.groups = listOf(UserGroup(2, "Test", "", emptySet(), setOf(3)), UserGroup(3, "Team", "", setOf(1), emptySet()))
        manager.open()
        advanceUntilIdle()
        manager.add()
        assertFalse(manager.panel.value!!.adding)
        manager.apply(setOf(Change.EmojiPolicy(GroupPermission(emptySet(), setOf(2)))))
        advanceUntilIdle()
        manager.add()
        assertTrue(manager.panel.value!!.adding)
        manager.upload("bad/emoji", file)
        manager.upload("bad-", file)
        assertFalse(manager.panel.value!!.saving)
        client.fail = true
        manager.upload(" Team Badge ", file)
        client.groups = emptyList()
        manager.apply(setOf(Change.Groups))
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, manager.panel.value!!.problem)
        assertTrue(manager.panel.value!!.adding)
        assertFalse(manager.panel.value!!.canUpload)
        client.fail = false
        manager.upload("Team Badge", file)
        advanceUntilIdle()
        assertTrue(client.emoji.isEmpty())
        manager.apply(setOf(Change.EmojiPolicy(GroupPermission(setOf(1L), emptySet()))))
        advanceUntilIdle()
        manager.upload(" Team Badge ", file)
        advanceUntilIdle()
        assertEquals("team_badge", manager.catalog.value.active.single().name)
        manager.add()
        manager.upload("TEAM BADGE", file)
        assertFalse(manager.panel.value!!.saving)
    }

    @Test fun `emoji removal revalidates the name and never deletes a replacement image`() = runTest {
        val client = Client()
        val item = CustomEmoji("5", "badge", "/user_avatars/1/emoji/images/5.png", null, false, 2)
        val replacement = item.copy(id = "6", source = "/user_avatars/1/emoji/images/6.png", author = 1)
        client.emoji = mapOf("5" to item)
        val manager = EmojiManager(client, this)
        manager.open()
        advanceUntilIdle()
        manager.remove(item)
        assertNull(manager.panel.value!!.removing)
        client.admin = true
        manager.apply(setOf(Change.People))
        advanceUntilIdle()
        manager.remove(item)
        assertEquals(item, manager.panel.value!!.removing)
        client.emoji = mapOf("5" to item.copy(inactive = true), "6" to replacement)
        manager.confirmRemoval()
        advanceUntilIdle()
        assertEquals(0, client.removedEmoji)
        assertEquals(replacement, manager.catalog.value.active.single())
        client.admin = false
        manager.refresh()
        advanceUntilIdle()
        manager.remove(replacement)
        assertNotNull(manager.panel.value!!.removing)
        manager.refresh()
        runCurrent()
        manager.apply(setOf(Change.EmojiList(mapOf("6" to replacement.copy(inactive = true)))))
        advanceUntilIdle()
        assertNull(manager.panel.value!!.removing)
        assertTrue(manager.catalog.value.active.isEmpty())
        assertEquals(0, client.removedEmoji)
    }

    @Test fun `folder writes require admin, count code points, retain failed edits and reorder archived entries`() = runTest {
        val client = Client()
        val folders = ChannelFolders(client, this)
        folders.apply(Change.Folders(client.folderItems, FolderLimits(2, 5, true)))
        folders.open()
        advanceUntilIdle()
        folders.begin()
        assertNull(folders.state.value.edit)
        client.admin = true
        folders.refresh()
        advanceUntilIdle()
        folders.begin()
        folders.update(ChannelFolder(0, " b "))
        assertTrue(folders.state.value.duplicate)
        folders.update(ChannelFolder(0, "🌱X", "abcdef"))
        assertFalse(folders.state.value.valid)
        folders.update(ChannelFolder(0, "🌱X", "abcde"))
        folders.apply(Change.Folders())
        client.fail = true
        folders.save()
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, folders.state.value.problem)
        assertEquals("🌱X", folders.state.value.edit!!.input.name)
        client.fail = false
        folders.save()
        advanceUntilIdle()
        folders.reorder()
        folders.move(3, -2)
        folders.save()
        advanceUntilIdle()
        assertEquals(listOf(3L, 1L, 2L), client.folderItems.map { it.id })
        assertEquals(listOf(3L, 1L), folders.state.value.active.map { it.id })
        folders.begin(client.folderItems.last(), archive = true)
        folders.save()
        advanceUntilIdle()
        assertEquals(3, folders.state.value.active.size)
    }

    @Test fun `direct account creation needs the current administrator and exact review and never repeats an uncertain write`() = runTest {
        val source = Client()
        var actor = OrganizationUser(source.me, UserRole.Member, true)
        var added: OrganizationUser? = null
        var writes = 0
        val member = NewMember("  Taylor Reed  ", "  taylor@example.org  ")
        val secret = " testing 123 "
        val client = object : ChatClient by source {
            override suspend fun organizationUsers() = listOfNotNull(actor, added)
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
                assertEquals(setOf(1L), ids)
                delay(10)
                return listOf(actor)
            }
            override suspend fun createUser(input: NewMember, password: String): Long {
                writes++
                assertEquals(member.normalized, input)
                assertTrue(password == secret)
                delay(20)
                added = OrganizationUser(Person(12, input.name), UserRole.Member, true)
                throw ChatFailure(Problem.Network)
            }
        }
        val users = OrganizationUsers(client, this)
        val creation = users.creation
        val policy = Change.AccountPolicy(AccountRules(minimum = 8, maximum = 30, featureLevel = 530))
        users.apply(setOf(Change.Registered, policy, Change.UserPolicy(530)))
        users.open()
        advanceUntilIdle()
        creation.open()
        assertNull(creation.state.value)
        actor = actor.copy(role = UserRole.Owner)
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        creation.open()
        creation.review(member.copy(email = "invalid"))
        assertNull(creation.state.value!!.review)
        creation.review(member)
        val stale = creation.state.value!!
        assertEquals(member.normalized, stale.review)
        assertFalse(stale.toString().contains("taylor"))
        creation.back()
        creation.review(member)
        creation.create(stale, secret)
        creation.create(creation.state.value!!, "short")
        assertFalse(creation.state.value!!.saving)
        creation.create(creation.state.value!!, secret)
        runCurrent()
        actor = actor.copy(active = false)
        advanceUntilIdle()
        assertEquals(Problem.DirectoryChanged, creation.state.value?.problem)
        assertEquals(0, writes)
        actor = actor.copy(active = true)
        users.apply(setOf(Change.People))
        advanceUntilIdle()
        creation.review(member)
        val reviewed = creation.state.value!!
        creation.create(reviewed, secret)
        creation.create(reviewed, secret)
        users.close()
        advanceUntilIdle()
        val result = creation.state.value!!
        assertTrue(result.uncertain)
        assertFalse(result.created)
        assertFalse(result.toString().contains(secret))
        assertTrue(added!! in users.state.value!!.users)
        creation.create(result, secret)
        creation.create(reviewed, secret)
        advanceUntilIdle()
        assertEquals(1, writes)
        creation.back()
        assertNull(creation.state.value)
    }

    @Test fun `creating members cancels a stale check and handles rejection and success without carrying passwords`() = runTest {
        val source = Client()
        val admin = OrganizationUser(source.me, UserRole.Administrator, true)
        var attempts = 0
        val client = object : ChatClient by source {
            override suspend fun organizationUsers() = listOf(admin)
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> { delay(10); return listOf(admin) }
            override suspend fun createUser(input: NewMember, password: String): Long {
                if (++attempts == 1) throw ChatFailure(Problem.Rejected)
                return 42
            }
        }
        val users = OrganizationUsers(client, this)
        val creation = users.creation
        val member = NewMember("Taylor Reed", "taylor@example.org")
        val registration = setOf(Change.Registered, Change.UserPolicy(530), Change.AccountPolicy(AccountRules(featureLevel = 530)))
        fun submit() {
            creation.review(member)
            creation.create(creation.state.value!!, "test only")
        }
        users.apply(registration)
        users.open()
        advanceUntilIdle()
        creation.open()
        submit()
        runCurrent()
        users.apply(setOf(Change.Disconnected))
        advanceUntilIdle()
        assertNull(creation.state.value)
        assertEquals(0, attempts)
        users.apply(registration)
        advanceUntilIdle()
        creation.open()
        submit()
        advanceUntilIdle()
        assertEquals(Problem.Rejected, creation.state.value?.problem)
        assertNull(creation.state.value?.review)
        submit()
        advanceUntilIdle()
        assertTrue(creation.state.value!!.created)
        assertEquals(42L, creation.state.value?.id)
        assertEquals(2, attempts)
    }

    @Test fun `web views preserve search semantics and never open a partial narrow`() {
        val query = Search("channel:design topic:\"Rév. 1/2\" -has:image café!")
        val fragment = query.viewFragment(listOf(channel))!!
        assertEquals("narrow/channel/10/topic/R.C3.A9v.2E.201.2F2/-has/image/search/caf.C3.A9.21", fragment)
        fun read(value: String) = NavigationView(value, true).query?.text
        assertEquals("channel:10 topic:\"Rév. 1/2\" -has:image café!", read(fragment))
        assertEquals("dm:2,3 sender:2", read("narrow/dm/2.2C3-group/sender/2-Ada"))
        assertEquals("channel:10 topic:\"\"", read("narrow/channel/10-design/topic/"))
        assertNull(read("narrow/search/is.3Astarred"))
        assertNull(read("narrow/is/mentioned/future/123"))
        assertNull(read("narrow/search/bad.C3"))
        assertNull(Search("sender:ada@example.org").viewFragment(emptyList()))
    }

    @Test fun `views defer remote refresh, retain failed names and reset overrides to pinned defaults`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val views = store.views
        val builtIn = NavigationView("scheduled", false)
        val custom = NavigationView("narrow/is/alerted", true, "Alerts")
        views.apply(Change.Views(listOf(builtIn, custom)))
        views.edit(custom.fragment)
        views.update(custom.copy(name = " Important "))
        client.fail = true
        views.save()
        views.apply(Change.Views())
        advanceUntilIdle()
        assertEquals(" Important ", views.state.value.editor!!.input.name)
        assertEquals(Problem.Forbidden, views.state.value.problem)
        client.fail = false
        client.savedViews = listOf(builtIn, custom)
        views.save()
        advanceUntilIdle()
        assertEquals("Important", views.state.value.configured!![custom.fragment]?.name)
        views.edit(builtIn.fragment)
        views.confirmRemoval()
        views.save()
        advanceUntilIdle()
        assertTrue(views.state.value.items.single { it.fragment == builtIn.fragment }.pinned)
        store.openView(custom)
        assertEquals(Screen.Results(Search("is:alerted")), store.state.value.screen)
        assertFalse(views.state.value.open)
    }

    @Test fun `only explicit DM searches include muted one to one messages and groups stay accessible`() {
        val me = Person(1, "Alex")
        val other = Person(2, "Sam")
        val private = Message(10, me, Conversation.Direct.of(listOf(other), me), 0, "hello", false)
        val group = private.copy(id = 11, conversation = Conversation.Direct.of(listOf(other, Person(3, "Sam")), me))
        val state = Workspace(messages = listOf(private, group), mutedUsers = setOf(2))
        assertEquals(listOf(group), state.browsableMessages())
        assertEquals(listOf(group), state.copy(screen = Screen.Results(Search("-dm:3"))).browsableMessages())
        assertEquals(listOf(private), state.copy(messages = listOf(private), screen = Screen.Results(Search("dm-with:2"))).browsableMessages())
        assertEquals(listOf(group), state.copy(screen = Screen.Results(Search("is:dm"))).transcriptMessages())
    }

    @Test fun `live searches check only changed candidates and preserve loaded hits highlights and reading position`() = runTest {
        val source = Client()
        val query = Search("is:starred sketch")
        val results = Feed.Results(query)
        fun hit(id: Long) = Message(id, source.me, first, id, "<p>sketch</p>", true, starred = true)
        val highlight = SearchMatch("<p><span class=\"highlight\">sketch</span></p>", "Inbox")
        val checks = mutableListOf<Set<Long>>()
        val fetched = mutableListOf<Set<Long>>()
        var fullPages = 0
        var delayResponse = false
        val client = object : ChatClient by source {
            override val supportsMessageIds = true
            override suspend fun messagesById(ids: Set<Long>) = ids.map(::hit).also { fetched += ids }
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                if (feed != results) return Page(emptyList(), true)
                fullPages++
                return Page(listOf(hit(10), hit(20)).map { it.copy(match = highlight) }, false)
            }
            override suspend fun searchMatches(feed: Feed.Results, ids: Set<Long>): Map<Long, SearchMatch> {
                assertEquals(results, feed)
                checks += ids
                if (delayResponse) withContext(NonCancellable) { delay(300) }
                return ids.filterNot { it == 20L || it == 21L }.associateWith { highlight }
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions()))); advanceUntilIdle()
        store.dispatch(Action.Find(query.text)); advanceUntilIdle()
        val visit = store.state.value.visit
        suspend fun event(vararg updates: MessageUpdate) {
            source.updates.emit(setOf(Change.History, Change.MessageUpdates(updates.toList())))
            runCurrent()
        }
        event(MessageUpdate.Flags(setOf(10), MessageUpdate.Flag.Read, true))
        assertTrue(checks.isEmpty()); assertFalse(store.state.value.messages.first().unread)
        event(MessageUpdate.New(hit(21)), MessageUpdate.New(hit(22)), MessageUpdate.Flags(setOf(22), MessageUpdate.Flag.Read, true))
        assertEquals(listOf(10L, 20L, 22L), store.state.value.messages.map { it.id })
        assertFalse(store.state.value.messages.last().unread)
        assertEquals(highlight, store.state.value.messages.last().match)
        event(MessageUpdate.Flags(setOf(9, 15), MessageUpdate.Flag.Starred, true),
            MessageUpdate.Flags(setOf(20), MessageUpdate.Flag.Starred, false))
        assertEquals(listOf(setOf(21L, 22L), setOf(15L, 20L)), checks)
        assertEquals(listOf(setOf(15L)), fetched)
        assertEquals(listOf(10L, 15L, 22L), store.state.value.messages.map { it.id })
        assertTrue(store.state.value.more); assertEquals(visit, store.state.value.visit)
        assertEquals(1, fullPages)
        delayResponse = true
        event(MessageUpdate.New(hit(23)))
        store.dispatch(Action.Find("other")); advanceUntilIdle()
        assertEquals(Screen.Results(Search("other")), store.state.value.screen)
        assertTrue(store.state.value.messages.isEmpty())
        assertTrue(source.read.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `search revisions during pagination check the incoming page without discarding earlier hits`() = runTest {
        val base = Client()
        val positions = mutableListOf<Position>()
        fun hit(id: Long) = Message(id, base.me, first, id, "word", true)
        val highlight = SearchMatch("<b>word</b>", null)
        val client = object : ChatClient by base {
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                if (feed !is Feed.Results) return Page(emptyList(), true)
                positions.add(position)
                if (position !is Position.Before) return Page(listOf(hit(7), hit(9)), false)
                delay(200)
                return Page(listOf(hit(2), hit(4)), true, newest = false)
            }
            override suspend fun searchMatches(feed: Feed.Results, ids: Set<Long>): Map<Long, SearchMatch> {
                assertEquals(setOf(2L), ids)
                return mapOf(2L to highlight)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        base.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        store.dispatch(Action.Find("word")); advanceUntilIdle()
        store.dispatch(Action.Older); runCurrent()
        val edit = MessageUpdate.Edit(2, MessageFlags(hit(2)), "new word", false)
        base.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(edit))))
        base.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(MessageUpdate.Delete(setOf(4L, 9L))))))
        advanceUntilIdle()
        assertEquals(listOf(Position.Latest, Position.Before(7)), positions)
        assertEquals(listOf(2L, 7L), store.state.value.messages.map { it.id })
        assertEquals(highlight, store.state.value.messages.first().match)
        assertEquals(edit.html, store.state.value.messages.first().html)
        sync.cancelAndJoin()
    }

    @Test fun `revised hits recheck membership and highlights while deletions never request content`() = runTest {
        fun hit(id: Long) = Message(id, Person(1, "Alex"), first, id, "old", true, match = SearchMatch("old", null))
        val query = Workspace(screen = Screen.Results(Search("new")), messages = listOf(hit(1), hit(2), hit(4)), loading = false)
        val match = SearchMatch("<span class=\"highlight\">new</span>", null)
        val client = object : ChatClient by Client() {
            override val supportsMessageIds = true
            override suspend fun searchMatches(feed: Feed.Results, ids: Set<Long>): Map<Long, SearchMatch> {
                assertEquals(setOf(1L, 2L, 3L), ids)
                return mapOf(1L to match, 3L to match)
            }
            override suspend fun messagesById(ids: Set<Long>): List<Message> {
                assertEquals(setOf(3L), ids)
                return listOf(hit(3).copy(match = null, html = "new"))
            }
        }
        val edit = MessageUpdate.Edit(1, MessageFlags(hit(1)), "new", false)
        val rows = query.updatedSearch(client, listOf(edit, edit.copy(id = 2, html = "gone"), edit.copy(id = 3),
            edit.copy(id = 4), MessageUpdate.Delete(setOf(4L))))!!
        assertEquals(listOf(1L, 3L), rows.map { it.id })
        assertTrue(rows.all { it.match == match && it.html == "new" && it.edited })
    }

    @Test fun `search updates preserve paging boundaries and fall back when a page would lose its last anchor`() = runTest {
        val client = object : ChatClient by Client() {
            override suspend fun searchMatches(feed: Feed.Results, ids: Set<Long>) = emptyMap<Long, SearchMatch>()
        }
        val row = Message(8, client.me, first, 10, "original", true)
        val results = Workspace(screen = Screen.Results(Search("is:unread")), messages = listOf(row), more = true, loading = false)
        val read = MessageUpdate.Flags(setOf(8L), MessageUpdate.Flag.Read, true)
        assertNull(results.updatedSearch(client, listOf(MessageUpdate.Delete(setOf(8L)))))
        assertNull(results.copy(loading = true).updatedSearch(client, listOf(read)))
        assertNull(results.updatedSearch(client, listOf(read)))
        assertEquals(emptyList<Message>(), results.copy(more = false).updatedSearch(client, listOf(read)))
        assertNull(results.updatedSearch(client, listOf(read.copy(all = true))))
        assertNull(results.copy(screen = Screen.Results(Search("with:8"))).updatedSearch(client, listOf(read)))
        assertNull(results.copy(screen = Screen.Results(Search("is:unread"), inbox = true)).updatedSearch(client, listOf(read)))
        assertEquals(listOf(row), results.copy(newer = true).updatedSearch(client, listOf(MessageUpdate.New(row.copy(id = 9)))))
    }

    @Test fun `reading search hits is explicit and refreshes unread results without changing the query`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.reading.set(Setting.Read.Always)
        val hit = Message(10, client.me, first, 0, "hello", true)
        client.pageFor = { _, _ -> Page(listOf(hit).filterNot { it.id in client.read }, true) }
        store.dispatch(Action.Find("is:unread", first))
        advanceUntilIdle()
        store.dispatch(Action.Seen(listOf(10)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        client.fail = true
        store.dispatch(Action.Read(10))
        advanceUntilIdle()
        assertEquals(Problem.Network, store.state.value.problem)
        assertTrue(store.state.value.messages.single().unread)
        client.fail = false
        store.dispatch(Action.Read(10))
        advanceUntilIdle()
        assertEquals(listOf(10L), client.read)
        assertEquals(Screen.Results(Search("is:unread", first)), store.state.value.screen)
        assertTrue(store.state.value.messages.isEmpty())
    }

    @Test fun `newly required profile values and administrator locks are checked before a personal save`() = runTest {
        val client = Client()
        val role = ProfileField(2, "Job title", FieldKind.ShortText, "Designer", summary = true)
        val team = ProfileField(3, "Team", FieldKind.ShortText, "", required = true, summary = true)
        client.directory = listOf(client.me)
        client.fields = listOf(role)
        val profiles = Profiles(client, this)
        profiles.open(client.me.id)
        advanceUntilIdle()
        profiles.edit()
        profiles.change(role.copy(value = "Engineer"))
        client.fields = listOf(team, role)
        profiles.save()
        advanceUntilIdle()
        val updated = requireNotNull(profiles.state.value)
        assertEquals(listOf(team), updated.profile?.missing)
        assertEquals(listOf(role), updated.profile?.summary)
        assertEquals("Engineer", updated.editor?.fields?.last()?.value)
        profiles.change(team.copy(value = "Android"))
        client.fields = listOf(team, role.copy(editable = false))
        profiles.save()
        advanceUntilIdle()
        assertTrue(profiles.state.value!!.conflict)
        assertTrue(client.updatesToProfile.isEmpty())
        profiles.back()
        profiles.edit()
        assertEquals(listOf(team), profiles.state.value?.editor?.fields)
    }

    @Test fun `only editable changes to my own profile are submitted and errors keep input`() = runTest {
        val client = Client()
        val team = ProfileField(2, "Team", FieldKind.Choice, "ux", options = mapOf("ux" to "Design"), required = true)
        val about = ProfileField(4, "About", FieldKind.Paragraph, "")
        val locked = ProfileField(5, "Office", FieldKind.ShortText, "Remote", editable = false)
        client.fields = listOf(team, about, locked)
        client.directory = listOf(client.me, Person(2, "Maya"))
        val profiles = Profiles(client, this)
        profiles.open(2)
        advanceUntilIdle()
        profiles.edit()
        assertNull(profiles.state.value?.editor)
        profiles.open(1)
        advanceUntilIdle()
        profiles.edit()
        profiles.change(locked.copy(value = "Somewhere"))
        profiles.change(team.copy(value = ""))
        profiles.change(about.copy(value = " Testing "))
        profiles.save()
        advanceUntilIdle()
        assertTrue(client.updatesToProfile.isEmpty())
        profiles.change(team)
        client.fail = true
        profiles.save()
        profiles.back()
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, profiles.state.value?.problem)
        assertEquals(" Testing ", profiles.state.value?.editor?.fields?.last()?.value)
        client.fail = false
        profiles.save()
        profiles.save()
        advanceUntilIdle()
        assertEquals(listOf(about.copy(value = "Testing")), client.updatesToProfile.single())
        assertEquals(locked, profiles.state.value?.profile?.fields?.last())
    }

    @Test fun `profile subscription changes require content access and fresh target, membership and group permissions`() = runTest {
        val base = Client()
        val maya = Person(2, "Maya")
        base.directory = listOf(base.me, maya)
        val team = GroupPermission(emptySet(), setOf(11L))
        base.groups = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Leads", "", setOf(1), emptySet()))
        val public = ChannelInfo(channel, permissions = SubscriberPermissions(remove = team))
        val private = ChannelInfo(Channel(42, "plans", true), sharedHistory = false)
        val accessible = private.copy(channel = Channel(43, "notes", true), permissions = SubscriberPermissions(add = team))
        var joined = false
        var writes = 0
        var apply = false
        val client = object : ChatClient by base {
            override suspend fun channelMemberships(id: Long) = listOf(ChannelMembership(public, joined),
                ChannelMembership(private, false), ChannelMembership(accessible, false))
            override suspend fun channelInfo(id: Long) = public
            override suspend fun isSubscribed(user: Long, channel: Long) = joined
            override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?, notify: Boolean?) {
                assertEquals(maya, user)
                assertEquals(false, notify)
                writes++
                if (apply) joined = join
                throw ChatFailure(Problem.Network)
            }
        }
        val subscriptions = ProfileSubscriptions(client, this)
        fun state() = subscriptions.state.value!!
        fun review() = subscriptions.review(state().rows.single { it.info.channel == channel })
        subscriptions.apply(setOf(Change.UserPolicy(515, addSubscribers = team)))
        subscriptions.open(Profile(maya))
        advanceUntilIdle()
        assertEquals(listOf(public, accessible), state().rows.map { it.info })
        review()
        subscriptions.apply(setOf(Change.UserPolicy(515)))
        advanceUntilIdle()
        assertNull(state().review)
        assertTrue(state().reviewExpired)
        subscriptions.apply(setOf(Change.UserPolicy(515, addSubscribers = team)))
        advanceUntilIdle()
        review()
        joined = true
        subscriptions.confirm(false)
        advanceUntilIdle()
        assertEquals(0, writes)
        assertTrue(state().rows.first().subscribed)
        review()
        subscriptions.confirm(false)
        subscriptions.confirm(false)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(Problem.Network, state().failed)
        assertNotNull(state().review)
        apply = true
        subscriptions.confirm(false)
        advanceUntilIdle()
        assertNull(state().failed)
        assertNull(state().review)
        assertFalse(joined)
        review()
        base.groups = emptyList()
        subscriptions.confirm(false)
        advanceUntilIdle()
        assertTrue(state().rows.isEmpty())
        assertEquals(2, writes)
        base.directory = listOf(base.me, maya.copy(name = "Changed"))
        subscriptions.apply(setOf(Change.People))
        advanceUntilIdle()
        assertTrue(state().changed)
    }

    @Test fun `profile bot subscriptions require support and ownership, and navigation cancels late responses`() = runTest {
        val base = Client()
        val bot = Person(7, "Reports")
        var owner = base.me.id
        var requests = 0
        val subscriptions = ProfileSubscriptions(object : ChatClient by base {
            override suspend fun subscriptionUsers(id: Long) = listOf(OrganizationUser(bot, UserRole.Bot, true, owner),
                OrganizationUser(base.me, UserRole.Member, true))
            override suspend fun channelMemberships(id: Long): List<ChannelMembership> {
                requests++
                withContext(NonCancellable) { delay(30) }
                return base.channelMemberships(id)
            }
        }, this)
        subscriptions.apply(setOf(Change.UserPolicy(457)))
        subscriptions.open(Profile(bot, UserRole.Bot))
        advanceUntilIdle()
        assertTrue(subscriptions.state.value!!.unsupported)
        assertEquals(0, requests)
        subscriptions.apply(setOf(Change.UserPolicy(458)))
        advanceUntilIdle()
        val row = subscriptions.state.value!!.rows.single()
        assertTrue(row.editable)
        subscriptions.review(row)
        owner = 9L
        subscriptions.apply(setOf(Change.People))
        advanceUntilIdle()
        assertNull(subscriptions.state.value!!.review)
        assertFalse(subscriptions.state.value!!.rows.single().editable)
        subscriptions.reload()
        runCurrent()
        subscriptions.back()
        advanceUntilIdle()
        assertNull(subscriptions.state.value)
    }

    @Test fun `a late card cannot replace another profile or reopen after navigating`() = runTest {
        val client = Client()
        val maya = Person(2, "Maya")
        client.directory = listOf(client.me, maya)
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.ViewProfile(maya))
        runCurrent()
        store.profiles.open(client.me.id)
        advanceUntilIdle()
        assertEquals(client.me, store.profiles.state.value?.profile?.person)
        store.profiles.channels()
        advanceUntilIdle()
        assertEquals(listOf(channel), store.profiles.subscriptions.state.value?.rows?.map { it.info.channel })
        store.profiles.back()
        assertEquals(client.me, store.profiles.state.value?.profile?.person)
        store.profiles.open(maya.id)
        runCurrent()
        store.dispatch(Action.Find("sender:2"))
        advanceUntilIdle()
        assertNull(store.profiles.state.value)
    }

    @Test fun `group selection survives directory changes and cannot silently omit an unavailable recipient`() = runTest {
        val client = Client()
        val a = Person(3, "Sam")
        val b = Person(2, "Sam")
        client.directory = listOf(a, b, client.me)
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Select(Tab.Direct))
        store.dispatch(Action.NewDirect)
        advanceUntilIdle()
        store.dispatch(Action.Open(Conversation.Direct.of(listOf(a), client.me)))
        store.dispatch(Action.Edit("private"))
        store.dispatch(Action.NewGroup)
        advanceUntilIdle()
        assertEquals(listOf(a), store.state.value.recipients)
        store.dispatch(Action.ToggleRecipient(client.me))
        store.dispatch(Action.ToggleRecipient(b))
        assertTrue(store.state.value.groupReady)
        client.directory = listOf(b)
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        store.dispatch(Action.OpenGroup)
        assertEquals(Screen.Directory, store.state.value.screen)
        assertEquals(listOf(a, b), store.state.value.recipients)
        client.directory = listOf(b, a.copy(name = "Sam Lee"))
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        store.dispatch(Action.OpenGroup)
        val chat = (store.state.value.screen as Screen.Thread).chat
        assertEquals("dm:2,3", chat.key)
        assertEquals("Sam, Sam Lee", chat.title)
        assertEquals("", store.state.value.draft)
        assertEquals(0, client.sends)
        store.dispatch(Action.Back)
        assertEquals("private", store.state.value.draft)
    }

    @Test fun `Inbox reuses Recent for every indexed unread including DM names and live flags but explicit searches still fetch`() = runTest {
        val client = Client()
        val person = Person(8, "Alba")
        val dm = Conversation.Direct.of(listOf(person), client.me)
        val numeric = Conversation.Direct.of(listOf(Person(8, "#8")), client.me)
        val messages = listOf(Message(1, person, first, 0, "read", false), Message(2, person, first, 0, "first", true),
            Message(3, person, second, 0, "muted", true), Message(4, person, dm, 0, "direct", true))
        val requests = mutableListOf<Feed>()
        client.pageFor = { feed, _ ->
            requests += feed
            Page(if (feed == Feed.Recent) messages else emptyList(), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val unread = listOf(UnreadRow(numeric, 4, 4, 1, 0), UnreadRow(second, 3, 3, 1, 0), UnreadRow(first, 2, 2, 1, 0))
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.Unreads(unread),
            Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        requests.clear()
        fun ids() = store.state.value.messages.map { it.id }
        store.openView(NavigationView("inbox", true))
        assertFalse(store.state.value.loading)
        assertEquals(listOf(2L, 4L), ids())
        assertEquals("Alba", store.state.value.inbox(client.me)!!.conversations.getValue(dm.key).chat.title)
        store.dispatch(Action.FilterInbox(InboxFilter(RecentTopics.All)))
        assertEquals(listOf(2L, 3L, 4L), ids())
        store.dispatch(Action.FilterInbox(InboxFilter()))
        val next = Message(5, person, first, 0, "next", true)
        val index = Change.Unreads(listOf(UnreadRevision(listOf(2L, 5L)).row(first), unread[1]))
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(next),
            MessageUpdate.Flags(setOf(4L), MessageUpdate.Flag.Read, true))), index))
        advanceUntilIdle()
        assertEquals(listOf(2L, 5L), ids())
        store.dispatch(Action.Back)
        store.openView(NavigationView("inbox", true))
        advanceUntilIdle()
        assertEquals(listOf(2L, 5L), ids())
        assertTrue(requests.isEmpty())
        store.dispatch(Action.Find("is:unread in:home"))
        advanceUntilIdle()
        assertEquals(listOf(Feed.Results(Search("is:unread in:home"))), requests)
        store.dispatch(Action.Back)
        store.openView(NavigationView("inbox", true))
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertEquals(2, requests.size)
        sync.cancelAndJoin()
    }

    @Test fun `Inbox requires a complete current index and exact unread membership in Recent`() {
        val subscriptions = listOf(Subscription(channel))
        val rows = listOf(UnreadRevision(listOf(1L, 3L, 5L)).row(first))
        val index = Change.Unreads(rows)
        val state = Workspace(screen = Screen.Results(Search("is:unread in:home"), inbox = true), mutesLoaded = true,
            unreads = index, subscriptions = subscriptions.associateBy { it.channel.id })
        val cache = WorkspaceCache()
        cache.invalidate(setOf(Change.Registered, Change.Subscriptions(subscriptions), index))
        fun recent(vararg ids: Long) = cache.rememberLatest(Feed.Recent,
            Page(ids.map { Message(it, Person(2, "Sam"), first, 0, "hello", true) }, false), cache.revision)
        recent(3, 5)
        assertNull(cache.inboxMessages(state))
        recent(1, 2, 5)
        assertNull(cache.inboxMessages(state))
        recent(1, 3, 5)
        assertEquals(listOf(1L, 3L, 5L), cache.inboxMessages(state)!!.map { it.id })
        assertNull(cache.inboxMessages(state.copy(mutesLoaded = false)))
        assertNull(cache.inboxMessages(state.copy(unreads = index.copy(incomplete = true))))
        assertNull(cache.inboxMessages(state.copy(unreads = Change.Unreads(listOf(rows.single().copy(chat = second))))))
        assertNull(cache.inboxMessages(state.copy(subscriptions = emptyMap())))
        cache.invalidate(setOf(Change.ReadFlags(listOf(MessageUpdate.Flags(setOf(1L), MessageUpdate.Flag.Read, true)))))
        assertNull(cache.inboxMessages(state))
        cache.invalidate(setOf(index))
        assertNotNull(cache.inboxMessages(state))
        cache.invalidate(setOf(Change.Disconnected))
        assertNull(cache.inboxMessages(state))
    }

    @Test fun `a late All topics page cannot replace Standard after restoring Inbox from Recent`() = runTest {
        val client = Client()
        val muted = Message(1, client.me, first, 0, "muted", true)
        val visible = Message(2, client.me, second, 0, "visible", true)
        val calls = mutableListOf<Feed>()
        client.pageFor = { feed, position ->
            calls += feed
            when (feed) {
                Feed.Recent -> Page(listOf(visible), false)
                is Feed.Chat -> {
                    assertEquals(Position.FirstUnread, position)
                    Page(listOf(visible), true, anchor = visible.id)
                }
                else -> {
                    withContext(NonCancellable) { delay(100) }
                    Page(listOf(muted, visible), true)
                }
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val index = Change.Unreads(listOf(UnreadRow(first, 1, 1, 1, 0), UnreadRow(second, 2, 2, 1, 0)))
        client.updates.emit(setOf(Change.Registered, index, Change.Subscriptions(listOf(Subscription(channel))),
            Change.Visibility(listOf(first.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        calls.clear()
        store.openView(NavigationView("inbox", true))
        assertEquals(listOf(visible), store.state.value.messages)
        store.dispatch(Action.FilterInbox(InboxFilter(RecentTopics.All)))
        runCurrent()
        assertTrue(store.state.value.loading)
        store.dispatch(Action.FilterInbox(InboxFilter()))
        assertFalse(store.state.value.loading)
        advanceUntilIdle()
        assertEquals(listOf(visible), store.state.value.messages)
        assertEquals(listOf(Feed.Results(Search("is:unread"))), calls)
        store.dispatch(Action.OpenUnread(second.key))
        advanceUntilIdle()
        assertEquals(Feed.Chat(second), calls.last())
        sync.cancelAndJoin()
    }

    @Test fun `Inbox discovers older conversations beyond a full preview page and asks the server for first unread`() = runTest {
        val client = Client()
        val dm = Conversation.Direct.of(listOf(Person(8, "#8")), client.me)
        val base = object : ChatClient by client {
            override suspend fun peopleById(ids: Set<Long>): List<Person> {
                assertEquals(setOf(8L), ids)
                return listOf(Person(8, "Alba"))
            }
        }
        val visits = mutableListOf<String>()
        client.pageFor = { feed, position ->
            if (feed is Feed.Chat) {
                assertEquals(Position.FirstUnread, position)
                visits += feed.conversation.key
                Page(listOf(Message(8L, client.me, feed.conversation, 0, "hello", true)), true, anchor = 8L)
            } else Page((30L..104L).map { Message(it, client.me, first, 0, "hello", true) }, false)
        }
        val store = WorkspaceStore(base, this)
        val job = store.startRefreshing()
        advanceUntilIdle()
        val snapshot = Change.Unreads(listOf(UnreadRow(first, 9, 104, 96, 1), UnreadRow(second, 8, 8, 1, 0), UnreadRow(dm, 4, 4, 1, 0)))
        client.updates.emit(setOf(Change.Registered, snapshot, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.openView(NavigationView("inbox", true))
        advanceUntilIdle()
        fun inbox() = store.state.value.inbox(client.me)!!
        assertEquals(75, store.state.value.messages.size)
        assertEquals(3, inbox().rows.size)
        assertEquals(98, inbox().total)
        assertEquals("Alba", inbox().rows.last().chat.title)
        store.dispatch(Action.OpenUnread(second.key))
        advanceUntilIdle()
        assertEquals(8L, store.state.value.feedAnchor)
        store.dispatch(Action.NextUnread(UnreadKind.Any))
        advanceUntilIdle()
        assertEquals(listOf(second.key, dm.key), visits)
        client.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Muted))), Change.MutedUsers(setOf(8))))
        advanceUntilIdle()
        store.dispatch(Action.Back)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(1, inbox().total)
        assertEquals(second.key, inbox().rows.single().chat.key)
        client.updates.emit(setOf(Change.Registered, Change.Unreads(emptyList())))
        advanceUntilIdle()
        assertEquals(0, inbox().total)
        job.cancel()
    }

    @Test fun `inbox filters retain DM participants and honor muted channel exceptions without exposing hidden names`() {
        val me = Client().me
        val support = Channel(20, "support")
        val empty = Conversation.Thread(support, "")
        val group = Conversation.Direct.of(listOf(Person(8, "Hidden"), Person(9, "Alba Mora")), me)
        val dm = Conversation.Direct.of(listOf(Person(8, "Hidden")), me)
        val done = first.copy(topic = "✔ Shipped")
        val ordinary = first.copy(topic = "Notes")
        val rows = listOf(first, second, empty, group, dm, done, ordinary).mapIndexed { i, chat ->
            UnreadRow(chat, i + 1L, i + 1L, 1, 0)
        }
        val state = Workspace(unreads = Change.Unreads(rows), mutedUsers = setOf(8),
            topicSettings = TopicSettings().apply(listOf(first.setting(TopicVisibility.Followed), second.setting(TopicVisibility.Unmuted),
                done.setting(TopicVisibility.Followed))), subscriptions = mapOf(10L to Subscription(channel, ChannelOptions(muted = true,
                topicOrder = Setting.TopicOrder.ResolvedLast)), 20L to Subscription(support)))
        val preferences = PreferenceState(mapOf(Preference.TopicOrder to Setting.TopicOrder.Recent), featureLevel = 525)
        val summaries = InboxSummaries(state, state.inbox(me, true)!!.rows, preferences, "general chat")
        fun filtered(topics: RecentTopics = RecentTopics.Standard, query: String = "") = summaries.sections(InboxFilter(topics, query))
        assertEquals(5, state.inbox(me)!!.total)
        assertEquals(listOf(support, channel), filtered().channels.map { it.channel })
        assertEquals(listOf(second, first, done), filtered().channels.last().topics.map { it.chat })
        assertEquals(listOf(first, done), filtered(RecentTopics.Followed).channels.single().topics.map { it.chat })
        assertEquals(group.key, filtered(RecentTopics.Followed, "mora ALBA").direct.single().chat.key)
        assertTrue(filtered(RecentTopics.All, "Hidden").empty)
        assertEquals(empty, filtered(query = "chat #Supp").channels.single().topics.single().chat)
        assertEquals(ordinary, filtered(RecentTopics.All, "NOTES des").channels.single().topics.single().chat)
        assertTrue(filtered(query = "Notes").empty)
    }

    @Test fun `typing and folding in a large Inbox never revisit the source rows or channel order`() {
        val pinned = Channel(20, "support")
        val state = Workspace(subscriptions = mapOf(channel.id to Subscription(channel),
            pinned.id to Subscription(pinned, ChannelOptions(pinned = true))))
        val original = List(10_000) { index ->
            val chat = Conversation.Thread(if (index % 2 == 0) pinned else channel, "Item $index")
            UnreadRow(chat, index + 1L, index + 1L, 1, 0)
        }
        var reads = 0
        fun <T> counted(list: List<T>) = object : AbstractList<T>() {
            override val size = list.size
            override fun get(index: Int) = list[index].also { reads++ }
        }
        val index = InboxSummaries(state, counted(original), PreferenceState(), "", counted(state.channels))
        val filter = InboxFilter(query = "item 99", foldedChannels = setOf(pinned.id))
        val sections = index.sections(filter)
        assertEquals(listOf(pinned, channel), sections.channels.map { it.channel })
        assertSame(original[9998], sections.channels.first().topics.first())
        assertSame(original.last(), sections.channels.last().topics.first())
        assertEquals(sections, index.sections(filter.copy(foldedChannels = emptySet())))
        assertSame(original.last(), index.sections(filter.copy(query = "9999   #DES")).channels.single().topics.single())
        assertTrue(index.sections(filter.copy(topics = RecentTopics.Followed)).empty)
        assertTrue(index.sections(filter.copy(query = "missing")).empty)
        assertEquals(10_002, reads)
    }

    @Test fun `rebuilding Inbox after a mute or a read drops obsolete participant labels and unread revisions`() {
        val me = Client().me
        val group = Conversation.Direct.of(listOf(Person(8, "Sam"), Person(9, "Alba")), me)
        val original = UnreadRevision(listOf(8L, 9L)).row(group)
        val topic = UnreadRevision(listOf(5L)).row(first)
        val state = Workspace(unreads = Change.Unreads(listOf(original, topic)), subscriptions = mapOf(channel.id to Subscription(channel)))
        fun index(state: Workspace) = InboxSummaries(state, state.inbox(me, true)!!.rows, PreferenceState(), "")
        val before = index(state)
        assertSame(original.revision, before.sections(InboxFilter(query = "Sam")).direct.single().revision)
        assertEquals(topic, before.sections(InboxFilter()).channels.single().topics.single())
        val remaining = UnreadRevision(listOf(9L)).row(group)
        val after = index(state.copy(unreads = Change.Unreads(listOf(remaining, topic)), mutedUsers = setOf(8),
            topicSettings = TopicSettings().apply(listOf(first.setting(TopicVisibility.Muted)))))
        assertTrue(after.sections(InboxFilter(query = "Sam")).empty)
        assertSame(remaining.revision, after.sections(InboxFilter(query = "Alba")).direct.single().revision)
        assertTrue(after.sections(InboxFilter()).channels.isEmpty())
        assertEquals(topic, after.sections(InboxFilter(RecentTopics.All)).channels.single().topics.single())
    }

    @Test fun `inbox filters are local and muted hits open at their first indexed message without broadening bulk reads`() = runTest {
        val source = Client()
        val requests = mutableListOf<Pair<Feed, Position>>()
        source.pageFor = { feed, position -> requests += feed to position; Page(emptyList(), true) }
        var marked = false
        val client = object : ChatClient by source {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) { marked = true }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))),
            Change.Unreads(listOf(UnreadRow(first, 9, 23, 3, 0), UnreadRow(second, 12, 12, 1, 0))),
            Change.Visibility(listOf(first.setting(TopicVisibility.Muted), second.setting(TopicVisibility.Followed)))))
        advanceUntilIdle()
        store.openView(NavigationView("inbox", true))
        advanceUntilIdle()
        store.dispatch(Action.OpenUnread(first.key))
        assertTrue((store.state.value.screen as Screen.Results).inbox)
        store.dispatch(Action.FilterInbox(InboxFilter(RecentTopics.All)))
        advanceUntilIdle()
        assertEquals(Feed.Results(Search("is:unread")), requests.last().first)
        val count = requests.size
        val filter = InboxFilter(RecentTopics.All, "INBOX", foldedFolders = setOf(1L))
        store.dispatch(Action.FilterInbox(filter))
        store.dispatch(Action.MarkRange(true))
        advanceUntilIdle()
        assertFalse(marked)
        assertEquals(count, requests.size)
        store.dispatch(Action.OpenUnread(first.key))
        advanceUntilIdle()
        assertEquals(Feed.Chat(first) to Position.Around(9), requests.last())
        store.dispatch(Action.NextUnread(UnreadKind.Followed))
        advanceUntilIdle()
        assertEquals(Feed.Chat(second) to Position.FirstUnread, requests.last())
        store.dispatch(Action.Back)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(filter, store.state.value.inboxFilter)
        assertEquals(1, store.state.value.inbox(client.me)!!.total)
        job.cancelAndJoin()
    }

    @Test fun `typed unread jumps skip muted and current chats and return to the original filtered Inbox`() = runTest {
        val client = Client()
        val dm = Conversation.Direct.of(listOf(Person(11, "Alba")), client.me)
        val hidden = Conversation.Direct.of(listOf(Person(9, "Hidden")), client.me)
        val quiet = first.copy(topic = "Quiet")
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered, Change.MutedUsers(setOf(9)), Change.Subscriptions(listOf(Subscription(channel))),
            Change.Unreads(listOf(second, first, dm, hidden, quiet).mapIndexed { index, chat -> UnreadRow(chat, 10L - index, 10L - index, 1, 0) }),
            Change.Visibility(listOf(quiet.setting(TopicVisibility.Muted), second.setting(TopicVisibility.Followed)))))
        advanceUntilIdle()
        val inbox = NavigationView("inbox", true)
        store.openView(inbox)
        val filter = InboxFilter(RecentTopics.Followed, "design")
        store.dispatch(Action.FilterInbox(filter))
        store.openView(inbox)
        fun jump(kind: UnreadKind, expected: Conversation) {
            store.dispatch(Action.NextUnread(kind))
            val screen = store.state.value.screen as Screen.Thread
            assertEquals(expected.key, screen.chat.key)
            assertTrue(screen.firstUnread)
        }
        jump(UnreadKind.Topic, first)
        store.dispatch(Action.Edit("Keep this reply"))
        jump(UnreadKind.Topic, second)
        jump(UnreadKind.Direct, dm)
        val visit = store.state.value.visit
        store.dispatch(Action.NextUnread(UnreadKind.Direct))
        assertEquals(visit, store.state.value.visit)
        store.openView(inbox)
        assertEquals(filter, store.state.value.inboxFilter)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        jump(UnreadKind.Topic, first)
        assertEquals("Keep this reply", store.state.value.draft)
        job.cancelAndJoin()
    }

    @Test fun `counter reads use exact scopes even in filtered Inbox and reject stale reviews and double taps`() = runTest {
        val source = Client()
        val writes = mutableListOf<Feed>()
        val client = object : ChatClient by source {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
                assertTrue(read)
                assertNull(start)
                writes += feed
                delay(50)
                if (source.fail) throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        val group = Conversation.Direct.of(listOf(Person(11, "Alba"), Person(12, "Jo")), client.me)
        val rows = listOf(first, second, group).mapIndexed { i, chat -> UnreadRow(chat, 10L + i, 10L + i, 1, 0) }
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525), Change.Unreads(rows),
            Change.Subscriptions(listOf(Subscription(channel))), Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        store.openView(NavigationView("inbox", true))
        val filter = InboxFilter(query = "inbox")
        store.dispatch(Action.FilterInbox(filter))
        advanceUntilIdle()
        fun review(target: Feed) = Action.ReadCounter(requireNotNull(store.state.value.counterRead(target, 525)))
        val topic = Feed.Chat(first)
        val whole = Feed.ChannelHistory(channel)
        val old = review(whole)
        assertEquals(2, old.review.rows.size)
        val inbox = store.state.value
        assertNull(inbox.copy(unreads = null).counterRead(topic, 525))
        assertNull(inbox.copy(subscriptions = emptyMap()).counterRead(topic, 525))
        assertNull(inbox.copy(screen = Screen.Thread(first)).counterRead(topic, 525))
        assertNull(inbox.copy(screen = Screen.Home(Tab.Direct)).counterRead(whole, 525))
        val moved = TopicMove(first.key, channel.id, second.topic, 10, MoveRange.EntireTopic)
        assertNull(inbox.copy(topicMoves = mapOf(first.key to moved)).counterRead(topic, 525))
        val muted = Conversation.Direct.of(listOf(group.people.first()), client.me)
        val mutedInbox = inbox.copy(mutedUsers = setOf(muted.people.single().id),
            unreads = Change.Unreads(listOf(UnreadRow(muted, 21, 21, 1, 0))))
        assertNull(mutedInbox.counterRead(Feed.Chat(muted), 525))
        assertNull(store.state.value.counterRead(Feed.Recent, 525))
        assertNull(store.state.value.counterRead(topic, 154))
        assertNull(store.state.value.counterRead(Feed.ChannelHistory(channel.copy(name = "renamed")), 525))
        source.updates.emit(setOf(Change.Unreads(rows.toMutableList().apply { set(1, rows[1].copy(first = 44, last = 44)) })))
        advanceUntilIdle()
        store.dispatch(old)
        val mark = review(topic)
        store.dispatch(mark)
        store.dispatch(mark)
        advanceUntilIdle()
        assertEquals(listOf(topic), writes)
        assertEquals(filter, store.state.value.inboxFilter)
        store.dispatch(Action.FilterInbox(InboxFilter()))
        store.dispatch(review(whole))
        advanceUntilIdle()
        source.fail = true
        val dm = Feed.Chat(group)
        store.dispatch(review(dm))
        advanceUntilIdle()
        assertEquals(Problem.Network, store.state.value.problem)
        store.dispatch(Action.Back)
        store.openView(NavigationView("inbox", true))
        store.dispatch(mark)
        advanceUntilIdle()
        assertEquals(listOf(topic, whole, dm), writes)
        job.cancelAndJoin()
    }

    @Test fun `reviewed bulk reads clear only known IDs and keep arrivals and later flag changes across Back`() = runTest {
        val source = Client()
        val writes = mutableListOf<Feed>()
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
                writes += feed
                delay(500)
                if (source.fail) throw ChatFailure(Problem.Network)
            }
        }, this)
        val sync = store.startRefreshing()
        runCurrent()
        fun topic(vararg ids: Long) = UnreadRevision(ids.toList(), setOf(3L).intersect(ids.toSet())).row(first)
        val hidden = UnreadRevision(listOf(12L)).row(second)
        val dm = UnreadRevision(listOf(15L)).row(Conversation.Direct.of(listOf(Person(4, "Robin")), source.me))
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 530),
            Change.Subscriptions(listOf(Subscription(channel))), Change.Visibility(listOf(second.setting(TopicVisibility.Muted))),
            Change.Unreads(listOf(dm, hidden, topic(1, 3, 10)), incomplete = true)))
        advanceUntilIdle()
        store.openView(NavigationView("inbox", true)); advanceUntilIdle()
        val whole = Feed.ChannelHistory(channel)
        val review = Action.ReadCounter(requireNotNull(store.state.value.counterRead(whole, 530)))
        store.dispatch(review)
        assertEquals(listOf(dm), store.state.value.unreads?.rows)
        assertEquals(0, store.state.value.inbox(source.me)?.mentions)
        assertTrue(store.state.value.unreads!!.incomplete)
        store.dispatch(Action.Back)
        assertFalse(store.state.value.messages.last().unread)
        val changed = Change.Unreads(listOf(topic(1, 3, 10, 20), dm, hidden), incomplete = true)
        source.updates.emit(setOf(changed, Change.ReadFlags(listOf(MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Read, false)))))
        runCurrent()
        assertEquals(2, store.state.value.topicUnread(first)?.count)
        assertEquals(1, store.state.value.inbox(source.me)?.mentions)
        assertEquals(20L, store.state.value.topicUnread(first)?.last)
        advanceUntilIdle()
        assertEquals(2, store.state.value.topicUnread(first)?.count)
        assertNull(store.state.value.topicUnread(second))
        assertEquals(listOf(whole), writes)
        source.fail = true
        store.dispatch(Action.MarkRange(true))
        assertTrue(store.state.value.unreads!!.rows.isEmpty())
        val partial = Change.Unreads(listOf(topic(3, 20, 21)), incomplete = true)
        source.updates.emit(setOf(partial, Change.ReadFlags(listOf(MessageUpdate.Flags(setOf(15), MessageUpdate.Flag.Read, true)))))
        runCurrent()
        assertEquals(1, store.state.value.topicUnread(first)?.count)
        advanceUntilIdle()
        assertSame(partial, store.state.value.unreads)
        assertEquals(3, store.state.value.inbox(source.me)?.total)
        assertEquals(Problem.Network, store.state.value.problem)
        sync.cancelAndJoin()
    }

    @Test fun `complete bulk reads keep the current window and cached conversations without another fetch`() = runTest {
        val source = Client()
        val cleared = mutableListOf<AlertRemoval>()
        val store = WorkspaceStore(source, this, clearAlerts = { cleared += it })
        val sync = store.startRefreshing()
        runCurrent()
        val counts = Change.Unreads(listOf(UnreadRevision(listOf(1L, 3L)).row(first)))
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 530),
            Change.Subscriptions(listOf(Subscription(channel))), counts))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val before = source.fetches
        store.dispatch(Action.MarkRange(true)); advanceUntilIdle()
        assertEquals(listOf(AlertRemoval(setOf(1, 3))), cleared)
        repeat(3) {
            store.dispatch(Action.Back)
            assertFalse(store.state.value.messages.last().unread)
            store.dispatch(Action.Open(first))
            assertFalse(store.state.value.loading)
            assertFalse(store.state.value.messages.last().unread)
            advanceUntilIdle()
        }
        assertEquals(before, source.fetches)
        source.updates.emit(setOf(counts.copy(incomplete = true)))
        advanceUntilIdle()
        val previous = source.fetches
        store.dispatch(Action.MarkRange(true)); advanceUntilIdle()
        assertTrue(source.fetches > previous)
        sync.cancelAndJoin()
    }

    @Test fun `bulk previews separate channel, muted, unfollowed, direct and home scopes and leave search to Zulip`() {
        val third = Conversation.Thread(Channel(20, "product"), "Launch")
        val dm = Conversation.Direct.of(listOf(Person(4, "Robin")), Person(1, "Alex"))
        val snapshot = Change.Unreads(listOf(first, second, third, dm).mapIndexed { i, chat ->
            UnreadRevision(listOf(i + 1L, i + 11L)).row(chat)
        })
        val state = Workspace(unreads = snapshot, topicSettings = TopicSettings().apply(listOf(
            first.setting(TopicVisibility.Followed), second.setting(TopicVisibility.Muted))))
        assertEquals(setOf(1L, 11L), state.rangeReads(Feed.Chat(first)).ids)
        assertEquals(setOf(1L, 2L, 11L, 12L), state.rangeReads(Feed.ChannelHistory(channel)).ids)
        assertEquals(setOf(4L, 14L), state.rangeReads(Feed.Directs).ids)
        assertEquals(setOf(1L, 3L, 4L, 11L, 13L, 14L), state.rangeReads(Feed.Results(Search("in:home"))).ids)
        assertEquals(setOf(2L, 12L), state.rangeReads(Feed.Results(TopicRead.Muted.query)).ids)
        assertEquals(setOf(2L, 3L, 12L, 13L), state.rangeReads(Feed.Results(TopicRead.Unfollowed.query)).ids)
        val search = state.rangeReads(Feed.Results(Search("is:unread sender:me")))
        assertTrue(search.ids.isEmpty())
        assertFalse(search.complete)
        assertFalse(state.copy(unreads = Change.Unreads(listOf(UnreadRow(first, 1, 11, 2, 0)))).rangeReads(Feed.Recent).complete)
    }

    @Test fun `bottom reviews include skipped history but respect the actual feed, stale revisions and paused visits`() = runTest {
        val source = Client()
        val writes = mutableListOf<Feed>()
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
                assertTrue(read)
                assertNull(start)
                writes += feed
                delay(50)
            }
        }, this)
        val job = store.startRefreshing()
        runCurrent()
        store.reading.set(Setting.Read.Never)
        val dm = Conversation.Direct.of(listOf(Person(11, "Alba")), source.me)
        val rows = listOf(first, second, dm).mapIndexed { i, chat -> UnreadRow(chat, 10L + i, 20L + i, 3, 0, UnreadRevision()) }
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525), Change.Unreads(rows),
            Change.Subscriptions(listOf(Subscription(channel))), Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        fun review() = Action.ReadAtEnd(requireNotNull(store.state.value.endRead(525)))
        store.openView(NavigationView("feed", true))
        advanceUntilIdle()
        val combined = review()
        assertEquals(listOf(rows.first(), rows.last()), combined.review.rows)
        val view = store.state.value
        assertNull(view.copy(newer = true).endRead(525))
        assertNull(view.copy(screen = Screen.Results(Search("in:home"))).endRead(525))
        assertNull(view.copy(unreads = null).endRead(525))
        assertNull(view.endRead(154))
        store.dispatch(Action.JumpBoundary(oldest = false))
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        store.dispatch(combined)
        store.dispatch(combined)
        advanceUntilIdle()
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        val old = review()
        assertEquals(rows.take(2), old.review.rows)
        source.updates.emit(setOf(Change.Unreads(rows.map { it.copy(revision = UnreadRevision()) })))
        advanceUntilIdle()
        store.dispatch(old)
        store.dispatch(review())
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("stay"))
        advanceUntilIdle()
        val original = review()
        assertNull(store.state.value.copy(pausedForLink = true).endRead(525))
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(original)
        advanceUntilIdle()
        assertEquals(listOf(Feed.Results(Search("in:home")), Feed.ChannelHistory(channel)), writes)
        store.dispatch(review())
        advanceUntilIdle()
        assertEquals(Feed.Chat(first), writes.last())
        assertEquals("stay", store.state.value.draft)
        assertTrue(source.read.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun `listed unread changes require a complete empty counter and the same channel or latest topic message`() = runTest {
        val source = Client()
        val writes = mutableListOf<Feed>()
        val client = object : ChatClient by source {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
                assertFalse(read)
                assertNull(start)
                writes += feed
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val empty = Change.Unreads(emptyList())
        val hidden = Change.Unreads(listOf(UnreadRow(second, 4, 4, 1, 0)))
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525), empty,
            Change.Subscriptions(listOf(Subscription(channel))), Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        val whole = Feed.ChannelHistory(channel)
        val topic = Feed.Chat(first)
        fun review(target: Feed) = Action.MarkListedUnread(store.state.value.listedUnread(target, 525)!!)
        val recent = review(topic)
        val state = store.state.value
        assertNull(state.listedUnread(whole, 525))
        assertNull(state.listedUnread(topic, 154))
        assertNull(state.copy(unreads = null).listedUnread(topic, 525))
        assertNull(state.copy(unreads = empty.copy(incomplete = true)).listedUnread(topic, 525))
        assertNull(state.copy(subscriptions = emptyMap()).listedUnread(topic, 525))
        assertNull(state.listedUnread(Feed.Chat(first.copy(topic = first.topic.uppercase())), 525))
        source.newest++
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        store.dispatch(recent)
        store.dispatch(review(topic))
        store.dispatch(review(topic))
        advanceUntilIdle()
        assertEquals(listOf(topic), writes)
        store.dispatch(Action.Select(Tab.Channels))
        advanceUntilIdle()
        val channelReview = review(whole)
        source.updates.emit(setOf(hidden))
        advanceUntilIdle()
        assertTrue(store.state.value.inbox(client.me)!!.rows.isEmpty())
        assertNull(store.state.value.listedUnread(whole, 525))
        store.dispatch(channelReview)
        store.dispatch(Action.OpenChannel(channel))
        advanceUntilIdle()
        store.dispatch(recent)
        store.dispatch(review(topic))
        advanceUntilIdle()
        assertEquals(Screen.Topics(channel), store.state.value.screen)
        store.dispatch(Action.Back)
        source.updates.emit(setOf(empty))
        advanceUntilIdle()
        store.dispatch(channelReview)
        store.dispatch(review(whole))
        advanceUntilIdle()
        assertEquals(listOf(topic, topic, whole), writes)
        assertEquals(Screen.Home(Tab.Channels), store.state.value.screen)
        sync.cancelAndJoin()
    }

    @Test fun `topic status reads reject changed views filters and unavailable operators instead of broadening the write`() = runTest {
        val source = Client()
        val writes = mutableListOf<Feed>()
        val client = object : ChatClient by source {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
                assertTrue(read)
                assertNull(start)
                writes += feed
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 365)))
        advanceUntilIdle()
        val state = store.state.value
        assertTrue(state.topicReads(264).isEmpty())
        assertEquals(listOf(TopicRead.Unfollowed), state.topicReads(265))
        assertEquals(TopicRead.entries, state.topicReads(366))
        store.dispatch(Action.ReadTopics(TopicRead.Muted, state.visit))
        store.openView(NavigationView("inbox", true))
        val review = Action.ReadTopics(TopicRead.Unfollowed, store.state.value.visit)
        store.dispatch(Action.FilterInbox(InboxFilter(RecentTopics.Followed)))
        store.dispatch(review)
        store.dispatch(Action.Back)
        store.dispatch(review)
        store.dispatch(Action.Find(TopicRead.Unfollowed.query.text))
        store.dispatch(review.copy(visit = store.state.value.visit))
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        store.dispatch(Action.Back)
        store.dispatch(review.copy(visit = store.state.value.visit))
        advanceUntilIdle()
        assertEquals(listOf(Feed.Results(Search("is:unread -is:followed -is:dm"))), writes)
        sync.cancelAndJoin()
    }

    @Test fun `paged Inbox without an index excludes muted senders and opens beyond the first loaded unread`() = runTest {
        val source = Client()
        val requests = mutableListOf<Position>()
        val hidden = Person(9, "Hidden")
        source.pageFor = { feed, position ->
            requests += position
            if (feed is Feed.Chat) Page(listOf(Message(4, source.me, first, 0, "older", true)), true, anchor = 4)
            else Page(listOf(Message(12, source.me, first, 0, "first", true), Message(13, hidden, second, 0, "hidden", true),
                Message(14, source.me, first, 0, "second", true, mentioned = true)), false)
        }
        val store = WorkspaceStore(source, this)
        val job = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))), Change.MutedUsers(setOf(hidden.id))))
        store.openView(NavigationView("inbox", true))
        advanceUntilIdle()
        assertNull(store.state.value.inbox(source.me))
        assertEquals(listOf(UnreadRow(first, 12, 14, 2, 1)), store.state.value.inboxPage())
        assertTrue(store.state.value.more)
        store.dispatch(Action.FilterInbox(InboxFilter(foldedChannels = setOf(channel.id))))
        store.dispatch(Action.MarkRange(true))
        assertFalse(store.state.value.markingRange)
        store.dispatch(Action.FilterInbox(InboxFilter()))
        store.dispatch(Action.OpenUnread(first.key))
        advanceUntilIdle()
        assertEquals(Position.FirstUnread, requests.last())
        assertEquals(4L, store.state.value.feedAnchor)
        job.cancelAndJoin()
    }

    @Test fun `a late inbox response cannot replace the channel list`() = runTest {
        val store = WorkspaceStore(Client(), this)
        runCurrent()
        store.dispatch(Action.Select(Tab.Channels))
        advanceUntilIdle()
        assertEquals(listOf(channel), store.state.value.channels)
        assertTrue(store.state.value.messages.isEmpty())
    }

    @Test fun `invitation delivery permissions are independent across legacy and group policies`() {
        val directory = GroupDirectory(mapOf(7L to UserGroup(7, "role:fullmembers", "", setOf(1), emptySet(), system = true)), emptyList())
        val all = GroupPermission(setOf(1), emptySet())
        fun options(level: Int, role: UserRole, policy: Int, group: GroupPermission? = null) = inviteOptions(
            1, role, level, directory, all, null, null, emptyList(), emptySet(), emptySet(), group, policy)
        assertFalse(options(266, UserRole.Member, 1).notifyChoice)
        assertTrue(options(267, UserRole.Member, 1).notifyChoice)
        assertEquals(listOf(InviteMethod.Link), options(320, UserRole.Member, 2).methods)
        assertTrue(InviteMethod.Email in options(320, UserRole.Member, 3).methods)
        assertTrue(InviteMethod.Email in options(320, UserRole.Moderator, 4).methods)
        assertEquals(listOf(InviteMethod.Link), options(321, UserRole.Owner, 1).methods)
        assertTrue(InviteMethod.Email in options(321, UserRole.Member, 6, all).methods)
        assertTrue(options(525, UserRole.Guest, 1, all).methods.isEmpty())
    }

    @Test fun `email review retains rejected input and never replays partial or ambiguous sends`() = runTest {
        var choices = InviteOptions(listOf(UserRole.Member), emptyList(), emptyList(), emptyList(), false,
            listOf(InviteMethod.Email), true)
        var posts = 0
        var refreshes = 0
        val client = object : ChatClient by Client() {
            override suspend fun inviteOptions() = choices
            override suspend fun sendInvitations(input: NewInvite, notifyChoice: Boolean): InviteDelivery {
                delay(10)
                return when (++posts) {
                    1 -> InviteDelivery(false, limit = InviteLimit.Daily)
                    2 -> InviteDelivery(true, listOf("maya@example.org"))
                    else -> throw ChatFailure(Problem.Network)
                }
            }
        }
        val store = InviteCreation(client, this) { refreshes++ }
        store.open()
        advanceUntilIdle()
        assertEquals(InviteMethod.Email, store.state.value!!.input.method)
        val input = NewInvite(method = InviteMethod.Email, addresses = " jo@example.org, JO@example.org\nmaya@example.org", notify = false)
        assertEquals(listOf("jo@example.org", "maya@example.org"), input.recipients)
        assertFalse(choices.valid(input.copy(addresses = "jo@example.org, bad")))
        assertFalse(choices.valid(input.copy(addresses = ", \n")))
        assertFalse(input.toString().contains("@"))
        store.edit(input)
        store.review()
        choices = choices.copy(methods = listOf(InviteMethod.Link))
        store.submit()
        advanceUntilIdle()
        assertEquals(0, posts)
        assertFalse(store.state.value!!.ready)
        choices = choices.copy(methods = listOf(InviteMethod.Email))
        store.apply(setOf(Change.InvitePermissions))
        advanceUntilIdle()
        store.review()
        store.submit()
        advanceUntilIdle()
        assertEquals(input, store.state.value!!.input)
        assertEquals(InviteLimit.Daily, store.state.value!!.delivery?.limit)
        store.review()
        store.submit()
        store.submit()
        advanceUntilIdle()
        assertEquals(listOf("maya@example.org"), store.state.value!!.delivery?.rejected)
        assertTrue(store.state.value!!.finished)
        store.apply(setOf(Change.Registered))
        store.review()
        store.submit()
        advanceUntilIdle()
        assertEquals(2, posts)
        store.back()
        assertEquals(1, refreshes)
        store.open()
        advanceUntilIdle()
        store.edit(input)
        store.review()
        store.submit()
        advanceUntilIdle()
        assertTrue(store.state.value!!.uncertain)
        assertFalse(store.state.value!!.ready)
        store.back()
        assertEquals(2, refreshes)
    }

    @Test fun `creating invitation links rechecks defaults and private history then identifies the exact returned link`() = runTest {
        val base = Client()
        val private = InviteChannel(Channel(40, "releases", true), false)
        var choices = InviteOptions(listOf(UserRole.Guest, UserRole.Member), listOf(channel), listOf(private), emptyList(), true)
        val old = Invitation(InviteKey(2, true), null, UserRole.Member, 1, 200, null, true)
        val new = old.copy(key = InviteKey(1, true))
        var posted = 0
        val client = object : ChatClient by base {
            override suspend fun inviteOptions() = choices
            override suspend fun createInviteLink(input: NewInvite): String {
                delay(20)
                posted++
                return "https://demo.example.org/join/new/"
            }
            override suspend fun invitations() = InvitationList(listOf(old, new), mapOf(new.key to "https://demo.example.org/join/new/"))
        }
        var selected: Invitation? = null
        val store = InviteCreation(client, this) { selected = it }
        store.open()
        advanceUntilIdle()
        val input = NewInvite(channels = setOf(private), welcome = InviteWelcome.Custom, text = "🌱".repeat(8000))
        assertTrue(choices.valid(input))
        assertFalse(choices.valid(input.copy(text = input.text + "x")))
        assertFalse(choices.valid(input.copy(role = UserRole.Guest)))
        assertFalse(choices.valid(input.copy(period = InvitePeriod.Custom, customMinutes = "0")))
        store.edit(input)
        store.review()
        choices = choices.copy(defaults = emptyList())
        store.submit()
        advanceUntilIdle()
        assertTrue(store.state.value!!.changed)
        assertEquals(input, store.state.value!!.input)
        store.review()
        choices = choices.copy(channels = listOf(private.copy(sharedHistory = true)))
        store.submit()
        advanceUntilIdle()
        assertFalse(store.state.value!!.ready)
        assertEquals(0, posted)
        store.edit(input.copy(channels = choices.channels.toSet()))
        store.review()
        store.submit()
        store.submit()
        advanceUntilIdle()
        assertEquals(1, posted)
        assertFalse(store.state.value.toString().contains("/join/"))
        store.viewLink()
        assertEquals(new, selected)
    }

    @Test fun `invitation reviews recheck access, remote revocations and expiration before disclosing a link`() = runTest {
        val base = Client()
        var role = UserRole.Owner
        var now = 100L
        val link = Invitation(InviteKey(1, true), null, UserRole.Guest, 5, 80, 120, false)
        val owner = link.copy(key = InviteKey(1, false), email = "owner@example.org", role = UserRole.Owner)
        var items = listOf(link, owner)
        var url = "https://demo.example.org/join/example/"
        var copies = 0
        var revocations = 0
        val client = object : ChatClient by base {
            override val webOrigin = "https://demo.example.org"
            override suspend fun currentRole() = role
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, role, true))
            override suspend fun invitations(): InvitationList {
                delay(10)
                return InvitationList(items, mapOf(link.key to url))
            }
            override suspend fun revokeInvitation(key: InviteKey) { revocations++ }
        }
        val store = Invitations(client, this) { now }
        store.open()
        advanceUntilIdle()
        store.review(owner, InviteAction.Revoke)
        role = UserRole.Administrator
        store.confirm { fail() }
        advanceUntilIdle()
        assertEquals(0, revocations)
        assertEquals(listOf(link), store.state.value!!.items)
        store.review(link, InviteAction.Resend)
        assertNull(store.state.value!!.review)
        store.review(link, InviteAction.Copy)
        store.confirm { assertEquals(url, it); copies++ }
        advanceUntilIdle()
        assertEquals(InviteNotice.Copied, store.state.value!!.notice)
        url = "https://demo.example.org.evil.example/join/example/"
        store.review(link, InviteAction.Copy)
        store.confirm { copies++ }
        advanceUntilIdle()
        assertEquals(Problem.Server, store.state.value!!.problem)
        url = "https://demo.example.org/join/example/"
        store.review(link, InviteAction.Copy)
        items = emptyList()
        store.apply(setOf(Change.Invitations))
        advanceUntilIdle()
        assertEquals(InviteNotice.Changed, store.state.value!!.notice)
        assertNull(store.state.value!!.review)
        items = listOf(link)
        store.open()
        advanceUntilIdle()
        store.review(link, InviteAction.Copy)
        store.confirm { copies++ }
        now = 120
        advanceUntilIdle()
        assertTrue(store.state.value!!.items.isEmpty())
        now = 101
        store.open()
        advanceUntilIdle()
        store.review(link, InviteAction.Copy)
        store.confirm { copies++ }
        runCurrent()
        store.close()
        advanceUntilIdle()
        assertNull(store.state.value)
        assertEquals(1, copies)
    }

    @Test fun `resend is single shot when a response is lost and invitation events arrive during the request`() = runTest {
        val base = Client()
        var calls = 0
        val email = Invitation(InviteKey(2, false), "jo@example.org", UserRole.Member, 1, 100, null, true)
        val client = object : ChatClient by base {
            override suspend fun invitations() = InvitationList(listOf(email), emptyMap())
            override suspend fun resendInvitation(id: Long) {
                assertEquals(2L, id)
                calls++
                delay(20)
                throw ChatFailure(Problem.Network)
            }
        }
        val store = Invitations(client, this)
        store.open()
        advanceUntilIdle()
        store.review(email, InviteAction.Resend)
        store.confirm { fail() }
        runCurrent()
        store.confirm { fail() }
        store.apply(setOf(Change.Invitations))
        advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(InviteNotice.Unconfirmed, store.state.value!!.notice)
        assertNull(store.state.value!!.review)
        assertFalse(store.state.value.toString().contains(email.email!!))
    }

    @Test fun `default channel reviews track permissions, server changes and uncertain writes without replay`() = runTest {
        val base = Client()
        val original = DefaultChannel(channel, false, true)
        val other = DefaultChannel(Channel(20, "news"), true, false)
        var target = other
        val writes = mutableListOf<Pair<Long, Boolean>>()
        val client = object : ChatClient by base {
            override suspend fun defaultChannels(): List<DefaultChannel> {
                val snapshot = listOf(target, original, DefaultChannel(Channel(30, "private", true), false, false))
                delay(50)
                return snapshot
            }
            override suspend fun setDefaultChannel(id: Long, selected: Boolean) {
                writes.add(id to selected)
                delay(50)
                if (writes.size > 1) target = target.copy(selected = selected)
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        val defaults = store.defaults
        fun panel() = defaults.state.value!!
        defaults.open()
        advanceUntilIdle()
        assertEquals(listOf(original), panel().items)
        defaults.review(original)
        assertNull(panel().review)
        base.admin = true
        base.updates.emit(setOf(Change.AccountChanged))
        advanceUntilIdle()
        assertEquals(listOf(original, other), panel().items)
        defaults.review(other)
        base.updates.emit(setOf(Change.Channels))
        runCurrent()
        target = other.copy(selected = true)
        base.updates.emit(setOf(Change.DefaultChannels))
        advanceUntilIdle()
        defaults.confirm()
        assertNull(panel().review)
        assertTrue(writes.isEmpty())
        defaults.review(target)
        defaults.confirm()
        defaults.confirm()
        defaults.back()
        advanceUntilIdle()
        assertEquals(Problem.Network, panel().failed)
        assertEquals(target, panel().review)
        defaults.confirm()
        advanceUntilIdle()
        assertEquals(listOf(20L to false, 20L to false), writes)
        assertNull(panel().review)
        assertEquals(listOf(original, other), panel().items)
        defaults.review(other)
        base.admin = false
        base.updates.emit(setOf(Change.Registered))
        advanceUntilIdle()
        assertNull(panel().review)
        assertFalse(panel().admin)
        defaults.open()
        defaults.back()
        advanceUntilIdle()
        assertNull(defaults.state.value)
        sync.cancel()
    }

    @Test fun `channel discovery uses live subscriptions and restores the same list behind details archives and creation`() = runTest {
        val source = Client()
        val other = Channel(20, "research")
        var directories = 0
        var memberships = 0
        var details = 0
        val client = object : ChatClient by source {
            override suspend fun channels(): List<Channel> { memberships++; return listOf(channel) }
            override suspend fun discover(): List<ChannelInfo> {
                directories++
                return source.discover().map { it.copy(folder = 1, weeklyTraffic = 24, subscriberCount = 5) }
            }
            override suspend fun channelInfo(id: Long): ChannelInfo { details++; return ChannelInfo(other) }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        val channels = store.channels
        fun browse() = channels.state.value!!.panel as ChannelPanel.Browse
        channels.browse(); advanceUntilIdle()
        val original = browse()
        assertEquals(other, original.available.single().channel)
        val filter = DiscoveryFilter(RecentFolder(1), DiscoveryOrder.Activity)
        fun matches() = ChannelSearch(browse().rows(filter), "search").rows
        assertEquals(original.available, matches())
        repeat(2) {
            channels.details(other, joined = false); advanceUntilIdle()
            assertTrue(channels.state.value!!.panel is ChannelPanel.Details)
            channels.back()
            assertSame(original, browse())
            assertEquals(original.available, matches())
            assertFalse(channels.state.value!!.busy)
        }
        channels.archived(); advanceUntilIdle(); channels.back()
        assertSame(original, browse())
        channels.startCreation(); channels.back()
        assertSame(original, browse())
        assertEquals(2, details)
        assertEquals(1, directories)
        assertEquals(0, memberships)
        channels.browse(); advanceUntilIdle()
        assertNotSame(original, browse())
        channels.close(); channels.browse(); advanceUntilIdle()
        assertEquals(3, directories)
        sync.cancel(); runCurrent()
        channels.details(other, joined = false); channels.back(); advanceUntilIdle()
        assertEquals(4, directories)
        assertEquals(1, memberships)
    }

    @Test fun `a changed subscription invalidates discovery behind details and cancels late directory results`() = runTest {
        val source = Client()
        val other = Channel(20, "research")
        var calls = 0
        val gate = CompletableDeferred<Unit>()
        val client = object : ChatClient by source {
            override suspend fun discover(): List<ChannelInfo> {
                if (++calls == 2) withContext(NonCancellable) { gate.await() }
                return source.discover()
            }
            override suspend fun channelInfo(id: Long) = ChannelInfo(other)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val original = Change.Subscriptions(listOf(Subscription(channel)))
        source.updates.emit(setOf(Change.Registered, original)); advanceUntilIdle()
        val channels = store.channels
        channels.browse(); advanceUntilIdle()
        channels.details(other, joined = false); advanceUntilIdle()
        source.updates.emit(setOf(Change.Subscriptions(listOf(Subscription(other))))); advanceUntilIdle()
        channels.back(); runCurrent()
        assertEquals(2, calls)
        assertTrue(channels.state.value!!.busy)
        source.updates.emit(setOf(original)); runCurrent()
        val restored = channels.state.value!!.panel as ChannelPanel.Browse
        assertEquals(other, restored.available.single().channel)
        gate.complete(Unit); advanceUntilIdle()
        assertSame(restored, channels.state.value!!.panel)
        channels.archived(); advanceUntilIdle(); channels.back()
        assertSame(restored, channels.state.value!!.panel)
        assertEquals(3, calls)
        source.updates.emit(setOf(Change.AccessDenied)); runCurrent()
        assertEquals(Problem.Forbidden, channels.state.value?.problem)
        assertTrue((channels.state.value!!.panel as ChannelPanel.Browse).available.isEmpty())
        sync.cancel()
    }

    @Test fun `channel discovery excludes subscriptions and creation keeps input on failure`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val own = GroupPermission(setOf(1), emptySet())
        store.channels.apply(setOf(Change.ChannelCreation(ChannelCreationPolicy(null, own, null, null, false, false, 60, 1024))))
        store.dispatch(Action.Select(Tab.Channels))
        store.channels.browse()
        advanceUntilIdle()
        val browse = store.channels.state.value!!.panel as ChannelPanel.Browse
        assertEquals("research", browse.available.single().channel.name)
        store.channels.startCreation()
        advanceUntilIdle()
        val form = store.channels.state.value!!.panel as ChannelPanel.Create
        assertTrue(form.input.private)
        val input = form.input.copy(name = "  Operations  ", description = "Planning")
        store.channels.edit(input)
        client.fail = true
        store.channels.create()
        store.channels.create()
        runCurrent()
        store.channels.apply(setOf(Change.Groups))
        store.channels.back()
        advanceUntilIdle()
        assertEquals(1, client.creations)
        assertEquals(form.copy(input = input), store.channels.state.value?.panel)
        assertEquals(Problem.Forbidden, store.channels.state.value?.problem)
        client.fail = false
        store.channels.create()
        advanceUntilIdle()
        assertNull(store.channels.state.value)
        assertEquals(Screen.Topics(Channel(30, "Operations", true)), store.state.value.screen)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Channels), store.state.value.screen)
    }

    @Test fun `bulk subscriptions review active recursive group members once and reconcile a lost response`() = runTest {
        val source = Client()
        source.directory = (1L..8L).map { Person(it, "User $it") }
        val team = UserGroup(11, "Team", "", setOf(1, 2, 4), setOf(12, 13))
        val nested = UserGroup(12, "Child", "", setOf(2, 3, 5, 6, 9), emptySet())
        val old = UserGroup(13, "Old", "", setOf(7), emptySet(), inactive = true)
        val admins = UserGroup(14, "Admins", "", setOf(1), emptySet(), system = true)
        source.groups = listOf(team, nested, old, admins)
        val writes = mutableListOf<Pair<Set<Long>, Boolean?>>()
        var members = setOf(1L, 4L)
        var reads = 0
        val client = object : ChatClient by source {
            override suspend fun groups() = source.groups.also { reads++ }
            override suspend fun subscriberIds(id: Long) = members
            override suspend fun subscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? {
                writes += ids to notify
                members += ids
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.MutedUsers(setOf(5)),
            Change.UserPolicy(530, addSubscribers = GroupPermission(emptySet(), setOf(14)), subscriptionMessageLimit = 2)))
        advanceUntilIdle()
        val channels = store.channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Members
        fun picker() = requireNotNull(channels.picker.state.value)
        channels.details(channel, true); advanceUntilIdle(); channels.members(true); advanceUntilIdle()
        assertTrue(panel().details.canAdd)
        channels.browseMembers(true); advanceUntilIdle()
        assertEquals(listOf("Child", "Team"), picker().sources.map { it.name })
        val count = reads
        channels.picker.choose(picker().sources.last()); advanceUntilIdle()
        assertEquals(listOf(2L, 3L, 6L), picker().people.map { it.id }); assertEquals(count, reads)
        channels.reviewSubscribers(picker(), setOf(2, 7)); assertNull(panel().review)
        channels.reviewSubscribers(picker(), setOf(2, 3, 6)); val first = requireNotNull(panel().review)
        assertTrue(first.overLimit); channels.subscribe(first, true); assertTrue(writes.isEmpty())
        channels.back(); assertNull(panel().review); assertEquals(3, picker().people.size)
        channels.reviewSubscribers(picker(), setOf(2, 3)); val next = requireNotNull(panel().review)
        channels.subscribe(first, false); assertFalse(channels.state.value!!.busy)
        channels.subscribe(next, true); channels.subscribe(next, true); advanceUntilIdle()
        assertEquals(listOf(setOf(2L, 3L) to true), writes); assertEquals(count + 1, reads)
        assertEquals(SubscriberReceipt(2, setOf(2, 3), true, null), panel().receipt)
        assertEquals(listOf(6L, 7L, 8L), panel().people.map { it.id }); assertNull(channels.picker.state.value)
        sync.cancelAndJoin()
    }

    @Test fun `bulk subscriptions reject changes to the channel source recipients audience and actor`() = runTest {
        val base = Client()
        base.admin = true
        val origin = Channel(20, "research")
        val target = channel.copy(private = true)
        val sam = Person(2, "Sam")
        val maya = Person(3, "Maya")
        base.directory = listOf(base.me, sam, maya)
        var shared = false
        var subscribed = setOf(1L)
        var source = setOf(1L, 2L, 3L)
        var writes = 0
        var failRead = false
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = if (id == origin.id) ChannelInfo(origin) else ChannelInfo(target, sharedHistory = shared)
            override suspend fun subscriberIds(id: Long): Set<Long> {
                if (id == origin.id) return source
                if (failRead && writes == 2) throw ChatFailure(Problem.Network)
                return subscribed
            }
            override suspend fun subscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean {
                assertEquals(target, channel); assertEquals(false, notify)
                writes++; subscribed += 2L
                return false
            }
        }
        val channels = WorkspaceStore(client, this).channels
        channels.apply(setOf(Change.UserPolicy(515)))
        channels.details(target, true); advanceUntilIdle(); channels.members(true); advanceUntilIdle()
        fun panel() = channels.state.value!!.panel as ChannelPanel.Members
        fun picker() = requireNotNull(channels.picker.state.value)
        fun review(): SubscriberBatch {
            channels.browseMembers(false); advanceUntilIdle()
            assertEquals(listOf(MemberSource.Subscribers(origin)), picker().sources)
            channels.picker.choose(picker().sources.single()); advanceUntilIdle()
            channels.reviewSubscribers(picker(), picker().people.mapTo(mutableSetOf()) { it.id })
            return requireNotNull(panel().review)
        }
        val stale = review(); channels.apply(setOf(Change.People)); channels.subscribe(stale, false); advanceUntilIdle()
        assertNull(panel().review)
        fun reject(change: () -> Unit) {
            val batch = review(); change(); channels.subscribe(batch, false); advanceUntilIdle()
            assertNull(panel().review); assertNotNull(channels.state.value!!.problem); assertEquals(0, writes)
        }
        reject { shared = true }; shared = false
        reject { base.admin = false }; base.admin = true
        reject { subscribed = setOf(1, 3) }; subscribed = setOf(1)
        reject { source = setOf(1, 2) }; source = setOf(1, 2, 3)
        reject { base.directory = listOf(base.me, sam, maya.copy(name = "New")) }; base.directory = listOf(base.me, sam, maya)
        channels.subscribe(review(), false); advanceUntilIdle()
        assertEquals(SubscriberReceipt(2, setOf(2L), true, false), panel().receipt); assertEquals(listOf(maya), panel().people)
        failRead = true
        channels.subscribe(review(), false); advanceUntilIdle()
        assertEquals(SubscriberReceipt(1, emptySet(), false, false), panel().receipt); assertEquals(2, writes)
    }

    @Test fun `adding subscribers reads membership ids and one directory with fresh exclusions on each visit`() = runTest {
        val source = Client()
        val alex = Person(30, "Alex")
        val sam = Person(3, "Sam")
        val other = Person(4, "SAM")
        var members = setOf(alex.id)
        var ids = 0
        var users = 0
        val client = object : ChatClient by source {
            override suspend fun subscribers(id: Long): List<Person> = error("resolved members before fetching the same users again")
            override suspend fun subscriberIds(id: Long) = members.also { ids++ }
            override suspend fun people() = listOf(other, alex, source.me, sam).also { users++ }
        }
        val channels = WorkspaceStore(client, this).channels
        channels.details(channel, joined = true); advanceUntilIdle()
        fun open(): ChannelPanel.Members {
            channels.members(adding = true); advanceUntilIdle()
            return channels.state.value!!.panel as ChannelPanel.Members
        }
        val panel = open()
        assertEquals(1, ids); assertEquals(1, users)
        assertSame(panel.people, panel.matching("  "))
        assertEquals(listOf(sam, other), panel.matching(" saM "))
        assertEquals(sam, panel.matching(" #3 ").single())
        assertEquals(other, panel.matching("4").single())
        assertTrue(panel.matching("#03").isEmpty()); assertTrue(panel.matching("#30").isEmpty())
        members = setOf(sam.id, source.me.id)
        val refreshed = open()
        assertEquals(listOf(alex, other), refreshed.people)
        assertTrue(refreshed.matching("#3").isEmpty())
        assertEquals(2, ids); assertEquals(2, users)
    }

    @Test fun `subscriber removal keeps selections across filters and Back and reconciles exactly once after a lost response`() = runTest {
        val base = Client()
        base.directory = listOf(base.me, Person(2, "Sam"), Person(3, "Sam"), Person(4, "Lee"), Person(5, "Jo"))
        val team = GroupPermission(emptySet(), setOf(11L))
        base.groups = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Leads", "", setOf(1, 2), emptySet()))
        val target = channel.copy(private = true)
        val info = ChannelInfo(target, permissions = SubscriberPermissions(remove = team, subscribe = team))
        var members = setOf(1L, 2L, 3L, 4L, 5L)
        val writes = mutableListOf<Pair<Set<Long>, Boolean?>>()
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = info
            override suspend fun subscriberIds(id: Long) = members
            override suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? {
                assertEquals(target, channel)
                writes += ids to notify
                members -= ids
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(setOf(5L))
        val channels = store.channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Members
        channels.apply(setOf(Change.UserPolicy(515, subscriptionMessageLimit = 1)))
        channels.details(target, true); advanceUntilIdle(); channels.members(); advanceUntilIdle()
        assertEquals(setOf(2L, 3L, 4L), panel().removable.keys)
        channels.selectRemovals(panel(), setOf(1, 2)); assertNull(panel().selection)
        channels.selectRemovals(panel(), setOf(5)); assertNull(panel().selection)
        channels.selectRemovals(panel(), emptySet()); channels.reviewRemoval(panel()); assertNull(panel().removal)
        channels.selectRemovals(panel(), setOf(panel().matching("#2").single().id))
        channels.selectRemovals(panel(), panel().selection!! + panel().matching("#3").single().id)
        assertEquals(4L, panel().matching("Lee").single().id)
        channels.reviewRemoval(panel())
        val first = requireNotNull(panel().removal)
        assertEquals(listOf(2L, 3L), first.people.map { it.user.person.id })
        assertEquals(listOf(AfterRemoval.SeparateGrant, AfterRemoval.Private), first.people.map { it.access })
        assertTrue(first.overLimit); channels.unsubscribe(first, true); assertFalse(channels.state.value!!.busy)
        channels.back(); assertEquals(setOf(2L, 3L), panel().selection)
        channels.back(); assertNull(panel().selection); channels.unsubscribe(first, false)
        assertTrue(writes.isEmpty())
        channels.selectRemovals(panel(), setOf(3, 2)); channels.reviewRemoval(panel())
        val review = requireNotNull(panel().removal)
        channels.unsubscribe(first, false); assertFalse(channels.state.value!!.busy)
        channels.unsubscribe(review, false); channels.unsubscribe(review, false); channels.back(); advanceUntilIdle()
        assertEquals(listOf(setOf(2L, 3L) to false), writes)
        assertEquals(SubscriberReceipt(2, setOf(2, 3), true, null), panel().receipt)
        assertEquals(setOf(1L, 4L, 5L), panel().people.map { it.id }.toSet())
        assertNull(panel().selection); assertNull(panel().removal)
    }

    @Test fun `subscriber removals reject stale identities authority membership channel and in-flight changes`() = runTest {
        val base = Client()
        val actor = OrganizationUser(base.me, UserRole.Member, true)
        val guest = OrganizationUser(Person(2, "Lee"), UserRole.Guest, true)
        val bot = OrganizationUser(Person(3, "Build"), UserRole.Bot, true, botOwner = 1, botRole = UserRole.Member)
        var users = listOf(actor, guest, bot)
        var members = setOf(1L, 2L, 3L)
        val grant = UserGroup(10, "Team", "", setOf(1), emptySet())
        val original = ChannelInfo(channel, permissions = SubscriberPermissions(remove = GroupPermission(emptySet(), setOf(10))))
        var info = original
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long): ChannelInfo { delay(10); return info }
            override suspend fun subscriberIds(id: Long) = members
            override suspend fun organizationUsersById(ids: Set<Long>) = users.filter { it.person.id in ids }
            override suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? { writes++; return false }
        }
        val channels = WorkspaceStore(client, this).channels
        channels.apply(setOf(Change.UserPolicy(514)))
        channels.details(channel, true); advanceUntilIdle()
        fun panel() = channels.state.value!!.panel as ChannelPanel.Members
        fun review(): SubscriberRemoval {
            base.groups = listOf(grant); users = listOf(actor, guest, bot); members = setOf(1, 2, 3); info = original
            channels.members(); advanceUntilIdle()
            assertEquals(AfterRemoval.Guest, panel().removable.getValue(2).access)
            assertEquals(AfterRemoval.Public, panel().removable.getValue(3).access)
            channels.selectRemovals(panel(), setOf(2, 3)); channels.reviewRemoval(panel())
            return requireNotNull(panel().removal)
        }
        fun reject(change: () -> Unit) {
            val review = review(); change(); channels.unsubscribe(review, null); advanceUntilIdle()
            assertNull(panel().removal); assertEquals(Problem.DirectoryChanged, channels.state.value?.problem); assertEquals(0, writes)
        }
        reject { users = listOf(actor, guest.copy(person = Person(2, "Renamed")), bot) }
        reject { users = listOf(actor, guest.copy(active = false), bot) }
        reject { users = listOf(actor.copy(role = UserRole.Guest), guest, bot) }
        reject { users = listOf(actor, guest, bot.copy(botOwner = 4)) }
        reject { base.groups = emptyList() }
        reject { members -= 3L }; reject { members -= 1L }
        reject { info = original.copy(channel = channel.copy(name = "Renamed")) }
        reject { info = original.copy(webPublic = true) }; reject { info = original.copy(sharedHistory = false) }
        reject { info = original.copy(permissions = SubscriberPermissions()) }
        val old = review(); channels.apply(setOf(Change.People)); channels.unsubscribe(old, null); assertNull(panel().removal)
        val checking = review(); channels.unsubscribe(checking, null); runCurrent(); channels.apply(setOf(Change.Groups)); advanceUntilIdle()
        assertNull(panel().removal); assertEquals(Problem.DirectoryChanged, channels.state.value?.problem)
        base.groups = emptyList(); info = original.copy(webPublic = true)
        channels.members(); advanceUntilIdle()
        assertEquals(setOf(3L), panel().removable.keys); assertEquals(AfterRemoval.Web, panel().removable.getValue(3).access)
        channels.reviewRemoval(panel(), bot.person); val last = requireNotNull(panel().removal)
        channels.unsubscribe(last, false); assertFalse(channels.state.value!!.busy)
        channels.unsubscribe(last, null); runCurrent(); channels.close(); advanceUntilIdle()
        assertEquals(0, writes); assertNull(channels.state.value)
    }

    @Test fun `removal failures partial application and unavailable verification never replay the batch`() = runTest {
        val base = Client()
        base.directory = listOf(base.me, Person(2, "Sam"), Person(3, "Lee"))
        var members = setOf(1L, 2L, 3L)
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, permissions = SubscriberPermissions(administer = GroupPermission(setOf(1), emptySet())))
            override suspend fun subscriberIds(id: Long): Set<Long> {
                if (writes == 3) throw ChatFailure(Problem.Network)
                return members
            }
            override suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean {
                assertNull(notify)
                if (++writes == 1) throw ChatFailure(Problem.Network)
                members -= 2L
                return false
            }
        }
        val channels = WorkspaceStore(client, this).channels
        channels.apply(setOf(Change.UserPolicy(514)))
        channels.details(channel, true); advanceUntilIdle(); channels.members(); advanceUntilIdle()
        fun panel() = channels.state.value!!.panel as ChannelPanel.Members
        fun confirm() {
            channels.reviewRemoval(panel()); channels.unsubscribe(requireNotNull(panel().removal), null); advanceUntilIdle()
        }
        channels.selectRemovals(panel(), setOf(2, 3)); confirm()
        assertEquals(Problem.Network, channels.state.value?.problem); assertEquals(setOf(2L, 3L), panel().selection)
        assertNull(panel().removal); assertEquals(1, writes)
        confirm(); assertEquals(SubscriberReceipt(2, setOf(2), true, false), panel().receipt)
        assertEquals(setOf(1L, 3L), panel().people.map { it.id }.toSet())
        channels.selectRemovals(panel(), setOf(3)); confirm()
        assertEquals(SubscriberReceipt(1, emptySet(), false, false), panel().receipt)
        assertTrue(panel().removable.isEmpty()); assertEquals(3, writes)
    }

    @Test fun `subscriber notifications use separate add and removal capabilities and never affect self subscriptions`() = runTest {
        val base = Client()
        val maya = Person(2, "Maya")
        base.directory = listOf(base.me, maya)
        val writes = mutableListOf<Boolean?>()
        val client = object : ChatClient by base {
            override suspend fun subscriberIds(id: Long) = if (writes.size == 1) setOf(1L, 2L) else setOf(1L)
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, permissions = SubscriberPermissions(remove = GroupPermission(setOf(1), emptySet())))
            override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?, notify: Boolean?) {
                writes += notify
            }
            override suspend fun unsubscribeMany(channel: Channel, ids: Set<Long>, notify: Boolean?): Boolean? {
                assertEquals(setOf(maya.id), ids)
                writes += notify
                return notify
            }
        }
        val channels = WorkspaceStore(client, this).channels
        fun level(value: Int) = channels.apply(setOf(Change.UserPolicy(value)))
        fun choice() = (channels.state.value!!.panel as ChannelPanel.Members).canNotify
        level(396)
        channels.details(channel, joined = true)
        advanceUntilIdle()
        channels.changeMembership(notify = false)
        channels.members(adding = true)
        advanceUntilIdle()
        assertFalse(choice())
        channels.changeMembership(maya, false)
        level(397)
        assertTrue(choice())
        channels.changeMembership(maya, false)
        advanceUntilIdle()
        channels.members()
        advanceUntilIdle()
        level(514)
        assertFalse(choice())
        level(515)
        assertTrue(choice())
        channels.members(); advanceUntilIdle()
        fun panel() = channels.state.value!!.panel as ChannelPanel.Members
        channels.reviewRemoval(panel(), maya)
        channels.unsubscribe(requireNotNull(panel().removal), true)
        advanceUntilIdle()
        assertEquals(listOf(false, true), writes)
    }

    @Test fun `reopening initial subscribers reuses live rows until the directory changes and checks again before creation`() = runTest {
        val source = Client()
        val maya = OrganizationUser(Person(2, "Maya"), UserRole.Member, true)
        var users = listOf(maya.copy(person = Person(3, "maya")), maya, maya.copy(person = source.me),
            maya.copy(person = Person(4, "Disabled"), active = false), maya.copy(person = Person(5, "Deleted"), deleted = true))
        var reads = 0
        val client = object : ChatClient by source {
            override suspend fun organizationUsers(): List<OrganizationUser> { reads++; return users }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val own = GroupPermission(setOf(1L), emptySet())
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel))),
            Change.ChannelCreation(ChannelCreationPolicy(own, own, null, null, false, false, 60, 1024))))
        advanceUntilIdle()
        val channels = store.channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        channels.browse(); advanceUntilIdle(); channels.startCreation(); advanceUntilIdle()
        channels.edit(NewChannel("Plans")); channels.pickSubscribers(); advanceUntilIdle()
        val directory = panel().directory
        assertEquals(listOf(2L, 3L), directory.keys.toList())
        channels.back(); channels.pickSubscribers()
        assertTrue(panel().picking); assertFalse(channels.state.value!!.busy); assertSame(directory, panel().directory)
        val choice = InitialSubscribers(others = listOf(directory.getValue(2)))
        channels.selectSubscribers(choice); channels.pickSubscribers(); advanceUntilIdle()
        assertEquals(1, reads); assertEquals(choice, panel().input.subscribers)
        users = listOf(maya)
        source.updates.emit(setOf(Change.People)); advanceUntilIdle()
        assertEquals(2, reads); assertEquals(setOf(2L), panel().directory.keys)
        channels.selectSubscribers(choice); users = emptyList(); channels.create(); advanceUntilIdle()
        assertEquals(3, reads); assertEquals(0, source.creations); assertEquals("Plans", panel().input.name)
        sync.cancel(); runCurrent()
    }

    @Test fun `channel creation checks subscribers again and never opens a channel created for others`() = runTest {
        val client = Client()
        val maya = Person(2, "Maya")
        client.directory = listOf(client.me, maya, Person(3, "Sam"))
        val store = WorkspaceStore(client, this)
        val channels = store.channels
        val own = GroupPermission(setOf(1L), emptySet())
        channels.apply(setOf(Change.ChannelCreation(ChannelCreationPolicy(own, own, null, null, false, false, 60, 1024))))
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        channels.browse()
        advanceUntilIdle()
        channels.startCreation()
        advanceUntilIdle()
        channels.edit(NewChannel("Plans", access = ChannelAccess.Private))
        channels.pickSubscribers()
        advanceUntilIdle()
        assertEquals(setOf(2L, 3L), panel().directory.keys)
        val user = panel().directory.getValue(2)
        channels.selectSubscribers(InitialSubscribers(false))
        channels.selectSubscribers(InitialSubscribers(false, listOf(user, user)))
        assertTrue(panel().picking)
        channels.back()
        assertEquals(InitialSubscribers(), panel().input.subscribers)
        channels.pickSubscribers()
        advanceUntilIdle()
        val selected = InitialSubscribers(false, listOf(user))
        assertFalse(selected.valid(panel().directory, setOf(2)))
        channels.selectSubscribers(selected)
        assertTrue(panel().input.review)
        client.directory = listOf(client.me, maya.copy(name = "Changed"))
        channels.create()
        advanceUntilIdle()
        assertEquals(0, client.creations)
        assertFalse(selected.valid(panel().directory, emptySet()))
        assertEquals("Plans", panel().input.name)
        channels.pickSubscribers()
        advanceUntilIdle()
        channels.selectSubscribers(InitialSubscribers(false, listOf(panel().directory.getValue(2))))
        val before = store.state.value
        channels.create()
        channels.create()
        advanceUntilIdle()
        assertEquals(1, client.creations)
        assertEquals(ChannelPanel.Created(Channel(30, "Plans", true)), channels.state.value?.panel)
        assertEquals(before, store.state.value)
    }

    @Test fun `initial subscribers combine reviewed subsets from a private channel and nested group without joining`() = runTest {
        val base = Client()
        base.directory = (1L..8L).map { Person(it, "User $it") }
        val origin = channel.copy(private = true)
        val team = UserGroup(11, "Team", "", setOf(1, 2, 4), setOf(12, 13))
        val child = UserGroup(12, "Child", "", setOf(2, 3, 5, 6, 9), emptySet())
        base.groups = listOf(team, child, UserGroup(13, "Old", "", setOf(7), emptySet(), inactive = true))
        val writes = mutableListOf<NewChannel>()
        val client = object : ChatClient by base {
            override suspend fun discover() = listOf(ChannelInfo(origin))
            override suspend fun channelInfo(id: Long) = ChannelInfo(origin)
            override suspend fun subscriberIds(id: Long) = setOf(1L, 2L, 4L, 5L, 8L)
            override suspend fun createChannel(input: NewChannel) = base.createChannel(input.also { writes += it })
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val own = GroupPermission(setOf(1), emptySet())
        base.updates.emit(setOf(Change.Registered, Change.UserPolicy(530), Change.MutedUsers(setOf(5)),
            Change.ChannelCreation(ChannelCreationPolicy(null, own, null, null, false, false, 60, 1024))))
        advanceUntilIdle()
        val channels = store.channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        fun draft() = requireNotNull(panel().subscriberDraft)
        fun picker() = requireNotNull(channels.picker.state.value)
        channels.browse(); advanceUntilIdle(); channels.startCreation(); advanceUntilIdle()
        val input = NewChannel("Plans", "Notes", ChannelAccess.Private)
        channels.edit(input); channels.pickSubscribers(); advanceUntilIdle()
        channels.editSubscribers(InitialSubscribers(false, listOf(panel().directory.getValue(4))))
        channels.browseInitialSubscribers(false); advanceUntilIdle()
        channels.picker.choose(picker().sources.single()); advanceUntilIdle()
        assertEquals(listOf(2L, 8L), picker().people.map { it.id })
        val previous = picker()
        channels.includeInitialSubscribers(previous, setOf(2, 5)); assertTrue(draft().copied.isEmpty())
        channels.includeInitialSubscribers(previous, setOf(2)); assertNull(channels.picker.state.value)
        channels.browseInitialSubscribers(true); advanceUntilIdle()
        channels.picker.choose(picker().sources.single { it.name == "Team" }); advanceUntilIdle()
        channels.includeInitialSubscribers(previous, setOf(8))
        assertEquals(listOf(3L, 6L), picker().people.map { it.id })
        channels.includeInitialSubscribers(picker(), setOf(3))
        assertEquals(input, panel().input)
        assertEquals(listOf(4L, 2L, 3L), draft().selection.ids(1))
        channels.selectSubscribers(draft().selection)
        assertEquals(mapOf(2L to MemberSource.Subscribers(origin), 3L to MemberSource.Group(11, "Team")), panel().copied)
        val before = panel()
        channels.pickSubscribers(); advanceUntilIdle()
        channels.editSubscribers(InitialSubscribers()); assertTrue(draft().copied.isEmpty())
        channels.back(); assertEquals(before, panel())
        assertTrue(panel().input.review)
        val stale = channels.state.value!!
        channels.edit(panel().input.copy(sharedHistory = true))
        channels.create(stale); channels.create(); advanceUntilIdle(); assertTrue(writes.isEmpty())
        base.groups = listOf(team, child.copy(members = setOf(3, 8)))
        val review = channels.state.value!!
        channels.create(review); channels.create(review); advanceUntilIdle()
        assertEquals(listOf(4L, 2L, 3L), writes.single().subscribers.ids(1))
        assertTrue(writes.single().private && writes.single().sharedHistory)
        assertEquals(ChannelPanel.Created(Channel(30, "Plans", true)), channels.state.value!!.panel)
        assertFalse(30L in store.state.value.subscriptions)
        sync.cancelAndJoin()
    }

    @Test fun `creation rechecks copied identities and access and never replays an uncertain request`() = runTest {
        val base = Client()
        val maya = Person(2, "Maya")
        base.directory = listOf(maya, Person(3, "Sam"))
        val team = UserGroup(11, "Team", "", setOf(3), emptySet())
        base.groups = listOf(team)
        val origin = channel.copy(private = true)
        var current = origin
        var members = setOf(1L, 2L)
        var role = UserRole.Member
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun discover() = listOf(ChannelInfo(origin))
            override suspend fun channelInfo(id: Long) = ChannelInfo(current)
            override suspend fun subscriberIds(id: Long) = members
            override suspend fun currentRole() = role
            override suspend fun createChannel(input: NewChannel): Channel {
                writes++
                throw ChatFailure(Problem.Network)
            }
        }
        val channels = WorkspaceStore(client, this).channels
        val own = GroupPermission(setOf(1), emptySet())
        channels.apply(setOf(Change.ChannelCreation(ChannelCreationPolicy(own, own, null, null, false, false, 60, 1024))))
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        fun picker() = channels.picker.state.value!!
        channels.browse(); advanceUntilIdle(); channels.startCreation(); advanceUntilIdle()
        channels.edit(NewChannel("Plans")); channels.pickSubscribers(); advanceUntilIdle()
        for (groups in listOf(false, true)) {
            channels.browseInitialSubscribers(groups); advanceUntilIdle()
            channels.picker.choose(picker().sources.single()); advanceUntilIdle()
            channels.includeInitialSubscribers(picker(), setOf(picker().people.single().id))
        }
        channels.selectSubscribers(panel().subscriberDraft!!.selection)
        val reviewed = panel().input
        fun reject(change: () -> Unit) {
            val review = channels.state.value!!
            change(); channels.create(review); advanceUntilIdle()
            assertEquals(0, writes); assertEquals(reviewed, panel().input)
        }
        reject { current = origin.copy(private = false) }; current = origin
        reject { members = setOf(2) }; assertEquals(Problem.Forbidden, channels.state.value!!.problem)
        reject { members = setOf(1) }; members = setOf(1, 2)
        reject { base.groups = listOf(team.copy(members = setOf(2))) }
        reject { base.groups = listOf(team.copy(inactive = true)) }; base.groups = listOf(team)
        reject { base.directory = listOf(maya.copy(name = "Changed"), Person(3, "Sam")) }
        base.directory = listOf(maya, Person(3, "Sam"))
        channels.loadChoices(); advanceUntilIdle()
        reject { role = UserRole.Guest }; role = UserRole.Member
        channels.loadChoices(); advanceUntilIdle()
        val sent = channels.state.value!!
        channels.create(sent); advanceUntilIdle(); assertEquals(Problem.Network, channels.state.value!!.problem)
        channels.create(sent); channels.loadChoices(); advanceUntilIdle(); channels.create(sent); advanceUntilIdle()
        assertEquals(1, writes); assertEquals(reviewed, panel().input)
        members = setOf(1)
        channels.create(channels.state.value!!); advanceUntilIdle()
        assertEquals(1, writes); assertEquals(Problem.DirectoryChanged, channels.state.value!!.problem)
    }

    @Test fun `back and live changes cancel initial subscriber lookups before creation`() = runTest {
        val base = Client()
        base.directory = listOf(Person(2, "Maya"))
        val client = object : ChatClient by base {
            override suspend fun subscriberIds(id: Long): Set<Long> { delay(100); return setOf(1, 2) }
        }
        val channels = WorkspaceStore(client, this).channels
        val own = GroupPermission(setOf(1), emptySet())
        channels.apply(setOf(Change.ChannelCreation(ChannelCreationPolicy(own, own, null, null, false, false, 60, 1024))))
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        fun picker() = channels.picker.state.value!!
        channels.browse(); advanceUntilIdle(); channels.startCreation(); advanceUntilIdle()
        channels.edit(NewChannel("Plans")); channels.pickSubscribers(); advanceUntilIdle()
        channels.browseInitialSubscribers(false); advanceUntilIdle()
        val source = MemberSource.Subscribers(channel)
        channels.picker.choose(source); runCurrent(); channels.back(); advanceUntilIdle()
        assertNull(picker().source); assertTrue(picker().people.isEmpty())
        channels.picker.choose(source); advanceUntilIdle()
        val stale = picker()
        channels.apply(setOf(Change.Channels)); channels.includeInitialSubscribers(stale, setOf(2))
        assertTrue(panel().subscriberDraft!!.copied.isEmpty())
        channels.browseInitialSubscribers(false); advanceUntilIdle()
        channels.picker.choose(source); advanceUntilIdle(); channels.includeInitialSubscribers(picker(), setOf(2))
        channels.selectSubscribers(panel().subscriberDraft!!.selection)
        channels.create(channels.state.value!!); runCurrent(); channels.apply(setOf(Change.Channels)); advanceUntilIdle()
        assertEquals(Problem.DirectoryChanged, channels.state.value!!.problem)
        channels.create(channels.state.value!!); runCurrent(); channels.back(); advanceUntilIdle()
        assertTrue(channels.state.value!!.panel is ChannelPanel.Browse)
        assertEquals(0, base.creations)
    }

    @Test fun `creation clears consent when the announcement destination changes and retains channel edits`() = runTest {
        val channels = WorkspaceStore(Client(), this).channels
        val own = GroupPermission(setOf(1), emptySet())
        val policy = ChannelCreationPolicy(own, own, null, null, false, false, 60, 1024)
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        fun change(id: Long?) {
            channels.apply(setOf(Change.ChannelCreation(policy.copy(announcementChannel = id))))
            advanceUntilIdle()
        }
        change(10); channels.browse(); advanceUntilIdle(); channels.startCreation(); advanceUntilIdle()
        val input = NewChannel("Weekly", "Plans", announce = true)
        channels.edit(input)
        assertTrue(panel().choices!!.valid(input))
        assertFalse(panel().choices!!.valid(input.copy(access = ChannelAccess.Private)))
        change(20)
        assertTrue(panel().announcementChanged)
        assertEquals(input.copy(announce = false), panel().input)
        channels.edit(input)
        assertFalse(panel().announcementChanged)
        change(null)
        assertEquals(input.copy(announce = false), panel().input)
        assertFalse(panel().choices!!.valid(input))
        change(10)
        assertFalse(panel().input.announce)
    }

    @Test fun `channel creation enforces current group access, role, audience and Unicode limits without losing edits`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        val group = GroupPermission(emptySet(), setOf(10L))
        val rules = ChannelCreationPolicy(group, group, group, null, true, true, 4, 3, announcementChannel = 10)
        client.groups = listOf(UserGroup(10, "Team", "", emptySet(), setOf(11)), UserGroup(11, "Child", "", setOf(1), emptySet()))
        client.admin = true
        fun panel() = store.channels.state.value!!.panel as ChannelPanel.Create
        suspend fun update(change: Change) { client.updates.emit(setOf(change)); advanceUntilIdle() }
        store.channels.browse()
        advanceUntilIdle()
        store.channels.startCreation()
        assertNull(panel().choices)
        update(Change.ChannelCreation(rules))
        val original = NewChannel("abc🎨", "abc", ChannelAccess.Web, announce = true, defaultChannel = true, topics = TopicPolicy.GeneralOnly)
        val choices = panel().choices!!
        assertTrue(choices.valid(original))
        assertFalse(choices.valid(original.copy(name = "abc🎨x")))
        assertFalse(choices.valid(original.copy(description = "abc🎨")))
        assertFalse(choices.valid(original.copy(access = ChannelAccess.Private)))
        val private = original.withAccess(ChannelAccess.Private)
        assertFalse(private.announce || private.defaultChannel)
        store.channels.edit(original)
        update(Change.ChannelCreation(rules.copy(spectators = false)))
        assertEquals(original, panel().input)
        assertFalse(ChannelAccess.Web in panel().choices!!.access)
        store.channels.create()
        client.admin = false
        update(Change.People)
        assertFalse(panel().choices!!.defaults || panel().choices!!.topics)
        store.channels.edit(private)
        store.channels.create()
        assertEquals(0, client.creations)
        update(Change.ChannelCreation(rules.copy(topics = group)))
        assertTrue(panel().choices!!.valid(private))
        val groups = client.groups
        client.groups = emptyList()
        update(Change.Groups)
        assertTrue(panel().choices!!.access.isEmpty())
        store.channels.create()
        assertEquals(0, client.creations)
        client.groups = groups
        update(Change.Groups)
        store.channels.create()
        advanceUntilIdle()
        assertEquals(1, client.creations)
        assertEquals(Screen.Thread(Conversation.Thread(Channel(30, "abc🎨", true), "")), store.state.value.screen)
        assertEquals(TopicPolicy.GeneralOnly, store.state.value.subscriptions[30]?.topics)
        sync.cancel()
    }

    @Test fun `composer linkifiers are replaced on events and cleared on reconnect without changing drafts`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        val rules = listOf(Linkifier(7, LinkRule("issue", "https://example.org", "issue", "issue")))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("https://example.org"))
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Linkifiers(rules)))
        advanceUntilIdle()
        assertEquals(rules, store.composer.linkifiers.value)
        client.updates.emit(setOf(Change.Linkifiers(emptyList())))
        advanceUntilIdle()
        assertTrue(store.composer.linkifiers.value.isEmpty())
        client.updates.emit(setOf(Change.Linkifiers(rules)))
        client.updates.emit(setOf(Change.Registered))
        advanceUntilIdle()
        assertTrue(store.composer.linkifiers.value.isEmpty())
        assertEquals("https://example.org", store.state.value.draft)
        sync.cancelAndJoin()
    }

    @Test fun `linkifiers validate named captures, URL expressions, optional matches and reverse examples`() {
        val rule = LinkRule("#(?P<id>[0-9]+)(?:-(?P<tag>[a-z]+))?", "https://example.org/{id}{?tag}",
            "#123", "#{id}{tag}", listOf("https://example.org{?id,tag}"))
        assertNull(rule.validate())
        assertNull(rule.copy(example = "#123-abc", reverse = "#{id}-{tag}").validate())
        assertNull(LinkRule("constant", "https://example.org").validate())
        assertEquals(RuleIssue.Pattern, rule.copy(pattern = "(").validate())
        assertEquals(RuleIssue.Urls, rule.copy(alternatives = listOf(rule.url)).validate())
        assertEquals(RuleIssue.Urls, rule.copy(url = "https://example.org/{other}").validate())
        assertEquals(RuleIssue.Example, rule.copy(example = "none").validate())
        assertEquals(RuleIssue.Example, rule.copy(example = "").validate())
        assertEquals(RuleIssue.Reverse, rule.copy(reverse = "{id}").validate())
        assertEquals(RuleIssue.Reverse, rule.copy(reverse = "#{missing}").validate())
        assertTrue(rule.supports(478))
        assertFalse(rule.supports(477))
        assertTrue(rule.copy(alternatives = emptyList()).supports(471))
        assertFalse(rule.copy(alternatives = emptyList()).supports(470))
    }

    @Test fun `linkifier reviews revalidate the whole order and actor and reconcile a dropped creation response`() = runBlocking {
        val first = Linkifier(8, LinkRule("one", "https://one.example.org"))
        val second = Linkifier(2, LinkRule("two", "https://two.example.org"))
        var rows = listOf(first, second)
        var role = UserRole.Administrator
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun linkifiers() = rows
            override suspend fun changeLinkifiers(change: LinkifierChange, level: Int): Long? {
                writes++
                rows = rows + Linkifier(10, (change as LinkifierChange.Write).rule)
                throw ChatFailure(Problem.Network)
            }
        }
        val store = Linkifiers(client, this)
        suspend fun ready() = withTimeout(3_000) { store.state.first { it?.busy == false }!! }
        store.open(201)
        ready()
        store.reorder()
        assertNull(ready().order)
        store.close()
        store.open(525)
        ready()
        store.reorder()
        store.move(second, -1)
        store.review()
        assertEquals(LinkifierChange.Order(listOf(2L, 8L)), ready().review)
        rows = rows.reversed()
        store.save()
        assertTrue(ready().changed)
        assertEquals(0, writes)
        store.begin()
        store.edit(first.rule)
        store.review()
        assertEquals(RuleIssue.Duplicate, ready().issue)
        val draft = LinkRule("three", "https://three.example.org")
        store.edit(draft)
        store.review()
        assertNotNull(ready().review)
        store.back()
        assertEquals(draft, ready().edit!!.rule)
        store.review()
        ready()
        store.save()
        store.save()
        assertEquals(draft, ready().items.last().rule)
        assertNull(ready().problem)
        store.begin(first)
        store.edit(draft.copy(pattern = "four"))
        rows = rows - second
        store.apply(setOf(Change.Linkifiers(rows)))
        assertEquals("four", ready().edit!!.rule.pattern)
        store.back()
        store.remove(first)
        role = UserRole.Member
        store.save()
        assertFalse(ready().admin)
        store.begin()
        assertTrue(ready().browsing)
        assertEquals(1, writes)
    }

    @Test fun `welcome edits merge independent changes, reject stale reviews and verify an interrupted save`() = runTest {
        var welcome = WelcomeSettings(true, "")
        var role = UserRole.Administrator
        var tests = 0
        val writes = mutableListOf<WelcomeSettings>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, true), welcome)
            override suspend fun sendWelcomeTest(text: String): Long {
                delay(10)
                tests++
                return 87L
            }
            override suspend fun welcomeTestBody(id: Long): MessageBody {
                assertEquals(87L, id)
                return MessageBody("<p>Welcome!</p>")
            }
            override suspend fun setWelcome(changes: WelcomeSettings) {
                writes.add(changes)
                welcome = welcome.copy(message = changes.message)
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        val store = settings.onboarding
        fun panel() = requireNotNull(store.state.value)
        settings.open()
        advanceUntilIdle()
        assertFalse(settings.state.value!!.canChangeRetention)
        settings.editWelcome()
        store.edit(custom = true, text = "🌱".repeat(8000))
        assertTrue(panel().validText)
        store.edit(text = panel().text + "x")
        assertFalse(panel().ready)
        store.edit(text = "Welcome!")
        store.sendTest()
        store.sendTest()
        advanceUntilIdle()
        store.viewTest()
        advanceUntilIdle()
        assertEquals(1, tests)
        assertEquals("Welcome!", panel().preview!!.preview)
        store.back()
        assertEquals("Welcome!", panel().text)
        assertFalse(panel().toString().contains("Welcome!"))
        assertEquals("", welcome.message)
        welcome = welcome.copy(emails = false)
        settings.apply(setOf(Change.Onboarding))
        advanceUntilIdle()
        assertEquals(false, panel().emails)
        assertEquals(WelcomeSettings(message = "Welcome!"), panel().changes)
        store.review()
        welcome = welcome.copy(message = "Another admin")
        store.save()
        advanceUntilIdle()
        assertNotNull(panel().conflict)
        assertEquals("Welcome!", panel().text)
        assertTrue(writes.isEmpty())
        store.reload()
        assertEquals("Another admin", panel().text)
        store.edit(custom = false)
        store.review()
        store.save()
        advanceUntilIdle()
        assertNull(store.state.value)
        assertEquals(listOf(WelcomeSettings(message = "")), writes)
        assertEquals(welcome, settings.state.value!!.welcome)
        settings.editWelcome()
        store.edit(custom = true, text = "Leaving")
        store.sendTest()
        runCurrent()
        settings.close()
        advanceUntilIdle()
        assertNull(settings.state.value)
        assertNull(store.state.value)
        settings.open()
        advanceUntilIdle()
        settings.editWelcome()
        store.edit(custom = true, text = "Testing")
        role = UserRole.Member
        store.sendTest()
        advanceUntilIdle()
        assertEquals(1, tests)
        assertNull(store.state.value)
        assertNull(settings.state.value!!.welcome)
    }

    @Test fun `language search accepts names and codes and preserves a server specific current language`() {
        val spanish = Setting.Language("es").choice(java.util.Locale.FRENCH)
        assertTrue(spanish.matches("espanol"))
        assertTrue(spanish.matches("Spanish"))
        assertTrue(spanish.matches("espagnol"))
        assertTrue(Setting.Language("zh-hans").choice(java.util.Locale.ENGLISH).matches("ZH-Hans"))
        assertNull(zulipLanguage("en\n"))
        val current = Setting.Language("eo")
        val preferences = PreferenceState(mapOf(Preference.Language to current), featureLevel = 526)
        assertEquals(current, preferences.language)
        assertTrue(preferences.accepts(Preference.Language, spanish.value))
        assertFalse(preferences.accepts(Preference.Language, Setting.Language("not-a-language")))
        assertNull(preferences.newUserSettings().language)
    }

    @Test fun `profile review expires on public text changes and reconciles a lost reply without overwriting another admin`() = runTest {
        var role = UserRole.Administrator
        var profile = OrganizationProfile("Office", "Old description")
        var offline = false
        val edits = mutableListOf<OrganizationProfile>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults(): OrganizationDefaults {
                if (offline) throw ChatFailure(Problem.Network)
                return OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false), level = 525, profile = profile)
            }
            override suspend fun setOrganizationProfile(before: OrganizationProfile, next: OrganizationProfile) {
                assertEquals(profile, before)
                edits += next
                profile = next
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val first = panel()
        val proposed = profile.copy(description = "")
        profile = profile.copy(name = "Renamed")
        settings.changeProfile(first, proposed); advanceUntilIdle()
        assertTrue(panel().changed)
        assertTrue(edits.isEmpty())
        val stale = panel()
        offline = true
        settings.apply(setOf(Change.OrganizationProfileChanged)); advanceUntilIdle()
        assertEquals(Problem.Network, panel().problem)
        assertEquals(profile, panel().profile)
        settings.changeProfile(panel(), proposed); advanceUntilIdle()
        assertTrue(edits.isEmpty())
        offline = false
        settings.open(); advanceUntilIdle()
        settings.changeProfile(stale, proposed); advanceUntilIdle()
        val merged = profile.applyEdits(requireNotNull(first.profile), proposed)
        settings.changeProfile(panel(), merged); advanceUntilIdle()
        assertEquals(listOf(OrganizationProfile("Renamed", "")), edits)
        assertNull(panel().failed)
        role = UserRole.Member
        settings.changeProfile(panel(), proposed); advanceUntilIdle()
        assertNull(panel().profile)
        assertEquals(1, edits.size)
    }

    @Test fun `announcement reviews reject stale audiences and roles and reconcile a lost write response`() = runTest {
        val kind = Announcement.Users
        val web = NoticeChannel(Channel(80, "News"), true)
        val team = NoticeChannel(Channel(85, "alerts", true))
        var choices = listOf(web, team)
        var admin = false
        var level = 525
        var policy = AutomatedNotices(mapOf(kind to 99L, Announcement.Updates to null), true)
        var reads = 0
        val writes = mutableListOf<NoticeChannel?>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = if (admin) UserRole.Administrator else UserRole.Moderator
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = level, notices = policy)
            override suspend fun noticeChannels(level: Int): List<NoticeChannel> { reads++; return choices }
            override suspend fun setAnnouncement(kind: Announcement, next: NoticeChannel?, level: Int) {
                writes += next
                policy = policy.copy(destinations = policy.destinations + (kind to next?.channel?.id))
                throw ChatFailure(Problem.Network)
            }
            override suspend fun setChannelEvents(enabled: Boolean, level: Int) { policy = policy.copy(events = enabled) }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle(); assertNull(panel().notices)
        admin = true; level = 241
        settings.open(); advanceUntilIdle()
        assertEquals(AutomatedNotices(mapOf(kind to 99L), null), panel().notices)
        settings.changeAnnouncement(panel(), kind, null); settings.changeChannelEvents(panel())
        assertFalse(panel().saving); assertEquals(0, reads)
        level = 525
        settings.openNotices(); advanceUntilIdle()
        val reviewed = panel()
        assertEquals(listOf(team, web), reviewed.notices?.channels)
        assertNull(reviewed.notices?.current(kind))
        assertEquals(99L, reviewed.notices?.destinations?.get(kind))
        settings.changeAnnouncement(reviewed, Announcement.Channels, web)
        settings.changeAnnouncement(reviewed, kind, web.copy(webPublic = false))
        assertFalse(panel().saving)
        choices = listOf(team, web.copy(webPublic = false))
        settings.changeAnnouncement(reviewed, kind, web); advanceUntilIdle()
        assertTrue(panel().changed); assertTrue(writes.isEmpty())
        settings.changeAnnouncement(reviewed, kind, team); assertFalse(panel().saving)
        settings.changeAnnouncement(panel(), kind, team); advanceUntilIdle()
        assertEquals(team, panel().notices?.current(kind)); assertNull(panel().failed)
        settings.changeAnnouncement(panel(), kind, null); advanceUntilIdle()
        assertTrue(panel().notices!!.destinations.containsKey(kind)); assertNull(panel().notices!!.destinations[kind])
        settings.changeChannelEvents(panel()); advanceUntilIdle(); assertEquals(false, panel().notices?.events)
        admin = false
        settings.changeAnnouncement(panel(), kind, team); advanceUntilIdle()
        assertNull(panel().notices); assertEquals(listOf(team, null), writes)
    }

    @Test fun `notice events invalidate suspended reviews and closing drops private metadata`() = runTest {
        val kind = Announcement.Channels
        val team = NoticeChannel(Channel(85, "Team", true))
        val first = CompletableDeferred<List<NoticeChannel>>()
        var reads = 0
        var choices = listOf(team)
        var destination: Long? = 10L
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = UserRole.Owner
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 525, notices = AutomatedNotices(mapOf(kind to destination), false))
            override suspend fun noticeChannels(level: Int) = if (++reads == 1) first.await() else choices
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle(); settings.openNotices(); runCurrent()
        destination = 85L
        settings.apply(setOf(Change.AutomatedNoticesChanged))
        first.complete(emptyList()); advanceUntilIdle()
        assertEquals(team, panel().notices?.current(kind))
        settings.closeNotices(); settings.apply(setOf(Change.Channels)); advanceUntilIdle()
        assertNull(panel().notices?.channels); assertEquals(2, reads)
        for (invalid in listOf(listOf(team, team), listOf(team.copy(webPublic = true)), listOf(NoticeChannel(Channel(0, ""))))) {
            choices = invalid
            settings.openNotices(); advanceUntilIdle(); assertEquals(Problem.Server, panel().problem)
            settings.open(); advanceUntilIdle()
        }
    }

    @Test fun `moderation loads private destinations only on demand and rechecks the reviewed policy and role`() = runTest {
        var role = UserRole.Moderator
        var serverLevel = 331
        var policy = Moderation(85L)
        val team = Channel(85, "Team", true)
        val other = Channel(40, "alerts", true)
        var available = listOf(team, other)
        var reads = 0
        val writes = mutableListOf<Channel?>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = serverLevel, moderation = policy)
            override suspend fun moderationChannels(level: Int): List<Channel> {
                reads++
                return available
            }
            override suspend fun setModerationChannel(channel: Channel?, level: Int) {
                assertEquals(serverLevel, level)
                writes += channel
                policy = Moderation(channel?.id)
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        assertNull(panel().moderation)
        role = UserRole.Administrator
        serverLevel = 330
        settings.open(); advanceUntilIdle()
        assertNull(panel().moderation)
        serverLevel = 331
        settings.open(); advanceUntilIdle()
        assertEquals(policy, panel().moderation)
        settings.changeModeration(panel(), null)
        assertEquals(0, reads)
        settings.openModeration(); advanceUntilIdle()
        val original = panel()
        assertEquals(listOf(other, team), original.moderation?.channels)
        assertEquals(team, original.moderation?.current)
        assertFalse(original.changed)
        for (invalid in listOf(team, other.copy(private = false), other.copy(name = "Unknown"), team.copy(id = 100))) {
            settings.changeModeration(original, invalid)
            assertFalse(panel().saving)
        }
        available = listOf(team)
        settings.changeModeration(original, other); advanceUntilIdle()
        assertTrue(panel().changed)
        settings.changeModeration(original, null)
        assertFalse(panel().saving)
        policy = Moderation(40L)
        settings.changeModeration(panel(), null); advanceUntilIdle()
        assertNull(panel().moderation?.current)
        assertEquals(40L, panel().moderation?.channelId)
        role = UserRole.Owner
        settings.changeModeration(panel(), null); advanceUntilIdle()
        assertTrue(writes.isEmpty())
        settings.changeModeration(panel(), null); advanceUntilIdle()
        assertNull(panel().failed)
        assertNull(panel().moderation!!.channelId)
        settings.changeModeration(panel(), team); advanceUntilIdle()
        assertEquals(team, panel().moderation?.current)
        role = UserRole.Member
        settings.changeModeration(panel(), null); advanceUntilIdle()
        assertNull(panel().moderation)
        assertEquals(listOf(null, team), writes)
    }

    @Test fun `moderation invalidates stale reviews when channels change during lookup and forgets the list on Back`() = runTest {
        val team = Channel(85, "Review", true)
        val first = CompletableDeferred<List<Channel>>()
        var reads = 0
        var policy = Moderation(null)
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = UserRole.Owner
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 525, moderation = policy)
            override suspend fun moderationChannels(level: Int) = if (++reads == 1) first.await() else listOf(team)
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        settings.openModeration(); runCurrent()
        settings.apply(setOf(Change.Channels))
        first.complete(listOf(team.copy(name = "Before"))); advanceUntilIdle()
        val original = panel()
        assertEquals(listOf(team), original.moderation?.channels)
        policy = Moderation(85)
        settings.apply(setOf(Change.Moderation(mapOf("spam" to "Spam")))); advanceUntilIdle()
        assertEquals(team, panel().moderation?.current)
        settings.changeModeration(original, team)
        assertFalse(panel().saving)
        settings.closeModeration()
        assertEquals(policy, panel().moderation)
        settings.apply(setOf(Change.Channels)); advanceUntilIdle()
        assertEquals(3, reads)
    }

    @Test fun `notification reviews cover one advertised field and distinguish legacy redaction from mandatory encryption`() {
        val before = NotificationPolicy(false, DayOfWeek.TUESDAY, true, false)
        assertNull(before.change(before))
        assertNull(before.change(before.copy(day = DayOfWeek.FRIDAY)))
        assertNull(before.change(before.copy(digests = true, day = DayOfWeek.FRIDAY)))
        assertNull(before.change(before.copy(emailContent = false, encryptedPush = true)))
        assertNull(before.copy(emailContent = null).change(before))
        assertNull(before.copy(digests = null).supported(530)?.day)
        assertNull(NotificationPolicy(null, DayOfWeek.SUNDAY, null, false).supported(408))
        assertNull(before.supported(408)?.encryptedPush)
        for (level in listOf(409, 499, 500, 501, 502, 503, 504, 530)) {
            assertEquals(before, before.supported(level))
            assertEquals(level in setOf(500, 501, 504, 530), NotificationPolicy.blocksLegacyPush(level))
        }
    }

    @Test fun `notification policy checks the reviewed role version and snapshot then confirms a lost response once`() = runTest {
        var role = UserRole.Administrator
        var serverLevel = 503
        var policy = NotificationPolicy(true, DayOfWeek.TUESDAY, true, false)
        val writes = mutableListOf<NotificationPolicy.Field>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = serverLevel, notifications = policy)
            override suspend fun setNotificationPolicy(before: NotificationPolicy, next: NotificationPolicy, level: Int) {
                assertEquals(policy, before)
                assertEquals(serverLevel, level)
                writes += requireNotNull(before.change(next))
                policy = next
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val original = panel()
        serverLevel = 504
        settings.changeNotifications(original, policy.copy(encryptedPush = true)); advanceUntilIdle()
        assertEquals(504, panel().level)
        settings.changeNotifications(original, policy.copy(digests = false)); advanceUntilIdle()
        val next = policy.copy(emailContent = false)
        policy = policy.copy(day = DayOfWeek.FRIDAY)
        settings.changeNotifications(panel(), next); advanceUntilIdle()
        assertTrue(panel().changed)
        role = UserRole.Owner
        settings.changeNotifications(panel(), policy.copy(digests = false)); advanceUntilIdle()
        assertTrue(writes.isEmpty())
        val reviewed = panel()
        settings.changeNotifications(reviewed, policy.copy(day = DayOfWeek.SUNDAY))
        settings.changeNotifications(reviewed, policy.copy(encryptedPush = true)); advanceUntilIdle()
        assertEquals(DayOfWeek.SUNDAY, panel().notifications?.day)
        assertNull(panel().failed)
        policy = policy.copy(digests = false)
        settings.apply(setOf(Change.UserDefaults)); advanceUntilIdle()
        assertEquals(policy, panel().notifications)
        settings.changeNotifications(panel(), policy.copy(day = DayOfWeek.MONDAY)); assertFalse(panel().saving)
        role = UserRole.Member
        settings.changeNotifications(panel(), policy.copy(encryptedPush = true)); advanceUntilIdle()
        assertNull(panel().notifications)
        assertEquals(listOf(NotificationPolicy.Field.Day), writes)
    }

    @Test fun `personal email choices survive live organization restrictions and cannot be changed while restricted`() = runTest {
        val preferences = Preferences(Client(), this)
        val options = NotificationOptions(emptyList(), push = true, digest = true, cloud = false)
        val choices = mapOf(Preference.EmailPreview to Setting.Toggle(true), Preference.Digest to Setting.Toggle(false))
        preferences.apply(Change.Preferences(choices, options, 530), replace = true)
        preferences.apply(Change.Preferences(emptyMap(), options.copy(emailContent = false, digest = false)), replace = false)
        for ((key, value) in choices) {
            assertFalse(preferences.state.value.available(key))
            preferences.set(key, Setting.Toggle(!value.enabled))
        }
        assertNull(preferences.state.value.saving)
        preferences.apply(Change.Preferences(emptyMap(), options), replace = false)
        assertEquals(choices, preferences.state.value.values)
        assertTrue(choices.keys.all(preferences.state.value::available))
    }

    @Test fun `organization image writes recheck the selected revision, plan limits and role and read back the current image`() = runTest {
        val kind = OrganizationImage.DarkLogo
        var image = ImageSetting(1)
        var role = UserRole.Owner
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 530, images = mapOf(kind to image))
            override suspend fun setOrganizationImage(kind: OrganizationImage, png: ByteArray?) {
                assertEquals(OrganizationImage.DarkLogo, kind)
                if (png != null) assertArrayEquals(byteArrayOf(1), png)
                writes++
                image = image.copy(uploadedUrl = if (png == null) null else "/uploaded?version=$writes")
                if (writes > 1) throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val before = panel()
        for (invalid in listOf(null, byteArrayOf(), ByteArray(1048577))) settings.changeImage(before, kind, invalid)
        assertFalse(panel().saving)
        image = ImageSetting(2, "/other")
        settings.changeImage(before, kind, byteArrayOf(1)); advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(0, writes)
        val bytes = byteArrayOf(1)
        settings.changeImage(panel(), kind, bytes)
        bytes[0] = 2
        settings.changeImage(panel(), kind, bytes)
        advanceUntilIdle()
        assertFalse(panel().changed)
        assertNull(panel().failed)
        assertEquals("/uploaded?version=1", panel().images.getValue(kind).uploadedUrl)
        settings.changeImage(panel(), kind, byteArrayOf(1)); advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(2, writes)
        settings.changeImage(panel(), kind, null); advanceUntilIdle()
        assertNull(panel().images.getValue(kind).uploadedUrl)
        assertFalse(panel().changed)
        role = UserRole.Member
        settings.changeImage(panel(), kind, byteArrayOf(1)); advanceUntilIdle()
        assertTrue(panel().images.isEmpty())
        assertEquals(3, writes)
    }

    @Test fun `default pictures require a current review and administrator access and reconcile without retrying`() = runTest {
        var role = UserRole.Administrator
        var serverLevel = 455
        var source = DefaultAvatar.Jdenticon
        val writes = mutableListOf<DefaultAvatar>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = serverLevel, defaultAvatar = source)
            override suspend fun setDefaultAvatar(value: DefaultAvatar, level: Int) {
                assertEquals(serverLevel, level)
                writes += value
                source = value
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        assertNull(panel().defaultAvatar)
        serverLevel = 456
        settings.apply(setOf(Change.UserDefaults)); advanceUntilIdle()
        val reviewed = panel()
        assertEquals(source, reviewed.defaultAvatar)
        settings.changeDefaultAvatar(reviewed, source)
        assertFalse(panel().saving)
        source = DefaultAvatar.Gravatar
        settings.changeDefaultAvatar(reviewed, source); advanceUntilIdle()
        assertEquals(source, panel().defaultAvatar)
        settings.changeDefaultAvatar(reviewed, DefaultAvatar.Gravatar); advanceUntilIdle()
        role = UserRole.Owner
        settings.changeDefaultAvatar(panel(), DefaultAvatar.Jdenticon); advanceUntilIdle()
        assertTrue(writes.isEmpty())
        settings.changeDefaultAvatar(panel(), DefaultAvatar.Jdenticon); advanceUntilIdle()
        assertEquals(DefaultAvatar.Jdenticon, panel().defaultAvatar)
        assertNull(panel().failed)
        role = UserRole.Member
        settings.changeDefaultAvatar(panel(), DefaultAvatar.Gravatar); advanceUntilIdle()
        assertNull(panel().defaultAvatar)
        assertEquals(listOf(DefaultAvatar.Jdenticon), writes)
    }

    @Test fun `identity changes recheck administrator role policies and level and reconcile a dropped response`() = runTest {
        var role = UserRole.Administrator
        var serverLevel = 245
        var rules = IdentityRule.entries.associateWith { IdentityPolicy.Off } + (IdentityRule.Picture to IdentityPolicy.ServerRequired)
        val writes = mutableListOf<Pair<IdentityRule, Boolean>>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = serverLevel, identity = rules)
            override suspend fun setIdentityRule(rule: IdentityRule, enabled: Boolean, level: Int) {
                assertEquals(serverLevel, level)
                writes += rule to enabled
                rules = rules + (rule to if (enabled) IdentityPolicy.On else IdentityPolicy.Off)
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val old = panel()
        assertNull(old.identity[IdentityRule.UniqueNames])
        settings.changeIdentity(old, IdentityRule.UniqueNames)
        settings.changeIdentity(old, IdentityRule.Picture)
        assertFalse(panel().saving)
        serverLevel = 246
        settings.changeIdentity(old, IdentityRule.Name); advanceUntilIdle()
        assertEquals(IdentityPolicy.Off, panel().identity[IdentityRule.UniqueNames])
        rules = rules + (IdentityRule.Name to IdentityPolicy.ServerRequired)
        settings.changeIdentity(panel(), IdentityRule.Email); advanceUntilIdle()
        assertTrue(panel().changed)
        assertTrue(writes.isEmpty())
        val reviewed = panel()
        settings.apply(setOf(Change.IdentityRules)); advanceUntilIdle()
        settings.changeIdentity(reviewed, IdentityRule.Email); advanceUntilIdle()
        assertTrue(writes.isEmpty())
        settings.changeIdentity(panel(), IdentityRule.UniqueNames); advanceUntilIdle()
        assertEquals(IdentityPolicy.On, panel().identity[IdentityRule.UniqueNames])
        assertNull(panel().failed)
        assertFalse(panel().changed)
        role = UserRole.Member
        settings.changeIdentity(panel(), IdentityRule.UniqueNames); advanceUntilIdle()
        assertTrue(panel().identity.isEmpty())
        assertEquals(listOf(IdentityRule.UniqueNames to true), writes)
    }

    @Test fun `listing consent requires a current administrator review and reconciles a lost response`() = runTest {
        var level = 128
        var role = UserRole.Owner
        var profile = OrganizationProfile("Office", "About", OrganizationType.Business, directoryConsent = false)
        val writes = mutableListOf<Boolean?>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = level, profile = profile)
            override suspend fun setOrganizationProfile(before: OrganizationProfile, next: OrganizationProfile) {
                assertEquals(profile, before)
                writes += next.directoryConsent
                profile = next
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        fun change(allowed: Boolean) {
            settings.changeProfile(panel(), requireNotNull(panel().profile).copy(directoryConsent = allowed))
            advanceUntilIdle()
        }
        settings.open(); advanceUntilIdle(); assertNull(panel().profile?.directoryConsent); change(true)
        level = 129; settings.open(); advanceUntilIdle()
        val old = panel()
        profile = profile.copy(name = "Second")
        change(true); assertTrue(panel().changed)
        settings.changeProfile(old, requireNotNull(old.profile).copy(directoryConsent = true)); advanceUntilIdle()
        role = UserRole.Administrator; change(true); assertTrue(panel().changed); assertTrue(writes.isEmpty())
        change(true); assertNull(panel().failed); assertEquals(true, panel().profile?.directoryConsent)
        assertEquals("Second", panel().profile?.name)
        change(false); assertNull(panel().failed); assertEquals(false, panel().profile?.directoryConsent)
        role = UserRole.Member; change(true); assertNull(panel().profile)
        assertEquals(listOf(true, false), writes)
    }

    @Test fun `organization type edits recheck the reviewed classification server level and administrator role`() = runTest {
        var level = 128
        var role = UserRole.Administrator
        var profile = OrganizationProfile("Office", "About", OrganizationType.Business)
        val edits = mutableListOf<OrganizationProfile>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = level, profile = profile)
            override suspend fun setOrganizationProfile(before: OrganizationProfile, next: OrganizationProfile) {
                assertEquals(profile, before)
                edits += next
                profile = next
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val next = profile.copy(type = OrganizationType.Research)
        profile = profile.copy(type = OrganizationType.Community)
        settings.changeProfile(panel(), next); advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(profile, panel().profile)
        assertTrue(edits.isEmpty())
        settings.changeProfile(panel(), next); advanceUntilIdle()
        assertEquals(next, panel().profile)
        level = 127
        settings.apply(setOf(Change.OrganizationProfileChanged)); advanceUntilIdle()
        assertEquals(next.copy(type = null), panel().profile)
        settings.changeProfile(panel(), next); advanceUntilIdle()
        level = 128
        settings.open(); advanceUntilIdle()
        role = UserRole.Member
        settings.changeProfile(panel(), next.copy(type = OrganizationType.Event)); advanceUntilIdle()
        assertNull(panel().profile)
        assertEquals(listOf(next), edits)
    }

    @Test fun `message settings recheck role and deadlines before changing access and reconcile a dropped reply`() = runTest {
        var role = UserRole.Owner
        var rules = MessageSettings(true, HistoryAccess.All, MessageLimit.entries.associateWith { null })
        val writes = mutableListOf<MessageSetting>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 525, messages = rules)
            override suspend fun setMessageSetting(before: MessageSettings, change: MessageSetting, level: Int) {
                assertEquals(rules, before)
                writes.add(change)
                rules = requireNotNull(before.applying(change, level))
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val initial = panel()
        val moves = MessageSetting.History(HistoryAccess.Moves)
        rules = rules.copy(seconds = rules.seconds + (MessageLimit.Edit to 120))
        settings.changeMessageSetting(initial, moves); advanceUntilIdle()
        assertTrue(panel().changed)
        val old = panel()
        settings.apply(setOf(Change.MessageRules(MessagePolicy(525)))); advanceUntilIdle()
        settings.changeMessageSetting(old, moves); advanceUntilIdle()
        role = UserRole.Moderator
        settings.changeMessageSetting(panel(), moves); advanceUntilIdle()
        assertNull(panel().messages)
        assertTrue(writes.isEmpty())
        role = UserRole.Administrator
        settings.apply(setOf(Change.AccountChanged)); advanceUntilIdle()
        settings.changeMessageSetting(panel(), moves); advanceUntilIdle()
        assertEquals(listOf(moves), writes)
        assertEquals(HistoryAccess.Moves, panel().messages?.history)
        assertNull(panel().failed)
    }

    @Test fun `organization previews recheck server capabilities and authority and reconcile one setting at a time`() = runTest {
        var role = UserRole.Administrator
        var previews = PreviewSettings(true, false, PreviewSize.Normal)
        val writes = mutableListOf<PreviewSettings>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 469, previews = previews)
            override suspend fun setPreviews(before: PreviewSettings, next: PreviewSettings, level: Int) {
                assertEquals(previews, before)
                writes.add(next)
                previews = next
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val original = panel()
        settings.changePreviews(original, previews.copy(images = false, websites = true))
        settings.changePreviews(original, previews.copy(size = null))
        val next = previews.copy(size = PreviewSize.Double)
        previews = previews.copy(images = null)
        settings.changePreviews(original, next); advanceUntilIdle()
        assertTrue(panel().changed)
        settings.changePreviews(panel(), previews.copy(images = true))
        val old = panel()
        settings.apply(setOf(Change.Previews(false, PreviewSize.Normal))); advanceUntilIdle()
        settings.changePreviews(old, previews.copy(websites = true)); advanceUntilIdle()
        role = UserRole.Member
        settings.changePreviews(panel(), previews.copy(websites = true)); advanceUntilIdle()
        assertNull(panel().previews)
        assertTrue(writes.isEmpty())
        role = UserRole.Owner
        settings.apply(setOf(Change.AccountChanged)); advanceUntilIdle()
        val larger = previews.copy(size = PreviewSize.Large)
        settings.changePreviews(panel(), larger); advanceUntilIdle()
        assertEquals(listOf(larger), writes)
        assertEquals(larger, panel().previews)
        assertNull(panel().failed)
    }

    @Test fun `live preview changes affect new optimistic image links without changing drafts or earlier messages`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Previews())); advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val text = "[Note](/user_uploads/1/a.jpg)\n[](https://media.tenor.com/a/hi.gif)"
        store.dispatch(Action.Edit(text))
        client.updates.emit(setOf(Change.Previews(false, PreviewSize.Double))); runCurrent()
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals(Change.Previews(false, PreviewSize.Double), store.state.value.previews)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertEquals(text, store.state.value.draft)
        assertEquals(PreviewSize.Double, store.state.value.previews.size)
        store.dispatch(Action.Send)
        val earlier = store.state.value.outgoing.last().preview
        assertTrue(earlier.html.contains("<a href=\"/user_uploads/1/a.jpg\">Note</a>"))
        assertFalse(earlier.html.contains("<img"))
        client.updates.emit(setOf(Change.Previews())); runCurrent()
        store.dispatch(Action.Edit(text)); store.dispatch(Action.Send)
        assertEquals(2, "<img".toRegex().findAll(store.state.value.outgoing.last().preview.html).count())
        assertFalse(earlier.html.contains("<img"))
        advanceUntilIdle(); sync.cancelAndJoin()
    }

    @Test fun `call reviews check the role, server addresses and choices again and recover a lost response`() = runTest {
        var role = UserRole.Administrator
        var level = 211
        var policy = CallPolicy(null, setOf(null, CallProvider.Jitsi, CallProvider.Zoom), "https://meet.example.org", null)
        val writes = mutableListOf<CallPolicy>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = level, calls = policy)
            override suspend fun setCallPolicy(before: CallPolicy, next: CallPolicy) {
                assertEquals(policy, before)
                writes.add(next)
                policy = next
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        assertNull(panel().calls)
        level = 530
        settings.apply(setOf(Change.CallSettingsChanged)); advanceUntilIdle()
        val first = panel()
        val change = policy.copy(provider = CallProvider.Jitsi)
        settings.changeCalls(first, policy.copy(provider = CallProvider.Webex))
        settings.changeCalls(first, change.copy(customJitsi = "http://meet.example.org"))
        policy = policy.copy(defaultJitsi = "https://new.example.org")
        settings.changeCalls(first, change); advanceUntilIdle()
        assertTrue(panel().changed)
        val before = policy
        policy = policy.copy(available = setOf(null, CallProvider.Jitsi))
        settings.changeCalls(panel(), before.copy(provider = CallProvider.Zoom)); advanceUntilIdle()
        assertTrue(panel().changed)
        role = UserRole.Member
        settings.changeCalls(panel(), policy.copy(provider = CallProvider.Jitsi)); advanceUntilIdle()
        assertNull(panel().calls)
        role = UserRole.Owner
        settings.apply(setOf(Change.AccountChanged)); advanceUntilIdle()
        settings.changeCalls(first, change); advanceUntilIdle()
        assertTrue(writes.isEmpty())
        val next = policy.copy(provider = CallProvider.Jitsi, customJitsi = "https://video.example.org/team")
        settings.changeCalls(panel(), next); advanceUntilIdle()
        assertEquals(listOf(next), writes)
        assertEquals(next, panel().calls)
        assertNull(panel().failed)
        assertFalse(panel().changed)
    }

    @Test fun `older organizations can change providers but only the server can set the Jitsi address`() = runTest {
        var current = CallPolicy(null, setOf(null, CallProvider.Jitsi, CallProvider.Zoom), "https://meet.example.org", null, canCustomize = false)
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = UserRole.Administrator
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 185, calls = current)
            override suspend fun setCallPolicy(before: CallPolicy, next: CallPolicy) {
                assertEquals(current, before)
                writes++
                current = next
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val jitsi = current.copy(provider = CallProvider.Jitsi)
        assertEquals(current, panel().calls)
        settings.changeCalls(panel(), jitsi.copy(customJitsi = "https://other.example.org"))
        settings.changeCalls(panel(), jitsi.copy(canCustomize = true))
        advanceUntilIdle(); assertEquals(0, writes)
        settings.changeCalls(panel(), jitsi); advanceUntilIdle()
        assertEquals(jitsi, panel().calls); assertEquals(1, writes)
        current = jitsi.copy(defaultJitsi = null)
        settings.changeCalls(panel(), jitsi.copy(provider = null)); advanceUntilIdle()
        assertTrue(panel().changed); assertEquals(1, writes)
        assertTrue(current.jitsiUnavailable)
        val off = current.copy(provider = null)
        assertTrue(current.allows(off)); assertFalse(off.allows(current))
    }

    @Test fun `call provider changes keep inactive overrides and require a usable Jitsi address`() {
        val policy = CallPolicy(null, setOf(null, CallProvider.Jitsi, CallProvider.Zoom), null, null)
        val jitsi = policy.copy(provider = CallProvider.Jitsi)
        assertFalse(policy.allows(jitsi))
        for (invalid in listOf("", "default", "http://meet.example.org", "https://user@meet.example.org",
            "https://meet.example.org#part", "https://meet.example.org:70000", "https://meet.example.org/" + "x".repeat(180))) {
            assertFalse(policy.allows(jitsi.copy(customJitsi = invalid)))
        }
        val valid = jitsi.copy(customJitsi = "https://meet.example.org:8443/team?lang=en")
        assertTrue(policy.allows(valid))
        assertFalse(valid.allows(valid))
        assertFalse(valid.allows(policy))
        assertTrue(valid.allows(valid.copy(provider = null)))
        assertFalse(valid.allows(valid.copy(provider = CallProvider.Zoom, customJitsi = null)))
        assertFalse(valid.allows(valid.copy(provider = CallProvider.Webex, available = valid.available + CallProvider.Webex)))
    }

    @Test fun `GIF rating reviews bind current options and administrator role and read back a lost reply`() = runTest {
        var role = UserRole.Administrator
        var policy = GifPolicy(GifRating.G, mapOf(GifRating.Disabled to 0, GifRating.G to 1, GifRating.PG to 2))
        val writes = mutableListOf<Int>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 530, gifs = policy)
            override suspend fun setGifRating(policy: GifPolicy, rating: GifRating, level: Int) {
                writes.add(policy.ids.getValue(rating))
                update(rating)
                throw ChatFailure(Problem.Network)
            }
            fun update(rating: GifRating) { policy = policy.copy(current = rating) }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open(); advanceUntilIdle()
        val initial = panel()
        settings.changeGifRating(initial, GifRating.R)
        policy = policy.copy(ids = policy.ids + (GifRating.PG to 9))
        settings.changeGifRating(initial, GifRating.PG); advanceUntilIdle()
        assertTrue(panel().changed)
        role = UserRole.Member
        settings.changeGifRating(panel(), GifRating.Disabled); advanceUntilIdle()
        assertNull(panel().gifs)
        role = UserRole.Owner
        settings.apply(setOf(Change.GifSettings)); advanceUntilIdle()
        settings.changeGifRating(initial, GifRating.Disabled); advanceUntilIdle()
        assertTrue(writes.isEmpty())
        settings.changeGifRating(panel(), GifRating.PG); advanceUntilIdle()
        assertEquals(listOf(9), writes)
        assertEquals(GifRating.PG, panel().gifs?.current)
        assertNull(panel().failed)
    }

    @Test fun `organization language requires a current admin review and reconciles a lost reply once`() = runTest {
        var role = UserRole.Administrator
        var language = Setting.Language("en")
        val german = Setting.Language("de")
        val writes = mutableListOf<Setting.Language>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 526, language = language)
            override suspend fun setOrganizationLanguage(value: Setting.Language) {
                writes.add(value)
                language = value
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open()
        advanceUntilIdle()
        val original = panel()
        language = Setting.Language("es")
        settings.changeLanguage(original, german)
        advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(language, panel().language)
        role = UserRole.Member
        settings.changeLanguage(panel(), german)
        advanceUntilIdle()
        assertNull(panel().language)
        role = UserRole.Owner
        settings.apply(setOf(Change.UserDefaults))
        advanceUntilIdle()
        settings.changeLanguage(original, german)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        settings.changeLanguage(panel(), german)
        advanceUntilIdle()
        assertEquals(listOf(german), writes)
        assertEquals(german, panel().language)
        assertNull(panel().failed)
    }

    @Test fun `profile field settings reject stale changes and reconcile a dropped creation response once`() = runTest {
        var role = UserRole.Administrator
        val existing = CustomField(8, FieldSpec(FieldKind.ShortText, "Team"))
        var fields = listOf(existing)
        val writes = mutableListOf<FieldChange>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false), level = 530)
            override suspend fun customFields() = fields
            override suspend fun changeCustomFields(change: FieldChange, level: Int): Long? {
                writes.add(change)
                fields = fields + CustomField(29, (change as FieldChange.Write).spec)
                throw ChatFailure(Problem.Network)
            }
        }
        val parent = OrganizationSettings(client, this) {}
        val settings = parent.fields
        fun panel() = requireNotNull(settings.state.value)
        fun schema() = requireNotNull(panel().schema)
        parent.open()
        advanceUntilIdle()
        parent.openFields()
        advanceUntilIdle()
        val original = schema()
        fields = listOf(existing.copy(spec = existing.spec.copy(required = true)))
        settings.save(original, FieldChange.Delete(existing))
        advanceUntilIdle()
        assertEquals(FieldNotice.Changed, panel().notice)
        val current = schema()
        parent.apply(setOf(Change.ProfileFields))
        advanceUntilIdle()
        val create = FieldChange.Write(null, FieldSpec(FieldKind.Date, "Start date"))
        settings.save(current, create)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        val review = schema()
        settings.save(review, create)
        settings.save(review, create)
        advanceUntilIdle()
        assertEquals(listOf(create), writes)
        assertEquals(FieldNotice.Saved, panel().notice)
        assertNull(panel().problem)
        role = UserRole.Member
        settings.save(schema(), FieldChange.Delete(fields.last()))
        advanceUntilIdle()
        assertNull(panel().schema)
        assertEquals(Problem.Forbidden, panel().problem)
        assertEquals(1, writes.size)
        parent.apply(setOf(Change.AccessDenied))
        assertNull(settings.state.value)
    }

    @Test fun `large permission directories sort duplicate names by id and refresh eligibility for each review`() = runTest {
        val base = Client()
        val rows = (10000L downTo 2L).map { OrganizationUser(Person(it, if (it % 2 == 0L) "Lee" else "lee"), UserRole.Member, true) }
        var role = UserRole.Owner
        val client = object : ChatClient by base {
            override suspend fun organizationUsers() = rows + OrganizationUser(me, role, true)
        }
        val options = PermissionOptions(false, false, false, true, emptySet(), "role:members")
        val first = client.permissionChoices(mapOf(1 to options), setOf(3L))
        assertEquals(UserRole.Owner, first.actor)
        assertEquals((1L..10000L).toList(), first.directory.people.map { it.id })
        assertEquals(listOf(1L, 2L, 4L), first.choices(1).people.take(3).map { it.id })
        role = UserRole.Member
        val second = client.permissionChoices(mapOf(1 to options), emptySet())
        assertEquals(UserRole.Member, second.actor)
        assertFalse(second.sameAudience(first, 1, GroupPermission(setOf(2L), emptySet())))
    }

    @Test fun `web access checks the reviewed channels role and creator group before one reconciled write`() = runTest {
        val base = Client()
        val rule = OrganizationRule.WebChannel
        val owners = UserGroup(10, "role:owners", "Owners", setOf(1), emptySet(), system = true)
        base.groups = listOf(owners)
        val grant = GroupPermission(emptySet(), setOf(owners.id))
        val options = PermissionOptions(true, false, false, true, emptySet(), owners.name)
        var role = UserRole.Administrator
        var access: WebAccess? = WebAccess(false, 1)
        var rows = listOf(WebPublicChannel(11, "Archive", true), WebPublicChannel(12, "Updates", false))
        var reads = 0
        val writes = mutableListOf<Boolean>()
        val client = object : ChatClient by base {
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, role, true))
            override suspend fun organizationDefaults() = base.organizationDefaults().copy(level = 530,
                permissions = OrganizationRules(mapOf(rule to grant), mapOf(rule to options), webAccess = access))
            override suspend fun webPublicChannels(): List<WebPublicChannel> { reads++; return rows }
            override suspend fun setWebAccess(enabled: Boolean) {
                writes += enabled
                if (enabled) access = WebAccess(true, 1)
                throw ChatFailure(Problem.Network)
            }
        }
        val editor = OrganizationPermissions(client, this) { emptySet() }
        fun panel() = requireNotNull(editor.state.value)
        fun grants() = requireNotNull(panel().grants)
        fun review() { editor.reviewWebAccess(); advanceUntilIdle() }
        fun save() { editor.saveWebAccess(panel()); advanceUntilIdle() }
        editor.open(); advanceUntilIdle(); save()
        assertTrue(writes.isEmpty()); assertEquals(0, reads); assertFalse(rule in grants().choices.editable)
        review(); assertEquals(rows.reversed(), grants().webChannels)
        val cancelled = panel()
        editor.cancelWebAccess(); editor.saveWebAccess(cancelled); advanceUntilIdle()
        assertNull(grants().webChannels); assertEquals(1, reads)
        review(); rows = rows.take(1); save()
        assertTrue(panel().changed); assertNull(grants().webChannels)
        review(); role = UserRole.Owner; save(); assertTrue(panel().changed)
        review(); base.groups = listOf(owners.copy(members = setOf(1, 2))); save(); assertTrue(panel().changed)
        review(); access = WebAccess(false, 3); save(); assertTrue(panel().changed); assertTrue(writes.isEmpty())
        review(); save(); assertTrue(panel().webSaved); assertNull(panel().problem)
        assertTrue(rule in grants().choices.editable); assertNull(grants().webChannels)
        review(); save(); assertEquals(Problem.Network, panel().problem)
        review(); role = UserRole.Member; save(); assertEquals(Problem.Forbidden, panel().problem)
        assertEquals(listOf(true, false), writes)
    }

    @Test fun `web access cancels stale lookups and never reviews ambiguous channel lists`() = runTest {
        val base = Client()
        val grant = GroupPermission(setOf(1), emptySet())
        val row = WebPublicChannel(10, "News", false)
        var rows = listOf(row, row)
        val first = CompletableDeferred<List<WebPublicChannel>>()
        var reads = 0
        val client = object : ChatClient by base {
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, UserRole.Owner, true))
            override suspend fun organizationDefaults() = base.organizationDefaults().copy(level = 530,
                permissions = OrganizationRules(mapOf(OrganizationRule.WebChannel to grant), emptyMap(), webAccess = WebAccess(true, 1)))
            override suspend fun webPublicChannels() = if (++reads == 1) first.await() else rows
        }
        val editor = OrganizationPermissions(client, this) { emptySet() }
        fun panel() = requireNotNull(editor.state.value)
        editor.open(); advanceUntilIdle(); editor.reviewWebAccess(); runCurrent()
        assertTrue(panel().loadingWeb); editor.cancelWebAccess(); first.complete(emptyList()); advanceUntilIdle()
        assertFalse(panel().busy); assertNull(panel().grants?.webChannels)
        editor.reviewWebAccess(); advanceUntilIdle(); assertEquals(Problem.Server, panel().problem)
        rows = emptyList(); editor.reviewWebAccess(); advanceUntilIdle(); assertTrue(panel().grants?.webChannels?.isEmpty() == true)
        val old = panel()
        editor.apply(setOf(Change.Channels)); advanceUntilIdle(); editor.saveWebAccess(old)
        assertNull(panel().grants?.webChannels); assertTrue(panel().changed)
        editor.reviewWebAccess(); editor.apply(setOf(Change.Disconnected)); advanceUntilIdle(); assertNull(editor.state.value)
    }

    @Test fun `guest setting reviews are independent and reject changed roles and policies`() = runTest {
        val source = Client()
        val setting = GuestSetting.DirectWarning
        val labels = GuestSetting.Indicator
        var role = UserRole.Administrator
        var flags = mapOf(setting to true, labels to true)
        val writes = mutableListOf<Pair<GuestSetting, Boolean>>()
        val client = object : ChatClient by source {
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, role, true))
            override suspend fun organizationDefaults() = source.organizationDefaults().copy(level = 530,
                permissions = OrganizationRules(emptyMap(), emptyMap(), guests = flags))
            override suspend fun setGuestSetting(setting: GuestSetting, enabled: Boolean) {
                writes += setting to enabled
                flags = flags + (setting to enabled)
                throw ChatFailure(Problem.Network)
            }
        }
        val editor = OrganizationPermissions(client, this) { emptySet() }
        fun panel() = requireNotNull(editor.state.value)
        editor.open(); advanceUntilIdle()
        val stale = panel()
        flags = flags + (labels to false)
        editor.toggleGuestSetting(stale, setting); advanceUntilIdle()
        assertTrue(panel().changed); assertTrue(writes.isEmpty())
        editor.toggleGuestSetting(stale, setting); assertFalse(panel().busy)
        editor.toggleGuestSetting(panel(), setting); advanceUntilIdle()
        assertEquals(setting, panel().guestSaved); assertEquals(mapOf(setting to false, labels to false), flags)
        role = UserRole.Member
        editor.toggleGuestSetting(panel(), labels); advanceUntilIdle()
        assertEquals(Problem.Forbidden, panel().problem); assertEquals(listOf(setting to false), writes)
    }

    @Test fun `waiting period requires an owner and an unchanged review and reconciles lost responses`() = runTest {
        val base = Client()
        val rule = OrganizationRule.PublicChannel
        val full = UserGroup(4, "role:fullmembers", "Full members", setOf(1), emptySet(), system = true)
        base.groups = listOf(full)
        val options = PermissionOptions(false, false, false, true, emptySet(), "role:members")
        var current = GroupPermission(setOf(1), emptySet())
        val restricted = GroupPermission(emptySet(), setOf(full.id))
        var role = UserRole.Administrator
        var days: Int? = 0
        val writes = mutableListOf<Int>()
        val client = object : ChatClient by base {
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, role, true))
            override suspend fun organizationDefaults() = base.organizationDefaults().copy(level = 530,
                permissions = OrganizationRules(mapOf(rule to current), mapOf(rule to options), waitingDays = days))
            override suspend fun setWaitingPeriod(days: Int) {
                writes += days
                if (days != 7) update(days)
                throw ChatFailure(Problem.Network)
            }
            private fun update(value: Int) { days = value }
        }
        val editor = OrganizationPermissions(client, this) { emptySet() }
        fun panel() = requireNotNull(editor.state.value)
        fun grants() = requireNotNull(panel().grants)
        editor.open(); advanceUntilIdle()
        assertNull(grants().waitingDays)
        editor.saveWaitingPeriod(panel(), 3); assertFalse(panel().busy)
        role = UserRole.Owner
        editor.refresh(); advanceUntilIdle()
        assertEquals(0, grants().waitingDays)
        assertFalse(grants().valid(rule, restricted))
        editor.saveWaitingPeriod(panel(), -1); editor.saveWaitingPeriod(panel(), 0); assertFalse(panel().busy)
        val stale = panel()
        days = 1
        editor.saveWaitingPeriod(stale, 3); advanceUntilIdle()
        assertTrue(panel().changed); assertEquals(1, grants().waitingDays)
        assertTrue(grants().valid(rule, restricted))
        editor.saveWaitingPeriod(stale, 3); assertFalse(panel().busy)
        role = UserRole.Administrator
        editor.saveWaitingPeriod(panel(), 3); advanceUntilIdle()
        assertTrue(panel().changed); assertNull(grants().waitingDays); assertTrue(writes.isEmpty())
        role = UserRole.Owner
        editor.refresh(); advanceUntilIdle()
        val reviewed = grants()
        editor.saveWaitingPeriod(panel(), 3); advanceUntilIdle()
        assertTrue(panel().waitingSaved); assertNull(panel().problem); assertEquals(3, grants().waitingDays)
        assertFalse(grants().matches(reviewed, rule, restricted))
        editor.saveWaitingPeriod(panel(), 7); advanceUntilIdle()
        assertEquals(Problem.Network, panel().problem); assertEquals(3, grants().waitingDays)
        current = restricted
        editor.saveWaitingPeriod(panel(), 0); advanceUntilIdle(); assertTrue(panel().changed)
        editor.saveWaitingPeriod(panel(), 0); advanceUntilIdle()
        assertEquals(listOf(3, 7, 0), writes)
        assertTrue(grants().choices.editable.getValue(rule).accepts(full))
        days = null
        editor.apply(setOf(Change.OrganizationPermissions)); advanceUntilIdle()
        assertNull(grants().waitingDays); assertFalse(panel().waitingSaved)
    }

    @Test fun `usage charts reuse data until refresh and discard it after a role change`() = runTest {
        var role = UserRole.Member
        val requests = mutableListOf<UsageChart>()
        var details = 0
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun usageHistory(chart: UsageChart): UsageHistory {
                requests.add(chart)
                val days = (1L..8L).map { day -> UsageDay(day, mapOf("human" to day, "bot" to 1L)) }
                return if (chart == UsageChart.People) UsageHistory(9 * 86400L, days.map {
                    UsageDay(it.date, mapOf("all_time" to it.date, "_1day" to 1L, "_15day" to 3L))
                }, null) else UsageHistory(9 * 86400L, days, days.map { UsageDay(it.date, mapOf("human" to 1L)) })
            }
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, role, true),
                OrganizationUser(Person(2, "Guest"), UserRole.Guest, true), OrganizationUser(Person(3, "Former"), UserRole.Guest, false))
            override suspend fun files(): UploadSnapshot { details++; return UploadSnapshot(emptyList(), 500) }
        }
        val settings = OrganizationSettings(client, this) {}
        val usage = settings.usage
        fun panel() = usage.state.value!!
        settings.open(); advanceUntilIdle()
        assertTrue(settings.state.value!!.canViewUsage)
        assertTrue(requests.isEmpty())
        settings.openUsage(); advanceUntilIdle()
        assertEquals(44L, panel().report!!.total)
        usage.filter(UsagePeriod.Week, true)
        assertEquals(7L, panel().report!!.total)
        usage.select(UsageChart.People); advanceUntilIdle()
        assertFalse(panel().personal)
        assertEquals(8L, panel().report!!.total)
        usage.select(UsageChart.Sent)
        assertEquals(42L, panel().report!!.total)
        assertEquals(2, requests.size)
        usage.select(UsageChart.Sent, true); advanceUntilIdle()
        assertEquals(3, requests.size)
        assertEquals(0, details)
        usage.loadDetails(); advanceUntilIdle()
        assertEquals(1, panel().guests); assertEquals(500L, panel().storage)
        usage.hideDetails(); assertFalse(panel().showingDetails)
        usage.loadDetails(); advanceUntilIdle(); assertEquals(1, details)
        usage.loadDetails(); advanceUntilIdle(); assertEquals(2, details)
        role = UserRole.Guest
        settings.apply(setOf(Change.AccountChanged)); assertNull(usage.state.value)
        advanceUntilIdle(); settings.openUsage(); advanceUntilIdle()
        assertFalse(settings.state.value!!.canViewUsage); assertEquals(3, requests.size)
    }

    @Test fun `usage failures retry explicitly and closing cancels outstanding chart work`() = runTest {
        var calls = 0
        val client = object : ChatClient by Client() {
            override suspend fun usageHistory(chart: UsageChart): UsageHistory {
                calls++
                if (calls == 1) throw ChatFailure(Problem.Network)
                delay(500)
                return UsageHistory(null, emptyList(), emptyList())
            }
        }
        val usage = UsageStatistics(client, this) { true }
        usage.open(); advanceUntilIdle()
        assertEquals(Problem.Network, usage.state.value!!.problem)
        usage.select(UsageChart.Sent, true); runCurrent()
        usage.close(); advanceUntilIdle()
        assertNull(usage.state.value)
        usage.open(); advanceUntilIdle()
        assertEquals(3, calls); assertTrue(usage.state.value!!.report!!.days.isEmpty())
    }

    @Test fun `organization permissions recheck nested audiences and reconcile a single lost response`() = runTest {
        val base = Client()
        val team = UserGroup(11, "Team", "", setOf(2), emptySet())
        val parent = UserGroup(12, "Mobile", "", emptySet(), setOf(11))
        base.groups = listOf(team, parent)
        val rule = OrganizationRule.PublicChannel
        val original = GroupPermission(setOf(1), emptySet())
        val value = GroupPermission(setOf(2), setOf(12))
        val options = PermissionOptions(false, false, false, true, emptySet(), "role:members")
        var current = original
        var role = UserRole.Owner
        var hidden = emptySet<Long>()
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun currentRole() = role
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, role, true),
                OrganizationUser(Person(2, "Theo"), UserRole.Member, true), OrganizationUser(Person(3, "Sam"), UserRole.Guest, true))
            override suspend fun organizationDefaults() = base.organizationDefaults().copy(level = 530,
                permissions = OrganizationRules(mapOf(rule to current), mapOf(rule to options)))
            override suspend fun setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission) {
                assertEquals(OrganizationRule.PublicChannel, rule)
                assertEquals(current, old)
                writes++
                current = value
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this, { hidden }) {}
        val editor = settings.permissions
        fun panel() = requireNotNull(editor.state.value)
        settings.open()
        advanceUntilIdle()
        settings.openPermissions()
        advanceUntilIdle()
        val initial = panel()
        assertFalse(initial.grants!!.valid(rule, GroupPermission(setOf(3), emptySet())))
        base.groups = listOf(team.copy(members = setOf(1, 2)), parent)
        editor.save(initial, rule, value)
        advanceUntilIdle()
        assertTrue(panel().changed)
        hidden = setOf(2L)
        editor.save(panel(), rule, value)
        advanceUntilIdle()
        assertFalse(panel().grants!!.valid(rule, value))
        hidden = emptySet()
        settings.apply(setOf(Change.MutedUsers(hidden)))
        advanceUntilIdle()
        val stale = panel()
        settings.apply(setOf(Change.OrganizationPermissions))
        advanceUntilIdle()
        editor.save(stale, rule, value)
        assertEquals(0, writes)
        val reviewed = panel()
        editor.save(reviewed, rule, value)
        editor.save(reviewed, rule, value)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(rule, panel().saved)
        assertNull(panel().problem)
        assertEquals(value, panel().grants!!.rules.values[rule])
        role = UserRole.Member
        editor.save(panel(), rule, original)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, panel().problem)
        assertNull(panel().grants)
        assertEquals(1, writes)
        settings.apply(setOf(Change.AccessDenied))
        assertNull(editor.state.value)
    }

    @Test fun `workplace members require current grants and nested membership even after lost responses`() = runTest {
        val source = Client()
        val maya = Person(2, "Maya")
        val sam = Person(4, "Sam")
        val owners = UserGroup(10, "role:owners", "", setOf(1), emptySet(), system = true)
        val team = UserGroup(11, "Team", "", setOf(2), emptySet())
        val office = UserGroup(12, "Office", "", setOf(2), setOf(11))
        source.groups = listOf(owners, team, office)
        val manage = GroupPermission(emptySet(), setOf(10))
        val rules = OrganizationRules(mapOf(OrganizationRule.ManageGroups to manage), emptyMap(),
            workplace = GroupPermission(emptySet(), setOf(12)))
        var role = UserRole.Owner
        var invalidated = 0
        val client = object : ChatClient by source {
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, role, true), OrganizationUser(maya, UserRole.Member, true),
                OrganizationUser(sam, UserRole.Member, true), OrganizationUser(Person(5, "Bot"), UserRole.Bot, true))
            override suspend fun organizationDefaults() = source.organizationDefaults().copy(level = 530, permissions = rules)
            override suspend fun saveGroup(edit: GroupEdit): Long {
                source.saveGroup(edit)
                throw ChatFailure(Problem.Network)
            }
        }
        val editor = OrganizationPermissions(client, this, { invalidated++ }) { setOf(1L) }
        fun panel() = editor.state.value!!
        fun membership() = panel().grants!!.workplace
        editor.open(); advanceUntilIdle()
        assertEquals(listOf(office, team), membership().groups)
        assertEquals(listOf(maya, sam), membership().people(team, ""))
        assertEquals(listOf(sam), membership().people(team, "SAM"))
        assertNull(membership().review(owners, maya)); assertNull(membership().review(team, source.me))
        val remove = membership().review(team, maya)!!
        assertTrue(remove.otherMembership); assertFalse(remove.add)
        source.groups = listOf(owners, team, office.copy(members = emptySet()))
        editor.saveWorkplaceMember(panel(), remove); advanceUntilIdle()
        assertTrue(panel().changed); assertEquals(0, source.groupWrites)
        val latest = membership().review(team, maya)!!
        assertFalse(latest.otherMembership)
        val reviewed = panel()
        editor.saveWorkplaceMember(reviewed, latest); editor.saveWorkplaceMember(reviewed, latest); advanceUntilIdle()
        assertTrue(panel().workplaceSaved); assertEquals(1, source.groupWrites); assertEquals(1, invalidated)
        val updated = membership().groups.single { it.id == team.id }
        val restore = membership().review(updated, maya)!!
        assertTrue(restore.add)
        role = UserRole.Administrator
        editor.saveWorkplaceMember(panel(), restore); advanceUntilIdle()
        assertTrue(panel().changed); assertEquals(1, source.groupWrites)
        assertNull(membership().review(updated, maya))
    }

    @Test fun `workplace groups honor separate add and remove grants and reject incomplete membership`() {
        val admin = Person(1, "Admin")
        val member = Person(2, "Member")
        val direct = GroupPermission(setOf(1), emptySet())
        val team = UserGroup(11, "Team", "", setOf(2), emptySet(), permissions = GroupPermissions(add = direct))
        fun workplace(group: UserGroup, level: Int = 477): WorkplaceMembership {
            val directory = GroupDirectory(mapOf(11L to group), listOf(admin, member))
            val rules = OrganizationRules(emptyMap(), emptyMap(), workplace = GroupPermission(setOf(1), setOf(11)))
            return OrganizationGrants(rules, PermissionChoices(directory, emptyMap(), emptySet(), emptySet(), 1, UserRole.Administrator), level).workplace
        }
        assertTrue(workplace(team).review(team, admin)!!.otherMembership)
        assertNull(workplace(team).review(team, member))
        val remove = team.copy(permissions = GroupPermissions(remove = direct))
        assertEquals(listOf(member), workplace(remove).people(remove, ""))
        assertFalse(workplace(remove).review(remove, member)!!.add)
        val partial = team.copy(subgroups = setOf(8))
        assertNull(workplace(partial).review(partial, admin))
        assertNull(workplace(team, 476).review(team, admin))
        assertTrue(workplace(team.copy(system = true)).groups.isEmpty())
        assertTrue(workplace(team.copy(inactive = true)).groups.isEmpty())
    }

    @Test fun `organization permission choices respect owner plan and workplace restrictions`() = runTest {
        val base = Client()
        base.groups = listOf(UserGroup(10, "role:owners", "", setOf(1), emptySet(), system = true),
            UserGroup(11, "Team", "", setOf(2), emptySet()))
        var actor = UserRole.Owner
        val owners = GroupPermission(emptySet(), setOf(10))
        val team = GroupPermission(emptySet(), setOf(11))
        val options = PermissionOptions(false, false, false, false, emptySet(), "role:owners")
        val rules = OrganizationRules(OrganizationRule.entries.associateWith { owners }, OrganizationRule.entries.associateWith { options },
            planLocked = setOf(OrganizationRule.Directory), workplace = team)
        var writes = 0
        var online = true
        val client = object : ChatClient by base {
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, actor, true))
            override suspend fun organizationDefaults(): OrganizationDefaults {
                if (!online) throw ChatFailure(Problem.Network)
                return base.organizationDefaults().copy(level = 530, permissions = rules)
            }
            override suspend fun setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission) {
                writes++
                online = false
                throw ChatFailure(Problem.Network)
            }
        }
        val editor = OrganizationPermissions(client, this) { emptySet() }
        editor.open()
        advanceUntilIdle()
        val reviewed = editor.state.value!!
        val initial = reviewed.grants!!
        assertFalse(initial.valid(OrganizationRule.Directory, team))
        assertFalse(initial.valid(OrganizationRule.ManageGroups, team))
        assertTrue(initial.valid(OrganizationRule.InviteLink, team))
        actor = UserRole.Administrator
        editor.save(reviewed, OrganizationRule.InviteLink, team)
        advanceUntilIdle()
        assertEquals(0, writes)
        val admin = editor.state.value!!.grants!!
        assertTrue(admin.valid(OrganizationRule.PrivateChannel, team))
        assertTrue(OrganizationRule.entries.filter { it.ownerOnly }.none { admin.valid(it, team) })
        editor.save(editor.state.value!!, OrganizationRule.PrivateChannel, team)
        advanceUntilIdle()
        assertTrue(editor.state.value!!.unconfirmed)
        assertNull(editor.state.value!!.grants)
        online = true
        editor.refresh()
        advanceUntilIdle()
        assertFalse(editor.state.value!!.unconfirmed)
        editor.close()
        editor.save(reviewed, OrganizationRule.PrivateChannel, team)
        advanceUntilIdle()
        assertEquals(1, writes)
    }

    @Test fun `sign in changes require a current owner review with a usable remaining provider`() = runTest {
        var role = UserRole.Owner
        val on = SignInMethod(true, true)
        val off = SignInMethod(false, true)
        val restricted = SignInMethod(false, false, "Unavailable")
        var methods = SignInMethods(mapOf("Email" to on, "GitHub" to off, "SAML" to restricted))
        val writes = mutableListOf<Map<String, Boolean>>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 530, signIn = methods)
            override suspend fun setSignInMethods(enabled: Map<String, Boolean>) {
                writes.add(enabled)
                methods = SignInMethods(methods.providers.mapValues { (key, method) -> method.copy(enabled = enabled.getValue(key)) })
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open()
        advanceUntilIdle()
        val original = panel()
        val github = setOf("GitHub")
        for (invalid in listOf(emptySet(), setOf("Email"), setOf("SAML"), setOf("github"))) {
            settings.changeSignInMethods(original, invalid)
            assertSame(original, panel())
        }
        methods = SignInMethods(methods.providers + ("SAML" to restricted.copy(enabled = true)))
        settings.changeSignInMethods(original, github)
        advanceUntilIdle()
        assertTrue(panel().changed)
        assertTrue(writes.isEmpty())
        role = UserRole.Administrator
        settings.changeSignInMethods(panel(), github)
        advanceUntilIdle()
        assertEquals(methods, panel().signIn)
        assertFalse(panel().owner)
        settings.changeSignInMethods(panel(), github)
        assertFalse(panel().saving)
        role = UserRole.Owner
        settings.apply(setOf(Change.SignInMethods))
        advanceUntilIdle()
        settings.changeSignInMethods(original, github)
        assertFalse(panel().saving)
        val reviewed = panel()
        settings.changeSignInMethods(reviewed, github)
        settings.changeSignInMethods(reviewed, github)
        advanceUntilIdle()
        assertEquals(listOf(mapOf("Email" to false, "GitHub" to true, "SAML" to false)), writes)
        assertTrue(panel().signInSaved)
        assertNull(panel().failed)
        assertEquals(github, panel().signIn?.enabled)
        val saved = panel()
        settings.apply(setOf(Change.SignInMethods))
        advanceUntilIdle()
        assertTrue(panel().signInSaved)
        assertNotEquals(saved, panel())
        settings.changeSignInMethods(saved, setOf("Email"))
        assertFalse(panel().saving)
        assertNull(methods.changes(setOf("SAML")))
        role = UserRole.Member
        settings.apply(setOf(Change.AccountChanged))
        advanceUntilIdle()
        assertNull(panel().signIn)
    }

    @Test fun `joining validates domains and guards the active list and owner requirements`() {
        assertEquals("team-1.example.org", emailDomain(" Team-1.Example.ORG "))
        for (invalid in listOf("", "example", "-org.example", "example-.org", "one..org", ".org", "org.", "test.exam ple",
                "admin@example.org", "https://example.org", "*.example.org", "example.org%2F", "a.org/../b", "a.org?x", "a.org#x", "a".repeat(254) + ".b")) {
            assertNull(invalid, emailDomain(invalid))
        }
        val domain = AllowedDomain("example.org", true)
        val empty = JoiningRules(JoinPolicy(true, EmailRule.AnyDomain), emptyList(), UserRole.Owner, 530)
        val restrict = JoinChange.Emails(EmailRule.AnyDomain, EmailRule.Listed)
        assertNull(empty.after(restrict))
        val add = JoinChange.Add(domain)
        val listed = empty.after(add)!!.after(restrict)!!
        val fallback = listed.copy(policy = JoinPolicy(true, EmailRule.ListedWithFallback))
        assertNull(fallback.after(JoinChange.Emails(EmailRule.ListedWithFallback, EmailRule.Listed)))
        assertEquals(EmailRule.NoDisposable, fallback.after(JoinChange.Emails(EmailRule.ListedWithFallback, EmailRule.NoDisposable))?.policy?.emails)
        assertNull(listed.after(add))
        assertNull(listed.after(JoinChange.Remove(domain)))
        assertNull(listed.after(JoinChange.Toggle(domain.copy(subdomains = false))))
        assertEquals(listOf(domain.copy(subdomains = false)), listed.after(JoinChange.Toggle(domain))!!.domains)
        val admin = empty.copy(role = UserRole.Administrator, level = 143)
        assertNull(admin.after(add))
        assertNotNull(admin.copy(level = 142).after(add))
        assertNull(admin.copy(level = 142).after(JoinChange.Invitation(false)))
        assertNull(admin.copy(level = 0).after(add))
        assertNull(admin.copy(role = UserRole.Member, level = 142).after(add))
    }

    @Test fun `joining rejects changed permissions and stale reviews and reconciles a lost response just once`() = runTest {
        val actor = Client()
        var role = UserRole.Owner
        var policy = JoinPolicy(true, EmailRule.NoDisposable)
        val domain = AllowedDomain("example.org", false)
        var rows = listOf(domain)
        var writes = 0
        var duringRead: (() -> Unit)? = null
        val api = object : ChatClient by actor {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = actor.organizationDefaults().copy(level = 530, joining = policy)
            override suspend fun domains(): List<AllowedDomain> {
                val captured = rows
                duringRead?.invoke()
                return captured
            }
            override suspend fun changeJoining(change: JoinChange) {
                writes++
                if (change is JoinChange.Invitation) policy = policy.copy(invitation = change.required)
                throw ChatFailure(Problem.Network)
            }
        }
        val parent = OrganizationSettings(api, this) {}
        val joining = parent.joining
        fun rules() = joining.state.value!!.rules!!
        parent.open()
        advanceUntilIdle()
        parent.openJoining()
        advanceUntilIdle()
        val reviewed = rules()
        val open = JoinChange.Invitation(false)
        role = UserRole.Administrator
        joining.save(reviewed, open)
        advanceUntilIdle()
        assertEquals(JoinNotice.Changed, joining.state.value!!.notice)
        assertFalse(rules().editDomains)
        role = UserRole.Owner
        duringRead = {
            duringRead = null
            rows = emptyList()
            parent.apply(setOf(Change.Joining))
        }
        parent.apply(setOf(Change.Joining))
        advanceUntilIdle()
        assertTrue(rules().domains.isEmpty())
        joining.save(reviewed, open)
        rows = listOf(domain)
        joining.save(rules(), open)
        advanceUntilIdle()
        assertEquals(0, writes)
        joining.save(rules(), open)
        joining.save(rules(), open)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertFalse(rules().policy.invitation)
        assertEquals(JoinNotice.Saved, joining.state.value!!.notice)
        joining.save(rules(), JoinChange.Remove(domain))
        advanceUntilIdle()
        assertEquals(2, writes)
        assertEquals(JoinNotice.Unconfirmed, joining.state.value!!.notice)
        assertEquals(listOf(domain), rules().domains)
        parent.apply(setOf(Change.AccountChanged))
        assertNull(joining.state.value)
        advanceUntilIdle()
        assertNull(joining.state.value)
    }

    @Test fun `exports recheck the owner grant and exact rows and never repeat an ambiguous write`() = runTest {
        val actor = Client()
        var defaults = actor.organizationDefaults().copy(level = 448, fullContentAccess = true)
        assertEquals(listOf(ExportType.Public), defaults.copy(level = 303).exportChoices(UserRole.Owner))
        assertEquals(listOf(ExportType.Public, ExportType.Consenting), defaults.exportChoices(UserRole.Owner))
        defaults = defaults.copy(level = 449)
        var role = UserRole.Owner
        var requests = 0
        var deletions = 0
        val ready = OrganizationExport(15, 1, 100, ExportType.Public, ExportStatus.Ready)
        var row = ready
        val api = object : ChatClient by actor {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = defaults
            override suspend fun exports() = listOf(row)
            override suspend fun startExport(type: ExportType): Long {
                requests++
                row = ready.copy(id = 16, type = type, status = ExportStatus.Pending)
                throw ChatFailure(Problem.Network)
            }
            override suspend fun deleteExport(id: Long) {
                deletions++
                assertEquals(row.id, id)
                row = row.copy(status = ExportStatus.Deleted)
            }
        }
        val manager = OrganizationExports(api, this)
        fun panel() = manager.state.value!!
        manager.open()
        advanceUntilIdle()
        val original = panel()
        assertEquals(ExportType.entries, original.choices)
        defaults = defaults.copy(fullContentAccess = false)
        manager.create(original, ExportType.All)
        advanceUntilIdle()
        assertEquals(ExportNotice.Changed, panel().notice)
        assertFalse(ExportType.All in panel().choices)
        manager.create(original, ExportType.Public)
        manager.create(panel(), ExportType.All)
        advanceUntilIdle()
        assertEquals(0, requests)
        manager.create(panel(), ExportType.Consenting)
        manager.create(panel(), ExportType.Consenting)
        advanceUntilIdle()
        assertEquals(1, requests)
        assertEquals(ExportNotice.Unconfirmed, panel().notice)
        assertEquals(ExportStatus.Pending, panel().rows.single().status)
        manager.delete(panel(), row)
        assertFalse(manager.choose(row))
        row = row.copy(status = ExportStatus.Ready)
        manager.apply(setOf(Change.Exports))
        advanceUntilIdle()
        val target = row
        row = row.copy(creator = 2)
        manager.delete(panel(), target)
        advanceUntilIdle()
        assertEquals(0, deletions)
        assertEquals(ExportNotice.Changed, panel().notice)
        manager.delete(panel(), row)
        advanceUntilIdle()
        assertEquals(1, deletions)
        assertEquals(ExportStatus.Deleted, panel().rows.single().status)
        role = UserRole.Member
        manager.create(panel(), ExportType.Public)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, panel().problem)
        assertTrue(panel().rows.isEmpty())
        assertEquals(1, requests)
    }

    @Test fun `an interrupted export closes the destination and discards partial private data`() = runTest {
        val actor = Client().apply { admin = true }
        val target = OrganizationExport(15, 1, 100, ExportType.Public, ExportStatus.Ready)
        val entered = CompletableDeferred<Unit>()
        val discarded = CompletableDeferred<Boolean>()
        var closed = false
        val stream = object : java.io.ByteArrayOutputStream() {
            override fun close() { closed = true; super.close() }
        }
        val manager = OrganizationExports(object : ChatClient by actor {
            override suspend fun exports() = listOf(target)
            override suspend fun downloadExport(target: OrganizationExport, output: java.io.OutputStream, progress: (Long, Long?) -> Unit) {
                output.write(1)
                progress(1, 2)
                entered.complete(Unit)
                awaitCancellation()
            }
        }, this)
        manager.open()
        advanceUntilIdle()
        assertTrue(manager.choose(target))
        manager.save({ stream }) { discarded.complete(closed) }
        entered.await()
        assertEquals(1L, manager.state.value?.transfer?.bytes)
        manager.close()
        assertTrue(discarded.await())
        assertNull(manager.state.value)
    }

    @Test fun `a document picker result cannot save an archive after loss of access`() = runTest {
        val actor = Client().apply { admin = true }
        val target = OrganizationExport(15, 1, 100, ExportType.Public, ExportStatus.Ready)
        val manager = OrganizationExports(object : ChatClient by actor {
            override suspend fun exports() = listOf(target)
        }, this)
        manager.open()
        advanceUntilIdle()
        assertTrue(manager.choose(target))
        manager.apply(setOf(Change.Exports))
        manager.save(null)
        advanceUntilIdle()
        assertTrue(manager.choose(target))
        actor.admin = false
        manager.save({ throw AssertionError("Destination must not be opened") })
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, manager.state.value?.problem)
        manager.apply(setOf(Change.AccessDenied))
        assertNull(manager.state.value)
    }

    @Test fun `export consent review drops stale rows on live changes and closes on loss of access`() = runTest {
        val actor = Client().apply { admin = true }
        var version = 294
        var fetches = 0
        val api = object : ChatClient by actor {
            override suspend fun organizationDefaults() = actor.organizationDefaults().copy(level = version)
            override suspend fun exportConsents(): List<ExportConsent> {
                val revision = ++fetches
                if (revision == 2) withContext(NonCancellable) { delay(300) }
                return listOf(ExportConsent(1, revision < 3, null))
            }
        }
        val settings = OrganizationSettings(api, this) {}
        val panel = settings.consents.state
        settings.open()
        advanceUntilIdle()
        settings.openConsents()
        assertNull(panel.value)
        version = 430
        settings.apply(setOf(Change.Registered))
        advanceUntilIdle()
        settings.openConsents()
        advanceUntilIdle()
        assertTrue(panel.value!!.rows.single().consented)
        settings.apply(setOf(Change.People))
        runCurrent()
        assertTrue(panel.value!!.rows.isEmpty())
        settings.apply(setOf(Change.ExportConsents))
        advanceUntilIdle()
        assertFalse(panel.value!!.rows.single().consented)
        actor.admin = false
        settings.consents.refresh()
        advanceUntilIdle()
        assertEquals(ConsentPanel(problem = Problem.Forbidden), panel.value)
        settings.apply(setOf(Change.AccountChanged))
        assertNull(panel.value)
        advanceUntilIdle()
        settings.openConsents()
        assertNull(panel.value)
        assertEquals(3, fetches)
    }

    @Test fun `playground removal binds reviewed default and role while uncertain creation reconciles once`() = runTest {
        var role = UserRole.Administrator
        val lab = Playground(9, "Lab", "northquery", "https://lab.example.org/{?code}")
        var current = CodeSettings("", listOf(lab))
        val writes = mutableListOf<CodeChange>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 526, code = current)
            override suspend fun changeCodeSettings(change: CodeChange): Long? {
                writes.add(change)
                current = current.copy(sites = current.sites + (change as CodeChange.Add).site.copy(id = 10))
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open()
        advanceUntilIdle()
        val review = panel()
        current = current.copy(defaultTag = "northquery")
        settings.changeCode(review, CodeChange.Remove(lab))
        advanceUntilIdle()
        assertTrue(panel().changed)
        settings.changeCode(review, CodeChange.Default("python"))
        assertFalse(panel().saving)
        role = UserRole.Member
        settings.changeCode(panel(), CodeChange.Remove(lab))
        advanceUntilIdle()
        assertNull(panel().code)
        assertTrue(writes.isEmpty())
        role = UserRole.Owner
        settings.apply(setOf(Change.Playgrounds(current.sites)))
        advanceUntilIdle()
        val add = CodeChange.Add(lab.copy(id = 0, name = "Second"))
        settings.changeCode(panel(), add)
        advanceUntilIdle()
        assertEquals(2, panel().code!!.sites.size)
        assertNull(panel().failed)
        settings.changeCode(panel(), add)
        advanceUntilIdle()
        assertEquals(listOf(add), writes)
    }

    @Test fun `reset review excludes private settings and bots and sends one reviewed human audience`() = runTest {
        val actor = OrganizationUser(Person(1, "Alex"), UserRole.Owner, true)
        val directory = listOf(actor.copy(person = Person(8, "Inactive"), active = false, role = UserRole.Member),
            actor.copy(person = Person(6, "Guest"), role = UserRole.Guest), actor,
            actor.copy(person = Person(7, "Bot"), role = UserRole.Bot), actor.copy(person = Person(9, "Removed"), deleted = true))
        val defaults = PreferenceState(mapOf(Preference.HomeView to Setting.Home.Inbox, Preference.Digest to Setting.Toggle(true),
            Preference.EmailVisibility to Setting.EmailAudience.Everyone, Preference.DraftSync to Setting.Toggle(false)))
        var level = 443
        var calls = 0
        val client = object : ChatClient by Client() {
            override suspend fun myAccount() = Profile(me, actor.role)
            override suspend fun currentRole() = actor.role
            override suspend fun organizationUsers() = directory
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = level, newUsers = defaults, resetLanguage = Setting.Language("es"))
            override suspend fun resetPreference(key: Preference, value: Setting, ids: List<Long>, preserve: Boolean) {
                calls++; assertEquals(listOf(1L, 6L, 8L), ids); assertFalse(preserve)
                assertEquals(Preference.DraftSync, key); assertEquals(Setting.Toggle(false), value)
                delay(50)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = settings.state.value!!
        val reset = settings.reset
        fun review() = reset.state.value!!
        settings.open(); advanceUntilIdle(); assertTrue(panel().resetValues.isEmpty())
        level++; settings.open(); advanceUntilIdle()
        assertEquals(setOf(Preference.HomeView, Preference.Language, Preference.DraftSync), panel().resetValues.keys)
        settings.openReset(panel(), Preference.EmailVisibility); assertNull(reset.state.value)
        settings.openReset(panel(), Preference.DraftSync); advanceUntilIdle()
        assertTrue(review().preserve); assertFalse(review().ready)
        assertEquals(listOf(8L), review().audience!!.inactive)
        reset.acknowledge(true); val old = review(); reset.preserve(false); reset.submit(old); reset.submit(review())
        advanceUntilIdle(); assertEquals(0, calls)
        reset.acknowledge(true); val target = review(); reset.submit(target); reset.submit(target); reset.close(); settings.close()
        assertEquals(ResetStage.Saving, review().stage); advanceUntilIdle()
        assertEquals(ResetStage.Saved, review().stage); assertEquals(1, calls)
        reset.close(); assertNull(reset.state.value)
    }

    @Test fun `preference resets recheck authorization membership and defaults and never retry uncertain writes`() = runTest {
        var actor = OrganizationUser(Person(1, "Alex"), UserRole.Administrator, true)
        var home = Setting.Home.Recent
        var member = OrganizationUser(Person(2, "Sam"), UserRole.Member, true)
        var calls = 0
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = actor.role
            override suspend fun myAccount() = Profile(me, actor.role)
            override suspend fun organizationUsers() = listOf(actor, member)
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 530, newUsers = PreferenceState(mapOf(Preference.HomeView to home)))
            override suspend fun resetPreference(key: Preference, value: Setting, ids: List<Long>, preserve: Boolean) {
                calls++; assertTrue(preserve); throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        val reset = settings.reset
        fun tryReset(change: () -> Unit): ResetStage {
            reset.close(); settings.open(); advanceUntilIdle()
            settings.openReset(settings.state.value!!, Preference.HomeView); advanceUntilIdle()
            val review = reset.state.value!!; assertTrue(review.ready)
            change(); reset.submit(review); advanceUntilIdle(); reset.submit(review); advanceUntilIdle()
            return reset.state.value!!.stage
        }
        assertEquals(ResetStage.Changed, tryReset { settings.apply(setOf(Change.People)) })
        assertEquals(ResetStage.Changed, tryReset { member = member.copy(person = Person(3, "Pat")) })
        assertEquals(ResetStage.Changed, tryReset { home = Setting.Home.Inbox })
        assertEquals(ResetStage.Changed, tryReset { actor = actor.copy(role = UserRole.Member) })
        assertEquals(0, calls); actor = actor.copy(role = UserRole.Administrator)
        assertEquals(ResetStage.Unconfirmed, tryReset {}); assertEquals(1, calls)
    }

    @Test fun `new user preferences recheck role choices and reviewed value then reconcile an uncertain save once`() = runTest {
        var role = UserRole.Administrator
        val home = Preference.HomeView
        val emoji = Preference.EmojiSet
        var initial = PreferenceState(mapOf(home to Setting.Home.Recent, emoji to Setting.EmojiSet.Google,
            Preference.ProfileZone to Setting.TimeZone("UTC")), featureLevel = 525, emojiChoices = Setting.EmojiSet.entries)
        val writes = mutableListOf<Pair<Preference, Setting>>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults() = OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false),
                level = 525, newUsers = initial)
            override suspend fun setUserDefault(key: Preference, value: Setting) {
                writes.add(key to value)
                initial = initial.copy(values = initial.values + (key to value))
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open()
        advanceUntilIdle()
        val review = panel()
        assertNull(review.newUsers.profileZone)
        settings.changeDefault(review, home, Setting.Toggle(true))
        assertFalse(panel().saving)
        initial = initial.copy(emojiChoices = listOf(Setting.EmojiSet.Google, Setting.EmojiSet.Text))
        settings.changeDefault(review, emoji, Setting.EmojiSet.Twitter)
        advanceUntilIdle()
        assertTrue(panel().changed)
        initial = initial.copy(values = initial.values + (home to Setting.Home.Combined))
        settings.changeDefault(panel(), home, Setting.Home.Inbox)
        advanceUntilIdle()
        assertEquals(Setting.Home.Combined, panel().newUsers.home)
        settings.changeDefault(review, home, Setting.Home.Inbox)
        assertFalse(panel().saving)
        role = UserRole.Member
        settings.changeDefault(panel(), home, Setting.Home.Inbox)
        advanceUntilIdle()
        assertTrue(panel().newUsers.values.isEmpty())
        assertTrue(writes.isEmpty())
        role = UserRole.Owner
        settings.apply(setOf(Change.UserDefaults))
        advanceUntilIdle()
        initial = initial.copy(values = initial.values + (emoji to Setting.EmojiSet.Text))
        settings.changeDefault(panel(), home, Setting.Home.Inbox)
        advanceUntilIdle()
        assertEquals(listOf(home to Setting.Home.Inbox), writes)
        assertEquals(Setting.EmojiSet.Text, panel().newUsers.emojiSet)
        assertEquals(Setting.Home.Inbox, panel().newUsers.home)
        assertNull(panel().failed)
    }

    @Test fun `organization privacy rejects stale approvals and reconciles lost responses without updating personal settings`() = runTest {
        val access = OrganizationPrivacy.ReceiptAccess
        val sharing = OrganizationPrivacy.ShareReceipts
        var defaults = mapOf(access to true, sharing to true)
        var role = UserRole.Administrator
        val writes = mutableListOf<Pair<OrganizationPrivacy, Boolean>>()
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults(): OrganizationDefaults {
                delay(10)
                return OrganizationDefaults(RetentionPolicy(MessageRetention.Forever, false), level = 525, privacy = defaults)
            }
            override suspend fun setOrganizationPrivacy(setting: OrganizationPrivacy, value: Boolean) {
                writes.add(setting to value)
                if (writes.size == 2) defaults = defaults + (setting to value)
                throw ChatFailure(Problem.Network)
            }
        }
        val settings = OrganizationSettings(client, this) {}
        fun panel() = requireNotNull(settings.state.value)
        settings.open()
        advanceUntilIdle()
        val review = panel()
        defaults = defaults + (sharing to false)
        settings.changePrivacy(review, access)
        advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(defaults, panel().privacy)
        settings.changePrivacy(review, access)
        assertFalse(panel().saving)
        settings.changePrivacy(panel(), access)
        runCurrent()
        settings.apply(setOf(Change.UserDefaults))
        advanceUntilIdle()
        role = UserRole.Moderator
        settings.changePrivacy(panel(), sharing)
        advanceUntilIdle()
        assertTrue(panel().privacy.isEmpty())
        assertTrue(writes.isEmpty())
        role = UserRole.Owner
        settings.apply(setOf(Change.AccountChanged))
        advanceUntilIdle()
        settings.changePrivacy(panel(), sharing)
        advanceUntilIdle()
        assertEquals(Problem.Network, panel().failed)
        assertEquals(false, panel().privacy[sharing])
        settings.changePrivacy(panel(), access)
        settings.changePrivacy(panel(), access)
        advanceUntilIdle()
        assertEquals(listOf(sharing to true, access to false), writes)
        assertNull(panel().failed)
        assertEquals(mapOf(access to false, sharing to false), panel().privacy)
    }

    @Test fun `organization retention rechecks stale reviews and reconciles failed responses without replay`() = runTest {
        var role = UserRole.Owner
        var policy = RetentionPolicy(MessageRetention.Forever, true)
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun organizationDefaults(): OrganizationDefaults {
                delay(10)
                return OrganizationDefaults(policy)
            }
            override suspend fun setOrganizationRetention(value: MessageRetention) {
                writes++
                if (writes == 2) policy = policy.copy(organization = value)
                throw ChatFailure(Problem.Network)
            }
        }
        val applied = mutableListOf<RetentionPolicy>()
        val settings = OrganizationSettings(client, this) { applied.add(it) }
        fun panel() = requireNotNull(settings.state.value)
        val week = MessageRetention.Days(7)
        settings.open()
        advanceUntilIdle()
        val firstReview = panel()
        assertTrue(firstReview.canChangeRetention)
        policy = policy.copy(organization = MessageRetention.Days(30))
        settings.changeRetention(firstReview, week)
        advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(policy, applied.last())
        settings.changeRetention(firstReview, week)
        settings.changeRetention(panel(), MessageRetention.Inherit)
        assertFalse(panel().saving)
        role = UserRole.Administrator
        settings.changeRetention(panel(), week)
        advanceUntilIdle()
        assertFalse(panel().canChangeRetention)
        assertEquals(0, writes)
        role = UserRole.Owner
        settings.apply(setOf(Change.AccountChanged))
        advanceUntilIdle()
        val review = panel()
        settings.changeRetention(review, week)
        settings.changeRetention(review, week)
        settings.close()
        assertTrue(panel().saving)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(Problem.Network, panel().failed)
        settings.changeRetention(panel(), week)
        advanceUntilIdle()
        assertEquals(2, writes)
        assertNull(panel().failed)
        assertEquals(week, applied.last().organization)
        assertFalse(panel().changed)
        policy = policy.copy(customizable = false)
        settings.apply(setOf(Change.Retention(policy)))
        advanceUntilIdle()
        assertFalse(panel().canChangeRetention)
        assertTrue(panel().changed)
    }

    @Test fun `retention checks effective periods, ownership, changes during review and uncertain writes`() = runTest {
        val inherit = MessageRetention.Inherit
        val forever = MessageRetention.Forever
        val week = MessageRetention.Days(7)
        val policy = RetentionPolicy(MessageRetention.Days(30), true)
        assertTrue(policy.shortens(forever, inherit))
        assertTrue(policy.shortens(inherit, week))
        assertFalse(policy.shortens(week, inherit))
        assertFalse(policy.shortens(inherit, forever))
        assertFalse(policy.shortens(MessageRetention.Days(30), inherit))
        var target = ChannelInfo(channel, retention = inherit)
        var role = UserRole.Owner
        var writes = 0
        var apply = false
        val client = object : ChatClient by Client() {
            override suspend fun currentRole() = role
            override suspend fun channelInfo(id: Long) = target
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
                assertEquals(target, original)
                assertEquals(target.copy(retention = week), updated)
                writes++
                if (apply) target = updated
                throw ChatFailure(Problem.Network)
            }
        }
        val channels = WorkspaceStore(client, this).channels
        fun details() = channels.state.value!!.panel as ChannelPanel.Details
        channels.apply(setOf(Change.Retention(policy.copy(customizable = false))))
        channels.details(channel, joined = true)
        advanceUntilIdle()
        assertFalse(details().canSetRetention)
        channels.apply(setOf(Change.Retention(policy)))
        advanceUntilIdle()
        assertTrue(details().canSetRetention)
        role = UserRole.Administrator
        channels.changeRetention(details(), week)
        advanceUntilIdle()
        assertFalse(details().canSetRetention)
        role = UserRole.Owner
        channels.apply(setOf(Change.AccountChanged))
        advanceUntilIdle()
        target = target.copy(retention = forever)
        channels.changeRetention(details(), week)
        advanceUntilIdle()
        assertTrue(details().retentionChanged)
        assertEquals(0, writes)
        val review = details()
        channels.changeRetention(review, week)
        channels.changeRetention(review, week)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(Problem.Network, channels.state.value!!.problem)
        apply = true
        channels.changeRetention(review, week)
        advanceUntilIdle()
        assertEquals(2, writes)
        assertNull(channels.state.value!!.problem)
        assertEquals(week, details().info.retention)
    }

    @Test fun `channel creation refuses a reviewed retention override after authority changes`() = runTest {
        val base = Client()
        var role = UserRole.Owner
        val channels = WorkspaceStore(object : ChatClient by base { override suspend fun currentRole() = role }, this).channels
        val own = GroupPermission(setOf(1L), emptySet())
        val policy = RetentionPolicy(MessageRetention.Forever, true)
        channels.apply(setOf(Change.ChannelCreation(ChannelCreationPolicy(own, own, null, null, false, false, 60, 1024)), Change.Retention(policy)))
        channels.browse()
        advanceUntilIdle()
        channels.startCreation()
        advanceUntilIdle()
        val input = NewChannel("Ephemeral", retention = MessageRetention.Days(1))
        channels.edit(input)
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        assertTrue(input.review && panel().choices!!.valid(input))
        role = UserRole.Administrator
        channels.create()
        advanceUntilIdle()
        assertEquals(0, base.creations)
        assertEquals(Problem.Forbidden, channels.state.value!!.problem)
        role = UserRole.Owner
        channels.apply(setOf(Change.Retention(policy.copy(customizable = false))))
        advanceUntilIdle()
        assertEquals(input, panel().input)
        assertFalse(panel().choices!!.valid(input))
        assertTrue(panel().choices!!.valid(input.copy(retention = MessageRetention.Inherit)))
    }

    private val channelSettings = Change.GroupSettings(null, null, channelRules = ChannelRule.entries.associateWith {
        PermissionOptions(false, it !in listOf(ChannelRule.Administer, ChannelRule.Add, ChannelRule.Subscribe),
            false, true, emptySet(), "role:nobody")
    })

    @Test fun `channel creation reviews grants against current membership and preserves protected history`() = runTest {
        val base = Client()
        val group = UserGroup(11, "Team", "", setOf(2), emptySet())
        base.groups = listOf(group)
        val mine = GroupPermission(setOf(1), emptySet())
        val team = GroupPermission(emptySet(), setOf(11))
        val rules = ChannelCreationPolicy(mine, mine, null, null, false, false, 60, 1024)
        val store = WorkspaceStore(base, this)
        val channels = store.channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        channels.apply(setOf(Change.UserPolicy(530), Change.ChannelCreation(rules), channelSettings))
        channels.browse()
        advanceUntilIdle()
        channels.startCreation()
        advanceUntilIdle()
        val input = NewChannel("Design", access = ChannelAccess.Private)
        channels.edit(input)
        channels.initialPermissions()
        advanceUntilIdle()
        val before = panel()
        assertFalse(ChannelRule.DeleteOwn in before.grants!!.editable)
        channels.selectPermissions(before, mapOf(ChannelRule.CreateTopic to team))
        assertTrue(panel().editingRules)
        channels.back()
        channels.selectPermissions(before, mapOf(ChannelRule.Post to team))
        assertEquals(input, panel().input)
        channels.initialPermissions()
        advanceUntilIdle()
        channels.selectPermissions(panel(), mapOf(ChannelRule.Post to team))
        assertTrue(panel().input.review)
        base.groups = listOf(group.copy(members = setOf(1, 2)))
        channels.create()
        advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(0, base.creations)
        channels.create()
        advanceUntilIdle()
        assertEquals(1, base.creations)
        assertEquals(team, store.state.value.subscriptions.getValue(30).posting.post)
    }

    @Test fun `private channel management alone grants neither content access nor deletion policy rights`() = runTest {
        val base = Client()
        val guest = Person(2, "Guest")
        val member = Person(3, "Member")
        val mine = GroupPermission(setOf(1), emptySet())
        val role = GroupPermission(emptySet(), setOf(11))
        base.groups = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Leads", "", setOf(1), emptySet()))
        val none = GroupPermission(emptySet(), emptySet())
        var target = ChannelInfo(channel.copy(private = true), sharedHistory = false, createTopic = role, post = role,
            permissions = SubscriberPermissions(none, none, role, none), delete = DeleteGroups(role, role))
        var actor = UserRole.Member
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun subscriptions() = emptyList<Subscription>()
            override suspend fun organizationUsers() = listOf(OrganizationUser(me, actor, true),
                OrganizationUser(guest, UserRole.Guest, true), OrganizationUser(member, UserRole.Member, true))
        }
        suspend fun load(settings: Change.GroupSettings? = channelSettings, level: Int = 530) =
            client.channelPermissions(channel.id, level, settings, setOf(member.id))
        val access = load()
        assertEquals(setOf(ChannelRule.Administer, ChannelRule.Post, ChannelRule.Remove), access.editable.keys)
        assertFalse(access.valid(ChannelRule.Administer, GroupPermission(setOf(guest.id), emptySet())))
        assertFalse(access.valid(ChannelRule.Post, GroupPermission(setOf(member.id), emptySet())))
        assertTrue(access.valid(ChannelRule.Post, GroupPermission(setOf(guest.id), emptySet())))
        assertTrue(load(null).editable.isEmpty())
        assertTrue(load(level = 348).editable.isEmpty())
        target = target.copy(permissions = target.permissions.copy(subscribe = mine))
        assertTrue(ChannelRule.Add in load().editable)
        assertTrue(ChannelRule.DeleteAny in load(channelSettings.copy(setDeletePolicy = role)).editable)
        actor = UserRole.Guest
        assertTrue(load().editable.isEmpty())
        actor = UserRole.Owner
        assertFalse(ChannelRule.CreateTopic in load().editable)
        target = target.copy(sharedHistory = true)
        assertTrue(ChannelRule.CreateTopic in load().editable)
        assertFalse(ChannelRule.CreateTopic in load(level = 440).rules)
    }

    @Test fun `permission reviews expire on live updates and reject changed audiences and revoked grants`() = runTest {
        val base = Client()
        val group = UserGroup(11, "Team", "", setOf(1), emptySet())
        base.groups = listOf(group)
        val mine = GroupPermission(setOf(1), emptySet())
        val team = GroupPermission(emptySet(), setOf(11))
        var target = ChannelInfo(channel, post = mine, permissions = SubscriberPermissions(administer = mine))
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) { writes++ }
        }
        val channels = WorkspaceStore(client, this).channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Permissions
        channels.apply(setOf(Change.UserPolicy(530), channelSettings))
        channels.details(channel, true)
        advanceUntilIdle()
        channels.permissions()
        advanceUntilIdle()
        val old = panel()
        channels.apply(setOf(Change.Groups))
        advanceUntilIdle()
        channels.changePermission(old, ChannelRule.Post, team)
        assertFalse(channels.state.value!!.busy)
        base.groups = listOf(group.copy(members = setOf(1, 2)))
        channels.changePermission(panel(), ChannelRule.Post, team)
        advanceUntilIdle()
        assertTrue(panel().changed)
        target = target.copy(permissions = SubscriberPermissions())
        channels.changePermission(panel(), ChannelRule.Post, team)
        advanceUntilIdle()
        assertTrue(panel().access.editable.isEmpty())
        assertEquals(0, writes)
    }

    @Test fun `lost permission response reconciles once and immediately blocks sending while keeping the reply`() = runTest {
        val base = Client()
        base.groups = listOf(UserGroup(11, "Team", "", setOf(2), emptySet()))
        val mine = GroupPermission(setOf(1), emptySet())
        val team = GroupPermission(emptySet(), setOf(11))
        var target = ChannelInfo(channel, post = mine, permissions = SubscriberPermissions(administer = mine))
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun subscriptions() = listOf(Subscription(channel, posting = target.posting))
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
                assertEquals(target.copy(post = team), updated)
                target = updated
                writes++
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val channels = store.channels
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Edit("Keep this reply"))
        channels.apply(setOf(Change.UserPolicy(530), channelSettings))
        channels.details(channel, true)
        advanceUntilIdle()
        channels.permissions()
        advanceUntilIdle()
        val reviewed = channels.state.value!!.panel as ChannelPanel.Permissions
        repeat(2) { channels.changePermission(reviewed, ChannelRule.Post, team) }
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(ChannelRule.Post, (channels.state.value!!.panel as ChannelPanel.Permissions).saved)
        channels.back()
        advanceUntilIdle()
        assertTrue(channels.state.value!!.panel is ChannelPanel.Details)
        channels.back()
        assertEquals(PostingIssue.ReadOnly, store.state.value.posting)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(0, base.sends)
        assertEquals("Keep this reply", store.state.value.draft)
    }

    @Test fun `editing channel access requires current creation grants and compatible topic history`() = runTest {
        val base = Client()
        val mine = GroupPermission(setOf(1), emptySet())
        val team = GroupPermission(emptySet(), setOf(11))
        val groups = listOf(UserGroup(11, "Team", "", setOf(1), emptySet()))
        base.groups = groups
        var target = ChannelInfo(channel, createTopic = team, permissions = SubscriberPermissions(administer = mine))
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) { writes++; target = updated }
        }
        val channels = WorkspaceStore(client, this).channels
        val rules = ChannelCreationPolicy(mine, team, null, null, true, true, 60, 1024)
        channels.apply(setOf(Change.UserPolicy(530), Change.ChannelCreation(rules)))
        channels.details(channel, true)
        advanceUntilIdle()
        fun edit() = channels.state.value!!.panel as ChannelPanel.Edit
        channels.editChannel(target)
        assertFalse(edit().editing.topics)
        assertFalse(ChannelAccess.Web in edit().editing.access)
        channels.editChannel(target.copy(topics = TopicPolicy.GeneralOnly))
        channels.editChannel(target.withAccess(ChannelAccess.Private))
        assertEquals(target, edit().input)
        channels.editChannel(target.withAccess(ChannelAccess.Private).copy(sharedHistory = true))
        assertTrue(edit().valid)
        base.groups = emptyList()
        channels.saveChannel()
        advanceUntilIdle()
        assertTrue((channels.state.value!!.panel as ChannelPanel.Details).changed)
        base.admin = true
        channels.details(channel, true)
        advanceUntilIdle()
        channels.editChannel(target.copy(topics = TopicPolicy.GeneralOnly))
        channels.saveChannel()
        advanceUntilIdle()
        assertTrue(edit().namedTopics)
        assertFalse(edit().valid)
        assertEquals(0, writes)
        channels.editChannel(target.copy(topics = TopicPolicy.RequireName))
        channels.saveChannel()
        advanceUntilIdle()
        assertEquals(1, writes)
    }

    @Test fun `leaving or archiving a channel from a reply skips its feed and topics on Back`() = runTest {
        for (archive in listOf(false, true)) {
            val base = Client().apply { admin = true }
            var joined = true
            val client = object : ChatClient by base {
                override suspend fun subscriptions() = if (joined) listOf(Subscription(channel)) else emptyList()
                override suspend fun archive(id: Long, archived: Boolean) { joined = !archived }
                override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?, notify: Boolean?) { joined = join }
            }
            val store = WorkspaceStore(client, this)
            store.dispatch(Action.Select(Tab.Channels))
            advanceUntilIdle()
            store.dispatch(Action.OpenChannel(channel))
            store.dispatch(Action.Open(first))
            advanceUntilIdle()
            store.dispatch(Action.Edit("Keep this reply"))
            store.channels.details(channel, true)
            advanceUntilIdle()
            if (archive) store.channels.archive(channel) else store.channels.changeMembership()
            advanceUntilIdle()
            assertFalse(joined)
            assertEquals(Screen.Home(Tab.Channels), store.state.value.screen)
            assertTrue(store.state.value.subscriptions.isEmpty())
            store.dispatch(Action.Back)
            assertEquals(Screen.Home(Tab.Channels), store.state.value.screen)
            assertEquals("Keep this reply", store.localDrafts.value.single().text)
        }
    }

    @Test fun `editing a description from browse cannot change privacy or join the channel`() = runTest {
        val base = Client().apply { admin = true }
        var target = ChannelInfo(Channel(20, "research"), "Original")
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
                assertEquals(target.copy(description = "Notes"), updated)
                target = updated
                writes++
            }
        }
        val store = WorkspaceStore(client, this)
        val channels = store.channels
        channels.apply(setOf(Change.UserPolicy(348)))
        channels.browse()
        advanceUntilIdle()
        channels.details(target.channel, false)
        advanceUntilIdle()
        channels.editChannel(target)
        assertTrue(channels.state.value!!.panel is ChannelPanel.Details)
        channels.apply(setOf(Change.UserPolicy(349)))
        channels.editChannel(target)
        channels.editChannel(target.withAccess(ChannelAccess.Private))
        assertFalse((channels.state.value!!.panel as ChannelPanel.Edit).valid)
        channels.editChannel(target.copy(description = "Notes"))
        channels.saveChannel()
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals("Notes", (channels.state.value!!.panel as ChannelPanel.Details).info.description)
        assertFalse(20L in store.state.value.subscriptions)
        channels.back()
        advanceUntilIdle()
        assertTrue(channels.state.value!!.panel is ChannelPanel.Browse)
        channels.close()
        channels.details(target.channel, false)
        advanceUntilIdle()
        channels.back()
        assertNull(channels.state.value)
    }

    @Test fun `channel edits recheck grants and settings without losing the open topic or reply`() = runTest {
        val base = Client()
        val grants = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Leads", "", setOf(1), emptySet()))
        var target = ChannelInfo(channel, "Original", permissions = SubscriberPermissions(administer = GroupPermission(emptySet(), setOf(11))))
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
                assertEquals(target, original)
                writes++
                target = updated
            }
        }
        val store = WorkspaceStore(client, this)
        val channels = store.channels
        fun details() = channels.state.value!!.panel as ChannelPanel.Details
        store.dispatch(Action.OpenChannel(channel))
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Edit("Keep this reply"))
        channels.details(channel, true)
        advanceUntilIdle()
        assertFalse(details().administer)
        channels.editChannel(target)
        assertFalse(details().administer)
        base.groups = grants
        channels.apply(setOf(Change.Groups))
        advanceUntilIdle()
        assertTrue(details().administer)
        channels.editChannel(target.copy(description = "Mine"))
        base.groups = emptyList()
        channels.saveChannel()
        advanceUntilIdle()
        assertEquals(0, writes)
        assertFalse(details().administer)
        base.admin = true
        channels.apply(setOf(Change.AccountChanged))
        advanceUntilIdle()
        channels.editChannel(target.copy(description = "Mine"))
        target = target.copy(description = "Concurrent change")
        channels.saveChannel()
        advanceUntilIdle()
        assertEquals(0, writes)
        assertTrue(details().changed)
        assertEquals("Mine", details().unsavedDescription)
        channels.editChannel(target.copy(description = "Reviewed"))
        target = target.copy(subscriberCount = 42, weeklyTraffic = 16)
        channels.saveChannel()
        channels.saveChannel()
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals("Reviewed", target.description)
        assertEquals(42, target.subscriberCount)
        assertEquals(16, target.weeklyTraffic)
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertEquals("Keep this reply", store.state.value.draft)
        channels.details(channel, true)
        advanceUntilIdle()
        val renamed = channel.copy(name = "product-design")
        channels.editChannel(target.copy(channel = renamed))
        channels.saveChannel()
        advanceUntilIdle()
        assertEquals(Screen.Thread(first.copy(channel = renamed)), store.state.value.screen)
        assertEquals("Keep this reply", store.state.value.draft)
        store.dispatch(Action.Back)
        assertEquals(Screen.Topics(renamed), store.state.value.screen)
    }

    @Test fun `channel email tags preserve the gateway prefix token and domain and only replace trailing options`() {
        val base = ChannelEmailAddress.parse("inbox+show-sender.Opaque_42+show-sender.include-footer.prefer-text@mx.include-quotes.test")
        assertFalse(base.toString().contains("Opaque"))
        assertEquals("inbox+show-sender.Opaque_42.show-sender@mx.include-quotes.test", base.format(ChannelEmailOptions()))
        assertEquals("inbox+show-sender.Opaque_42@mx.include-quotes.test", base.format(ChannelEmailOptions(showSender = false)))
        val all = ChannelEmailOptions(includeFooter = true, includeQuotes = true, preferHtml = true)
        val expected = "inbox+show-sender.Opaque_42.show-sender.include-footer.include-quotes.prefer-html@mx.include-quotes.test"
        assertEquals(expected, base.format(all))
        assertEquals(expected, ChannelEmailAddress.parse(expected).format(all))
        for (invalid in listOf("", "token", "@example.org", "token@@example.org", "a..b@example.org", "a@.test",
                "foo@example.org\r\nBcc: other", "<token@example.org>", "a b@example.org", "token@bad domain")) {
            assertEquals(Problem.Server, (runCatching { ChannelEmailAddress.parse(invalid) }.exceptionOrNull() as? ChatFailure)?.problem)
        }
    }

    @Test fun `channel email limits senders resets on selection and rechecks ownership and the exact address before copy`() = runTest {
        val base = Client()
        val bot = OrganizationUser(Person(7, "Build"), UserRole.Bot, true, botOwner = base.me.id)
        var owned = bot
        var token = "first"
        val calls = mutableListOf<Long?>()
        val target = ChannelInfo(channel, post = GroupPermission(setOf(base.me.id), emptySet()), createTopic = GroupPermission(emptySet(), emptySet()))
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun subscriptions() = listOf(Subscription(channel, posting = target.posting))
            override suspend fun organizationUsers() = listOf(owned, bot.copy(person = Person(8, "Other"), botOwner = 2),
                bot.copy(person = Person(9, "Inactive"), active = false), bot.copy(person = Person(10, "System"), system = true),
                bot.copy(person = Person(11, "Stub"), imported = true), bot.copy(person = Person(12, "Deleted"), deleted = true))
            override suspend fun channelEmail(id: Long, senderId: Long?): ChannelEmailAddress {
                calls.add(senderId)
                return ChannelEmailAddress.parse("$token-${senderId ?: "gateway"}.show-sender@example.invalid")
            }
        }
        val channels = WorkspaceStore(client, this).channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Email
        channels.apply(setOf(Change.Registered, Change.UserPolicy(335)))
        channels.details(channel, true); advanceUntilIdle()
        channels.email(); advanceUntilIdle()
        assertEquals(listOf(base.me, bot.person), panel().senders)
        assertEquals("first-gateway.show-sender@example.invalid", panel().address)
        assertFalse(channels.state.value.toString().contains("first-gateway"))
        val options = ChannelEmailOptions(showSender = false, includeQuotes = true, preferHtml = true)
        channels.editEmail(panel(), null, options)
        assertEquals("first-gateway.include-quotes.prefer-html@example.invalid", panel().address)
        val gateway = panel()
        channels.editEmail(gateway, Person(8, "Other"), options)
        assertSame(gateway, panel())
        channels.editEmail(gateway, base.me, options)
        assertNull(panel().address)
        channels.generateEmail(gateway) { fail("stale selection") }
        channels.generateEmail(panel()); advanceUntilIdle()
        assertEquals("first-1.include-quotes.prefer-html@example.invalid", panel().address)
        channels.editEmail(panel(), bot.person, options)
        channels.generateEmail(panel()); advanceUntilIdle()
        assertEquals(listOf(null, 1L, 7L), calls)
        var copied: String? = null
        token = "second"
        channels.generateEmail(panel()) { copied = it }; advanceUntilIdle()
        assertNull(copied); assertTrue(panel().changed)
        channels.generateEmail(panel()) { copied = it }; advanceUntilIdle()
        assertTrue(panel().copied); assertEquals("second-7.include-quotes.prefer-html@example.invalid", copied)
        owned = bot.copy(botOwner = 2)
        channels.generateEmail(panel()) { fail("no longer owned") }; advanceUntilIdle()
        assertEquals(5, calls.size); assertTrue(panel().changed); assertNull(panel().address); assertNull(panel().sender)
        channels.editEmail(panel(), null, ChannelEmailOptions())
        channels.generateEmail(panel()); advanceUntilIdle()
        assertEquals("second-gateway.show-sender@example.invalid", panel().address)
        channels.back(); advanceUntilIdle()
        assertTrue(channels.state.value!!.panel is ChannelPanel.Details)
    }

    @Test fun `channel email rejects missing access and cancels late results on revocation and background`() = runTest {
        val base = Client()
        val groups = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Leads", "", setOf(1), emptySet()))
        base.groups = groups
        var target = ChannelInfo(channel, legacyPost = 1)
        var subscribed = true
        var configured = false
        var calls = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun subscriptions() = if (subscribed) listOf(Subscription(channel, posting = target.posting)) else emptyList()
            override suspend fun channelEmail(id: Long, senderId: Long?): ChannelEmailAddress? {
                calls++
                withContext(NonCancellable) { delay(10) }
                return if (configured) ChannelEmailAddress.parse("demo.show-sender@example.invalid") else null
            }
        }
        val channels = WorkspaceStore(client, this).channels
        fun details() = channels.state.value!!.panel as ChannelPanel.Details
        fun panel() = channels.state.value!!.panel as ChannelPanel.Email
        fun open(level: Int, joined: Boolean = true) {
            channels.apply(setOf(Change.Registered, Change.UserPolicy(level)))
            channels.details(channel, joined); advanceUntilIdle()
        }
        open(225); assertFalse(details().canEmail)
        open(226, false); assertFalse(details().canEmail)
        open(226); channels.email(); advanceUntilIdle()
        assertTrue(panel().unavailable); assertNull(panel().address)
        configured = true
        channels.generateEmail(panel()); advanceUntilIdle()
        assertTrue(panel().senders.isEmpty()); assertNotNull(panel().address)
        open(530); assertFalse(details().canEmail)
        target = ChannelInfo(channel, post = GroupPermission(emptySet(), setOf(11)))
        open(530); assertTrue(details().canEmail)
        base.groups = emptyList()
        channels.email(); advanceUntilIdle()
        assertEquals(Problem.Forbidden, channels.state.value!!.problem); assertNull(panel().address)
        base.groups = groups
        subscribed = false
        channels.generateEmail(panel()); advanceUntilIdle()
        assertEquals(Problem.DirectoryChanged, channels.state.value!!.problem); assertEquals(2, calls)
        subscribed = true
        for (change in listOf(Change.People, Change.Groups, Change.Channels, Change.AccountChanged, Change.Disconnected,
                Change.AccessDenied, Change.Registered, Change.Subscriptions(emptyList()))) {
            open(530); channels.email(); runCurrent()
            assertTrue(channels.state.value!!.busy)
            channels.apply(setOf(change)); advanceUntilIdle()
            assertNull(channels.state.value)
        }
        open(530); channels.email(); advanceUntilIdle()
        assertNotNull(panel().address)
        base.groups = emptyList()
        channels.generateEmail(panel()) { fail("posting permission revoked") }; advanceUntilIdle()
        assertEquals(Problem.Forbidden, channels.state.value!!.problem)
        assertNull(panel().address)
        base.groups = groups
        channels.generateEmail(panel()); advanceUntilIdle()
        val reviewed = panel()
        channels.generateEmail(reviewed) { fail("backgrounded") }; runCurrent()
        channels.forgetEmail(); advanceUntilIdle()
        assertNull(channels.state.value)
    }

    @Test fun `channel code defaults follow nested grants and reject changed inheritance before a single reconciled write`() = runTest {
        val base = Client()
        val grants = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Leads", "", setOf(1), emptySet()))
        base.groups = grants
        var target = ChannelInfo(channel, codeTag = "", permissions = SubscriberPermissions(administer = GroupPermission(emptySet(), setOf(11))))
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
                assertEquals(target.copy(codeTag = "py3"), updated)
                target = updated
                writes++
                throw ChatFailure(Problem.Network)
            }
        }
        val channels = WorkspaceStore(client, this).channels
        fun details() = channels.state.value!!.panel as ChannelPanel.Details
        channels.apply(setOf(Change.UserPolicy(529), Change.CodeDefault("ruby")))
        channels.details(channel, true)
        advanceUntilIdle()
        assertNull(details().code)
        channels.apply(setOf(Change.UserPolicy(530)))
        advanceUntilIdle()
        val review = details()
        assertTrue(review.canSetCode)
        channels.apply(setOf(Change.CodeDefault("js")))
        advanceUntilIdle()
        channels.changeCode(review, "py3")
        assertFalse(channels.state.value!!.busy)
        base.groups = emptyList()
        channels.changeCode(details(), "py3")
        advanceUntilIdle()
        assertFalse(details().canSetCode)
        base.groups = grants
        channels.apply(setOf(Change.Groups))
        advanceUntilIdle()
        target = target.copy(codeTag = "kotlin")
        channels.changeCode(details(), "py3")
        advanceUntilIdle()
        assertTrue(details().codeChanged)
        assertEquals(0, writes)
        channels.changeCode(details(), "py3")
        channels.changeCode(details(), "py3")
        advanceUntilIdle()
        assertEquals(1, writes)
        assertNull(channels.state.value!!.problem)
        assertEquals("py3", details().info.codeTag)
    }

    @Test fun `channel creation retains its name but requires replacement of a removed custom language`() = runTest {
        val base = Client()
        val channels = WorkspaceStore(base, this).channels
        val own = GroupPermission(setOf(1L), emptySet())
        val site = Playground(1, "Lab", "northquery", "https://lab.example.org/{?code}")
        channels.apply(setOf(Change.UserPolicy(530), Change.CodeDefault(""), Change.Playgrounds(listOf(site)),
            Change.ChannelCreation(ChannelCreationPolicy(own, own, null, null, false, false, 60, 1024))))
        channels.browse()
        advanceUntilIdle()
        channels.startCreation()
        advanceUntilIdle()
        val input = NewChannel("Research", codeTag = site.language)
        channels.edit(input)
        fun panel() = channels.state.value!!.panel as ChannelPanel.Create
        assertTrue(input.review && panel().choices!!.valid(input))
        channels.apply(setOf(Change.Playgrounds(emptyList())))
        advanceUntilIdle()
        assertEquals(input, panel().input)
        channels.create()
        advanceUntilIdle()
        assertEquals(0, base.creations)
        channels.edit(input.copy(codeTag = "kotlin"))
        channels.create()
        advanceUntilIdle()
        assertEquals(1, base.creations)
    }

    @Test fun `mobile channel defaults require current admin authority and reconcile lost responses without toggling twice`() = runTest {
        val base = Client()
        var target = ChannelInfo(channel, defaultPush = false)
        var changes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = target
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
                assertEquals(target, original)
                assertEquals(original.copy(defaultPush = true), updated)
                changes++
                target = updated
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val channels = store.channels
        fun details() = channels.state.value!!.panel as ChannelPanel.Details
        base.admin = true
        channels.apply(setOf(Change.UserPolicy(506)))
        channels.details(channel, joined = false)
        advanceUntilIdle()
        assertFalse(details().canSetPush)
        channels.apply(setOf(Change.UserPolicy(507)))
        advanceUntilIdle()
        val review = details()
        assertTrue(review.canSetPush)
        base.admin = false
        channels.changeDefaultPush(review)
        advanceUntilIdle()
        assertFalse(details().canSetPush)
        assertEquals(0, changes)
        base.admin = true
        channels.apply(setOf(Change.People))
        advanceUntilIdle()
        target = target.copy(defaultPush = true)
        channels.changeDefaultPush(details())
        advanceUntilIdle()
        assertEquals(0, changes)
        assertEquals(target, details().info)
        target = target.copy(defaultPush = false)
        channels.apply(setOf(Change.Channels))
        advanceUntilIdle()
        val current = details()
        channels.changeDefaultPush(current)
        channels.changeDefaultPush(current)
        advanceUntilIdle()
        assertEquals(1, changes)
        assertEquals(true, details().info.defaultPush)
        assertNull(channels.state.value!!.problem)
        assertFalse(details().joined)
    }

    @Test fun `channel access expansion covers protected history, members and anonymous readers`() {
        val public = ChannelInfo(channel)
        val private = public.withAccess(ChannelAccess.Private)
        val web = public.withAccess(ChannelAccess.Web)
        assertTrue(private.copy(sharedHistory = true).broadensAccess(private))
        assertTrue(public.broadensAccess(private.copy(sharedHistory = true)))
        assertTrue(web.broadensAccess(public))
        assertFalse(public.broadensAccess(web))
        assertFalse(private.broadensAccess(public))
    }

    @Test fun `subscription snapshots apply to recent and explicit topic preferences win over a muted channel`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        val pinned = Subscription(Channel(40, "zebra"), ChannelOptions(pinned = true))
        val muted = Subscription(channel, ChannelOptions(muted = true))
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(muted, pinned)), Change.Preferences(emptyMap(), featureLevel = 219)))
        advanceUntilIdle()
        assertEquals(listOf(pinned.channel, channel), store.state.value.channels)
        assertEquals(TopicVisibility.Muted, first.visibility(emptyMap(), store.state.value.subscriptions))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.SetVisibility(TopicVisibility.Followed))
        advanceUntilIdle()
        store.dispatch(Action.Back)
        val home = store.state.value
        assertEquals(TopicVisibility.Followed, first.visibility(home.policies, home.subscriptions))
        assertEquals(TopicVisibility.Muted, second.visibility(home.policies, home.subscriptions))
        sync.cancelAndJoin()
    }

    @Test fun `message permalinks protect unread state across Back and refresh until resumed for this visit`() = runTest {
        val client = Client().apply { linked = first }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.links.open(ExternalConversation.parse("https://demo/#narrow/channel/10-design/topic/Inbox/near/3")!!)
        advanceUntilIdle()
        val initial = store.state.value.visit
        assertTrue(store.state.value.pausedForLink)
        store.dispatch(Action.Edit("unsent"))
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        store.dispatch(Action.Seen(listOf(3)))
        store.dispatch(Action.Open(second))
        assertFalse(store.state.value.pausedForLink)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        store.dispatch(Action.ResumeReading(initial))
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        assertTrue(store.state.value.pausedForLink)
        store.dispatch(Action.ResumeReading(store.state.value.visit))
        assertEquals("unsent", store.state.value.draft)
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertEquals(listOf(3L), client.read)
    }

    @Test fun `view context preserves the search hit and draft without reading surrounding messages`() = runTest {
        val client = Client().apply { linked = first }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("keep"))
        store.dispatch(Action.Find("hello", first))
        advanceUntilIdle()
        val search = store.state.value
        val hit = search.messages.first()
        store.links.context(hit, search.visit)
        advanceUntilIdle()
        assertEquals(Screen.Thread(first, hit.id), store.state.value.screen)
        assertEquals("keep", store.state.value.draft)
        assertTrue(store.state.value.pausedForLink)
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(search.screen, store.state.value.screen)
        assertEquals(hit.id, store.state.value.feedAnchor)
        assertFalse(store.state.value.pausedForLink)
        store.links.context(hit, search.visit)
        assertNull(store.links.state.value)
    }

    @Test fun `context refuses moved or newly muted sources and cannot steal a later visit`() = runTest {
        val sender = Person(2, "Sam")
        val hit = Message(10, sender, first, 0, "hello", true)
        val client = Client().apply { pageFor = { _, _ -> Page(listOf(hit), true) } }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        val feed = store.state.value
        store.links.context(hit, feed.visit)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals(feed.screen, store.state.value.screen)
        client.linked = first
        store.links.context(hit, feed.visit)
        runCurrent()
        store.mutes.apply(setOf(sender.id))
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals(feed.screen, store.state.value.screen)
        store.mutes.apply(emptySet())
        store.links.context(hit, feed.visit)
        runCurrent()
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertNull(store.links.state.value)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
    }

    @Test fun `manual reads still work from message links and topic permalinks use normal device behavior`() = runTest {
        val client = Client().apply { linked = first }
        val store = WorkspaceStore(client, this)
        val link = ConversationLink.Anchored(3, true, null)
        store.links.open(link)
        advanceUntilIdle()
        store.dispatch(Action.Read(3))
        advanceUntilIdle()
        assertEquals(listOf(3L), client.read)
        assertTrue(store.state.value.pausedForLink)
        client.newest = 4L
        store.links.open(link.copy(highlight = false))
        advanceUntilIdle()
        assertFalse(store.state.value.pausedForLink)
        store.dispatch(Action.Seen(listOf(4)))
        advanceUntilIdle()
        assertEquals(listOf(3L, 4L), client.read)
    }

    @Test fun `a link follows the current destination and a late lookup cannot take over navigation`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("unfinished"))
        val link = ConversationLink.Anchored(3, true, null)
        store.links.open(link)
        advanceUntilIdle()
        assertEquals(Screen.Thread(second, 3), store.state.value.screen)
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Back)
        assertEquals("unfinished", store.state.value.draft)
        client.fail = true
        store.links.open(link)
        advanceUntilIdle()
        assertEquals(Problem.Network, store.links.state.value?.problem)
        assertEquals(Screen.Thread(first), store.state.value.screen)
        client.fail = false
        store.links.open(link.copy(highlight = false))
        advanceUntilIdle()
        assertEquals(Screen.Thread(second), store.state.value.screen)
        store.links.open(link)
        runCurrent()
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertNull(store.links.state.value)
    }

    @Test fun `conversation links follow known topic messages only on supported servers and never anchor DMs`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val links = store.links
        val topic = Screen.Thread(first)
        val base = "${links.origin}/#narrow/channel/10-design/topic/Inbox"
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 270), true)
        assertEquals(base, links.url(topic, 42))
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 271), true)
        assertEquals("$base/with/42", links.url(topic, 42))
        assertEquals(base, links.url(topic, 0))
        assertEquals(base, links.url(topic, null))
        val dm = Conversation.Direct.of(listOf(Person(2, "Maya")), client.me)
        assertEquals("${links.origin}/#narrow/dm/1,2-dm", links.url(Screen.Thread(dm), 42))
    }

    @Test fun `shared panels wait for the account and take priority over a saved position and home view`() = runTest {
        val client = Client().apply { directory = listOf(me, Person(2, "Maya")) }
        val place = FeedPlace(ReadingPlace(Tab.Channels, channel.id, 3), FeedView.Timeline, BrowserPosition(0, 9, first.key))
        val store = WorkspaceStore(client, this, feedStorage = FeedStorage(place) {})
        val queue = store.startRefreshing()
        val link = ExternalConversation.parse("https://demo/#user/2")!!
        store.links.open(link)
        runCurrent()
        assertSame(link, store.links.state.value?.link)
        assertNull(store.profiles.state.value)
        client.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet()), Change.Subscriptions(client.subscriptions()),
            Change.Preferences(mapOf(Preference.HomeView to Setting.Home.Inbox), featureLevel = 530)))
        advanceUntilIdle()
        assertEquals(2L, store.profiles.state.value?.profile?.person?.id)
        store.profiles.back()
        assertNull(store.profiles.state.value)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        queue.cancelAndJoin()
    }

    @Test fun `settings links open the requested native tab by id and Back keeps the conversation draft`() = runTest {
        val base = Client()
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, post = GroupPermission(setOf(1), emptySet()))
        }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.channels.apply(setOf(Change.UserPolicy(530)))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("unsent"))
        advanceUntilIdle()
        val visit = store.state.value.visit
        for (tab in listOf("general", "subscribers", "personal", "permissions")) {
            store.links.open(workspaceLink("/#channels/10/renamed/$tab", store.links.origin)!!)
            advanceUntilIdle()
            assertNull(store.links.state.value)
            val panel = store.channels.state.value!!.panel
            when (tab) {
                "general" -> assertEquals(channel, (panel as ChannelPanel.Details).info.channel)
                "subscribers" -> assertEquals(channel, (panel as ChannelPanel.Members).details.info.channel)
                "personal" -> assertEquals(channel, (panel as ChannelPanel.Options).original.channel)
                "permissions" -> assertEquals(channel, (panel as ChannelPanel.Permissions).access.info.channel)
            }
            store.channels.back()
            assertNull(store.channels.state.value)
            assertEquals(visit, store.state.value.visit)
            assertEquals("unsent", store.state.value.draft)
        }
        base.groups = listOf(UserGroup(12, "Renamed", "", emptySet(), setOf(11)), UserGroup(11, "Old", "", setOf(1), emptySet()))
        store.links.open(ExternalConversation.parse("https://demo/#groups/12/Old/permissions")!!)
        advanceUntilIdle()
        assertEquals("Renamed", store.groups.state.value.selected?.name)
        assertTrue(store.groups.state.value.link!!.permissions)
        assertNull(store.groups.state.value.edit)
        store.groups.select(11)
        store.groups.back()
        assertEquals(12L, store.groups.state.value.selected?.id)
        store.groups.back()
        assertNull(store.groups.state.value.path)
        assertEquals(visit, store.state.value.visit)
        assertEquals("unsent", store.state.value.draft)
        assertEquals(0, base.groupWrites)
    }

    @Test fun `new links supersede outstanding reads but never replace unsaved channel preferences`() = runTest {
        val client = Client().apply {
            directory = listOf(me, Person(2, "Maya"))
            groups = listOf(UserGroup(11, "Team", "", emptySet(), emptySet()))
        }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        fun open(hash: String) {
            store.links.open(ExternalConversation.parse("https://demo/#$hash")!!)
            runCurrent()
        }
        open("user/2")
        assertTrue(store.profiles.state.value!!.busy)
        open("groups/11")
        advanceUntilIdle()
        assertNull(store.profiles.state.value)
        assertEquals(11L, store.groups.state.value.selected?.id)
        open("channels/10/design/personal")
        assertNull(store.groups.state.value.path)
        val change = ChannelOptions(pinned = true)
        store.channels.editOptions(change)
        open("user/1")
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals(change, (store.channels.state.value!!.panel as ChannelPanel.Options).input)
        assertNull(store.profiles.state.value)
    }

    @Test fun `a late response cannot reopen a linked panel after mute Back or revoked access`() = runTest {
        val base = Client().apply { directory = listOf(me, Person(2, "Maya")) }
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long): ChannelInfo {
                withContext(NonCancellable) { delay(300) }
                return ChannelInfo(channel)
            }
        }
        val store = WorkspaceStore(client, this)
        val queue = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        store.links.open(PanelLink.Profile(2))
        runCurrent()
        store.mutes.apply(setOf(2))
        advanceUntilIdle()
        assertNull(store.profiles.state.value)
        for (denied in listOf(false, true)) {
            store.links.open(ExternalConversation.parse("https://demo/#channels/10")!!)
            runCurrent()
            assertNotNull(store.links.state.value)
            if (denied) base.updates.emit(setOf(Change.Disconnected, Change.AccessDenied)) else store.links.cancel()
            advanceUntilIdle()
            assertNull(store.links.state.value)
            assertNull(store.channels.state.value)
        }
        queue.cancelAndJoin()
    }

    @Test fun `inaccessible linked objects and mismatched responses cannot open another target`() = runTest {
        val base = Client()
        var profiles = 0
        val client = object : ChatClient by base {
            override suspend fun profile(id: Long): Profile { profiles++; return Profile(me) }
            override suspend fun subscribers(id: Long): List<Person> = throw ChatFailure(Problem.Forbidden)
        }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(setOf(2))
        fun open(url: String) {
            store.links.open(ExternalConversation.parse(url)!!)
            advanceUntilIdle()
        }
        for (url in listOf("https://elsewhere/#user/3", "https://demo:8443/#user/1", "https://demo/#user/2",
            "https://demo/#channels/11/design/general", "https://demo/#channels/11/design/personal",
            "https://demo/#channels/10/design/subscribers")) {
            open(url)
            assertEquals(url, Problem.Forbidden, store.links.state.value?.problem)
            assertNull(store.channels.state.value)
            assertNull(store.profiles.state.value)
        }
        assertEquals(0, profiles)
        open("https://demo/#user/3")
        assertNull(store.profiles.state.value?.profile)
        assertEquals(Problem.Forbidden, store.profiles.state.value?.problem)
        store.profiles.back()
        val team = UserGroup(11, "team", "", emptySet(), emptySet())
        for (rows in listOf(listOf(team.copy(id = 12)), listOf(team, team))) {
            base.groups = rows
            open("https://demo/#groups/11/team/members")
            assertNull(store.groups.state.value.selected)
            assertEquals(Problem.Forbidden, store.groups.state.value.problem)
            store.groups.back()
            assertNull(store.groups.state.value.path)
        }
        store.schedule.create(DeliveryTarget.Message(first), "work in progress")
        open("https://demo/#user/1")
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals("work in progress", store.schedule.state.value?.editing?.content)
        assertEquals(1, profiles)
    }

    @Test fun `view links use native screens and panels and preserve the original draft`() = runTest {
        val store = WorkspaceStore(Client(), this)
        store.mutes.apply(emptySet())
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 530), true)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("not shared"))
        fun open(hash: String) {
            store.links.open(ExternalConversation.parse("https://demo/#$hash")!!)
            advanceUntilIdle()
            assertNull(store.links.state.value)
        }
        open("drafts")
        assertTrue(store.state.value.browsingDrafts)
        open("scheduled")
        assertFalse(store.state.value.browsingDrafts)
        assertEquals(ScheduleKind.Messages, store.schedule.state.value?.kind)
        open("reminders")
        assertEquals(ScheduleKind.Reminders, store.schedule.state.value?.kind)
        open("inbox")
        assertNull(store.schedule.state.value)
        assertEquals(BuiltInView.Inbox, store.state.value.screen.navigationView)
        store.dispatch(Action.Back)
        assertEquals("not shared", store.state.value.draft)
        open("all_messages")
        assertEquals(Screen.Timeline(), store.state.value.screen)
        open("recent_topics")
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        store.dispatch(Action.Open(first))
        assertEquals("not shared", store.state.value.draft)
    }

    @Test fun `view links wait for registration and protect pending editors and account boundaries`() = runTest {
        val store = WorkspaceStore(Client(), this)
        val link = ExternalConversation.parse("https://demo/#reminders")!!
        store.links.open(link); runCurrent()
        assertSame(link, store.links.state.value?.link)
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 398), true)
        store.mutes.apply(emptySet()); advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertNull(store.schedule.state.value)
        assertNull(store.links.viewLink(NavigationView("reminders", false)))
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 399), true)
        store.links.open(ExternalConversation.parse("https://elsewhere/#drafts")!!); advanceUntilIdle()
        assertFalse(store.state.value.browsingDrafts)
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        store.schedule.create(DeliveryTarget.Message(first), "work in progress")
        store.links.open(link); advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals("work in progress", store.schedule.state.value?.editing?.content)
        store.schedule.close()
        store.views.apply(Change.Views(emptyList()))
        store.views.edit("narrow/is/alerted")
        store.links.open(workspaceLink("#feed", store.links.origin)!!); advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertNotNull(store.views.state.value.editor)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
    }

    @Test fun `copying a view keeps the complete filter and binds DMs without exposing saved names`() = runTest {
        val store = WorkspaceStore(Client(), this)
        val origin = store.links.origin
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 530), true)
        suspend fun copy(hash: String) = store.links.viewLink(NavigationView(hash, false, "Private name"))?.url()
        for (view in BuiltInView.entries) {
            val url = copy(view.fragment)
            assertEquals("$origin/#${view.fragment}", url)
            assertNotNull(ExternalConversation.parse(url!!))
        }
        assertEquals("$origin/#narrow/channel/20/topic/Inbox.20layout", copy("narrow/channel/20-design/topic/Inbox.20layout"))
        val dm = ExternalConversation.parse(copy("narrow/dm/2,3/-has/link/search/caf.C3.A9")!!)!!
        assertEquals(Search("dm:1,2,3 -has:link café"), dm.search)
        assertTrue(dm.matches(WorkspaceId("https://demo", 1)))
        assertFalse(dm.matches(WorkspaceId("https://demo", 4)))
        store.links.open(workspaceLink("#narrow/dm/2,3-dm", origin)!!)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals("$origin/#narrow/dm/1-dm", copy("narrow/dm/me"))
        for (hash in listOf("narrow/dm/2,2", "narrow/with/0", "narrow/channel/20/with/12", "narrow/is/unknown",
            "narrow/dm/2/dm/3", "narrow/search/is.3Astarred", "drafts/1")) assertNull(hash, copy(hash))
    }

    @Test fun `shared searches preserve scopes and drafts and reject stale levels or different DM accounts`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("unsent"))
        advanceUntilIdle()
        for (hash in listOf("mentions/1", "dm/2,3-dm/search/test")) {
            store.links.open(workspaceLink("#narrow/$hash", store.links.origin)!!)
            advanceUntilIdle()
            assertEquals(Problem.Forbidden, store.links.state.value?.problem)
            assertEquals(Screen.Thread(first), store.state.value.screen)
        }
        assertEquals("${client.webOrigin}/#narrow/near/12/search/foo", store.links.searchLink(Search("near:12 foo"))!!.url())
        assertNull(store.links.searchLink(Search("sender:alex@example.org")))
        assertNull(store.links.searchLink(Search("is:unread with:12")))
        val url = store.links.searchLink(Search("is:unread hello", first))!!.url()
        assertEquals("${client.webOrigin}/#narrow/channel/10/topic/Inbox/is/unread/search/hello", url)
        store.links.open(ExternalConversation.parse(url)!!)
        advanceUntilIdle()
        assertEquals(Screen.Results(Search("channel:10 topic:Inbox is:unread hello")), store.state.value.screen)
        store.dispatch(Action.Seen(store.state.value.messages.map { it.id }))
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        assertEquals("unsent", store.state.value.draft)
    }

    @Test fun `shared moved searches preserve filters and complete fallbacks without requiring a visible original`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val links = store.links
        store.mutes.apply(emptySet())
        fun level(value: Int) = store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = value), true)
        val view = NavigationView("narrow/channel/10-design/topic/Inbox/with/12/-sender/3/search/caf.C3.A9", false, "Private")
        level(270)
        assertNull(links.viewLink(view))
        level(530)
        assertEquals("${links.origin}/#narrow/with/12", links.searchLink(Search("with:12"))!!.url())
        client.fail = true // no message lookup for a complete fallback
        assertEquals("${links.origin}/#narrow/with/12/channel/10/topic/", links.searchLink(Search("channel:10 topic:\"\" with:12"))!!.url())
        val url = links.viewLink(view)!!.url()
        assertEquals("${links.origin}/#narrow/with/12/channel/10/topic/Inbox/-sender/3/search/caf.C3.A9", url)
        val target = ExternalConversation.parse(url)!!
        val query = Search("with:12 channel:10 topic:Inbox -sender:3 café")
        assertEquals(query, target.search)
        assertFalse(query.canMarkRange)
        links.open(target)
        advanceUntilIdle()
        assertEquals(query, (store.state.value.screen as Screen.Results).query)
        assertEquals(first, store.state.value.messages.first().conversation)
        client.pageFor = { feed, _ ->
            assertEquals(Feed.Results(query), feed)
            Page(listOf(Message(12, client.me, second, 0, "café", false)), true)
        }
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertEquals(second, store.state.value.messages.single().conversation)
        level(270)
        links.open(target)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, links.state.value?.problem)
    }

    @Test fun `copying a bare with binds DM identities and rechecks mutes while opening rejects audience changes`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 530), true)
        val chat = Conversation.Direct.of(listOf(Person(2, "Sam")), client.me)
        client.linked = chat
        val copy = store.links.viewLink(NavigationView("narrow/is/unread/with/12", true, "Private"))!!
        val url = copy.url()
        assertEquals("${store.links.origin}/#narrow/with/12/dm/1,2-dm/is/unread", url)
        val link = ExternalConversation.parse(url)!!
        assertFalse(link.matches(WorkspaceId("https://demo", 3)))
        assertFalse(link.matches(WorkspaceId("https://other", 1)))
        val pending = async { runCatching { copy.url() }.exceptionOrNull() }
        runCurrent()
        store.mutes.apply(setOf(2L))
        assertEquals(Problem.Forbidden, (pending.await() as ChatFailure).problem)
        store.links.open(link)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        store.mutes.apply(emptySet())
        client.pageFor = { _, _ -> Page(listOf(Message(12, client.me, chat, 0, "hello", true)), true) }
        for (scope in listOf("", "/dm/1,3-dm", "/channel/10/topic/Inbox")) {
            store.links.open(ExternalConversation.parse("https://demo/#narrow/with/12$scope/is/unread")!!)
            advanceUntilIdle()
            assertEquals(Problem.Forbidden, store.state.value.problem)
            assertTrue(store.state.value.messages.isEmpty())
        }
        store.links.open(link)
        advanceUntilIdle()
        assertEquals(chat, store.state.value.messages.single().conversation)
        assertNull(store.state.value.problem)
        val shared = store.state.value.screen as Screen.Results
        val refined = shared.query.editFilter(null, Term("date", "2025-01-31"))
        client.pageFor = { _, _ -> Page(listOf(Message(12, client.me, first, 0, "hello", true)), true) }
        store.dispatch(Action.Find(refined.text))
        advanceUntilIdle()
        assertEquals(Screen.Results(refined, sharedAudience = setOf(1L, 2L)), store.state.value.screen)
        assertEquals(Problem.Forbidden, store.state.value.problem)
        assertTrue(store.state.value.messages.isEmpty())
    }

    @Test fun `search links wait for account capabilities and never open muted DMs implicitly`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        val search = ExternalConversation.parse("https://demo/#narrow/mentions/1")!!
        store.links.open(search)
        runCurrent()
        assertSame(search, store.links.state.value?.link)
        client.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525), Change.MutedUsers(setOf(2L))))
        advanceUntilIdle()
        val expected = Screen.Results(Search("mentions:1"))
        assertEquals(expected, store.state.value.screen)
        store.links.open(ExternalConversation.parse("https://demo/#narrow/dm/1,2-dm/search/hello")!!)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals(expected, store.state.value.screen)
        store.links.open(ExternalConversation.parse("https://demo/#narrow/is/dm/-dm/1,2-dm")!!)
        advanceUntilIdle()
        assertEquals(Screen.Results(Search("is:dm -dm:1,2")), store.state.value.screen)
        store.links.open(ExternalConversation.parse("https://demo/#narrow/dm/1,2-dm/-dm/1,3-dm")!!)
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        job.cancel()
    }

    @Test fun `external DM links wait for muted accounts and check the active identity on every attempt`() = runTest {
        val client = Client().apply { directory = listOf(me, Person(2, "Sam")) }
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("unsent"))
        val link = ExternalConversation.parse("https://demo/#narrow/dm/1,2-dm")!!
        store.links.open(link)
        runCurrent()
        assertSame(link, store.links.state.value?.link)
        assertEquals(Screen.Thread(first), store.state.value.screen)
        client.updates.emit(setOf(Change.Registered, Change.MutedUsers(setOf(2))))
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.links.state.value?.problem)
        assertEquals("unsent", store.state.value.draft)
        client.updates.emit(setOf(Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        for (url in listOf("https://demo:8443/#narrow/channel/10", "https://demo/#narrow/dm/2,3-dm")) {
            store.links.open(ExternalConversation.parse(url)!!)
            advanceUntilIdle()
            assertEquals(Problem.Forbidden, store.links.state.value?.problem)
            assertEquals(Screen.Thread(first), store.state.value.screen)
        }
        store.links.open(link)
        advanceUntilIdle()
        assertEquals("dm:2", (store.state.value.screen as Screen.Thread).chat.key)
        store.dispatch(Action.Back)
        assertEquals("unsent", store.state.value.draft)
        job.cancel()
    }

    @Test fun `a forged link cannot switch audiences or omit an unavailable DM participant`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        client.linked = Conversation.Direct.of(listOf(Person(2, "Sam")), client.me)
        val dm = ConversationLink.Direct(setOf(1, 2, 3))
        for (link in listOf(dm, ConversationLink.Anchored(2, true, null), ConversationLink.Anchored(2, true, dm))) {
            store.links.open(link)
            advanceUntilIdle()
            assertEquals(Problem.Forbidden, store.links.state.value?.problem)
            assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        }
        store.links.open(ConversationLink.Anchored(2, true, ConversationLink.Direct(setOf(2))))
        advanceUntilIdle()
        assertEquals(Screen.Thread(client.linked, 2), store.state.value.screen)
    }

    private fun Workspace.recentRows(me: Long, emptyTopic: String) = ConversationSummaries(this, me, emptyTopic).search(recentFilter).rows

    @Test fun `Recent lists distinct visible senders by latest activity even in filtered results`() = runTest {
        val me = Person(1, "Alex")
        val older = Person(2, "Old name")
        val latest = Person(2, "Maya")
        val hidden = Person(3, "Hidden")
        val rows = listOf(older, me, hidden, latest, hidden).mapIndexed { i, sender ->
            Message(i + 1L, sender, first, 0, "hello", false)
        }
        val state = Workspace(messages = rows, mutedUsers = setOf(hidden.id))
        val summaries = ConversationSummaries(state, me.id, "")
        assertEquals(listOf(latest, me), summaries.search(RecentFilter()).rows.single().participants)
        assertEquals(listOf(latest, me), summaries.search(RecentFilter(query = "Maya")).complete().single().participants)
        assertTrue(summaries.search(RecentFilter(query = "Hidden")).complete().isEmpty())
    }

    @Test fun `the unread divider belongs to the original conversation boundary even before the loaded page`() {
        val me = Person(1, "Alex")
        val hidden = Person(3, "Hidden")
        val state = Workspace(screen = Screen.Thread(first), mutedUsers = setOf(hidden.id), more = true,
            unreads = Change.Unreads(listOf(UnreadRow(first, 5, 11, 3, 0))),
            messages = listOf(Message(10, hidden, first, 0, "private", true), Message(11, me, first, 0, "hello", true)))
        assertEquals(5L, state.unreadStart())
        assertEquals(11L, state.copy(unreads = null).unreadStart())
        assertNull(state.copy(screen = Screen.Timeline()).unreadStart())
        assertNull(state.copy(more = false, messages = state.messages.take(1)).unreadStart())
    }

    @Test fun `Recent combines participation folder visibility and indexed unread counts without exposing hidden text`() = runTest {
        val me = Person(1, "Alex")
        val sam = Person(2, "Sam")
        val muted = Person(3, "Hidden")
        val dm = Conversation.Direct.of(listOf(sam, muted), me)
        val support = Channel(20, "support")
        val empty = Conversation.Thread(support, "")
        val base = Workspace(messages = listOf(
            Message(1, me, first, 0, "hello", false), Message(2, sam, second, 0, "secret", false, collapsed = true),
            Message(3, muted, first, 0, "private", false), Message(4, sam, dm, 0, "welcome", true),
            Message(5, sam, empty, 0, "goodbye", false)),
            subscriptions = mapOf(10L to Subscription(channel, ChannelOptions(muted = true), folder = 4), 20L to Subscription(support)),
            mutedUsers = setOf(muted.id), topicSettings = TopicSettings().apply(listOf(first.setting(TopicVisibility.Followed))),
            unreads = Change.Unreads(listOf(UnreadRow(first, 1, 1, 1, 0), UnreadRow(second, 2, 2, 1, 1))))
        val summaries = ConversationSummaries(base, me.id, "general chat")
        suspend fun ids(filter: RecentFilter) = summaries.search(filter).complete().map { it.latest.id }
        assertEquals(listOf(5L, 4L, 3L), ids(RecentFilter()))
        assertEquals(listOf(4L, 3L), ids(RecentFilter(RecentTopics.Followed)))
        assertEquals(listOf(3L), ids(RecentFilter(RecentTopics.Followed, includeDirect = false)))
        assertEquals(listOf(3L, 2L), ids(RecentFilter(RecentTopics.All, unread = true)))
        assertEquals(listOf(3L), ids(RecentFilter(folder = RecentFolder(4), unread = true, participated = true, query = "BOX des")))
        assertEquals(listOf(5L), ids(RecentFilter(folder = RecentFolder(null), query = "chat support")))
        assertEquals(listOf(4L), ids(RecentFilter(RecentTopics.Followed, query = "sam")))
        for (word in listOf("Hidden", "private", "secret")) assertTrue(ids(RecentFilter(RecentTopics.All, query = word)).isEmpty())
        val incomplete = base.copy(recentFilter = RecentFilter(unread = true), unreads = Change.Unreads(emptyList(), true))
        assertEquals(dm.key, incomplete.recentRows(me.id, "general chat").single().latest.conversation.key)
    }

    @Test fun `Recent shows warm matches immediately and merges cold previews in activity order without regrouping`() = runTest {
        val me = Person(1, "Alex")
        val sam = Person(2, "Sam")
        val other = Channel(20, "support")
        val original = listOf(
            Message(1, sam, first, 0, "<p>a <b>plan</b></p>", false),
            Message(2, sam, Conversation.Thread(other, "Plan A"), 0, "untouched", false),
            Message(3, me, second, 0, "plan", false),
            Message(4, sam, first, 0, "latest", false),
            Message(5, sam, Conversation.Thread(other, "Help"), 0, "PLAN", false),
            Message(6, me, Conversation.Thread(other, "Workshop"), 0, "warm plan", false),
            Message(7, me, Conversation.Thread(other, "Date"), 0, "plan", true))
        original[5].preview
        var reads = 0
        val source = object : AbstractList<Message>() {
            override val size = original.size
            override fun get(index: Int) = original[index].also { reads++ }
        }
        val summaries = ConversationSummaries(Workspace(messages = source), me.id, "")
        val filter = RecentFilter(query = "plan")
        val initial = summaries.search(filter)
        assertEquals(listOf(6L, 2L), initial.rows.map { it.latest.id })
        assertTrue(initial.searching)
        assertEquals(1, original.count { it.cachedPreview != null })
        val all = initial.complete()
        assertEquals(listOf(7L, 6L, 5L, 4L, 3L, 2L), all.map { it.latest.id })
        assertNull(original[1].cachedPreview)
        val again = summaries.search(filter.copy(query = "Plan", participated = true))
        assertFalse(again.searching)
        assertEquals(listOf(7L, 6L, 3L), again.rows.map { it.latest.id })
        assertSame(all.first().latest, again.rows.first().latest)
        assertEquals(original.size, reads)
    }

    @Test fun `Direct filters skip hidden previews and respect exact participant and unread rules`() = runTest {
        val me = Person(1, "Alex")
        val sam = Person(2, "Sam")
        val pat = Person(3, "Pat")
        val muted = Person(4, "Hidden")
        val group = Conversation.Direct.of(listOf(sam, pat, muted), me)
        val dm = Conversation.Direct.of(listOf(sam), me)
        val hidden = Conversation.Direct.of(listOf(muted), me)
        val rows = listOf(Message(1, muted, group, 0, "private", false),
            Message(2, sam, group, 0, "private", false, collapsed = true),
            Message(3, sam, dm, 0, "<div class='spoiler-block'><div class='spoiler-header'>Details</div><div class='spoiler-content'>private</div></div>", true),
            Message(4, me, hidden, 0, "private", false), Message(5, sam, group, 0, "visible", true))
        val state = Workspace(screen = Screen.Home(Tab.Direct), messages = rows, mutedUsers = setOf(muted.id),
            unreads = Change.Unreads(listOf(UnreadRow(group, 1, 5, 2, 0))))
        val summaries = ConversationSummaries(state, me.id, "", state.inbox(me))
        fun find(text: String) = summaries.search(RecentFilter(query = text))
        assertEquals(listOf(true, false), find("").rows.map { it.unread })
        assertEquals(2, find("Pat").rows.single().count?.count)
        for (text in listOf("Sam Pat", "private", "Hidden")) assertTrue(find(text).complete().isEmpty())
        assertEquals(3L, find("Details").rows.single().latest.id)
        assertEquals(5L, find("visible").rows.single().latest.id)
        assertEquals(listOf(3L, 5L), rows.filter { it.cachedPreview != null }.map { it.id })
    }

    @Test fun `the newest matching reply replaces an earlier warm hit without duplicating its conversation`() = runTest {
        val sam = Person(2, "Sam")
        val warm = Message(10, sam, first, 0, "warm plan", false)
        warm.preview
        val newer = warm.copy(id = 11, html = "<p>${"🚀".repeat(32)} new <b>PLAN</b> for review</p>")
        val latest = warm.copy(id = 12, html = "unrelated")
        val state = Workspace(messages = listOf(warm, newer, latest))
        val summaries = ConversationSummaries(state, 1, "")
        val search = summaries.search(RecentFilter(query = "plan"))
        assertSame(warm, search.rows.single().match?.message)
        val row = search.complete().single()
        assertSame(latest, row.latest)
        val match = row.match!!
        assertSame(newer, match.message)
        assertEquals("PLAN", match.excerpt.substring(match.range))
        assertFalse(match.excerpt.contains('�'))
        assertEquals(match.excerpt, match.excerpt.toByteArray().decodeToString())
        assertTrue(match.excerpt.startsWith("…"))
        assertTrue(match.excerpt.startsWith("…new PLAN"))
        assertNull(summaries.search(RecentFilter(query = "Inbox")).rows.single().match)
        assertSame(latest, summaries.search(RecentFilter(query = "sam")).rows.single().match?.message)
    }

    @Test fun `context requires a matching live chat page even when a parent feed contains the ID`() {
        val cache = WorkspaceCache().apply { clear(registered = true) }
        val selected = Message(10, Person(2, "Sam"), first, 0, "hello", true)
        val page = Page(listOf(selected), true)
        cache.rememberLatest(Feed.Recent, page, cache.revision)
        assertNull(cache.context(selected))
        cache.rememberLatest(Feed.Chat(first), page, cache.revision)
        assertEquals(page, cache.context(selected.copy(unread = false)))
        assertNull(cache.context(selected.copy(html = "edited")))
        assertNull(cache.context(selected.copy(conversation = second)))
        assertNull(cache.context(selected.copy(id = 9)))
        cache.update(listOf(MessageUpdate.Flags(setOf(10), MessageUpdate.Flag.Collapsed, true)))
        assertNull(cache.context(selected))
        cache.clear()
        assertNull(cache.context(selected))
    }

    @Test fun `server hits require a visible matching row and enough preceding conversation history`() {
        val cache = WorkspaceCache().apply { clear(registered = true) }
        val state = Workspace(mutesLoaded = true)
        val rows = (1L..75L).map { Message(it, Person(2, "Sam"), first, 101, "plan", false) }
        val feed = Feed.Chat(first)
        val page = Page(rows, oldest = false)
        val hit = rows[37].copy(match = SearchMatch("<b>plan</b>", null))
        cache.rememberLatest(Feed.Recent, page, cache.revision)
        assertNull(cache.around(hit, state))
        cache.rememberLatest(feed, page, cache.revision)
        assertEquals(page, cache.around(hit, state))
        assertNull(cache.around(rows[36], state))
        assertNull(cache.around(hit, state.copy(mutesLoaded = false)))
        assertNull(cache.around(hit, state.copy(mutedUsers = setOf(2L))))
        assertNull(cache.around(hit.copy(collapsed = true), state))
        assertNull(cache.around(hit.copy(previewsHidden = true), state))
        assertNull(cache.around(hit.copy(html = "revised plan"), state))
        cache.rememberLatest(feed, page.copy(oldest = true, historyLimited = true), cache.revision)
        assertTrue(cache.around(rows.first(), state)!!.historyLimited)
        cache.invalidate(setOf(Change.Disconnected))
        assertNull(cache.around(hit, state))
    }

    @Test fun `search and channel headings open live context without copying search highlights or changing reading policy`() = runTest {
        val client = Client()
        val hit = Message(10, Person(2, "Sam"), first, 101, "plan", true)
        val result = hit.copy(match = SearchMatch("<b>plan</b>", null))
        val rows = listOf(hit.copy(id = 9), hit, hit.copy(id = 11))
        val calls = mutableListOf<Pair<Feed, Position>>()
        client.pageFor = { feed, position ->
            calls += feed to position
            Page(when (feed) {
                is Feed.Results -> listOf(result)
                is Feed.Chat -> rows
                else -> listOf(hit)
            }, true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("draft"))
        for (action in listOf(Action.Find("plan"), Action.OpenFeed(channel))) {
            store.dispatch(action); advanceUntilIdle()
            val before = store.state.value
            if (action is Action.Find) assertNotNull(before.messages.single().match)
            calls.clear()
            store.dispatch(Action.Open(first, hit.id))
            val opened = store.state.value
            assertEquals(Screen.Thread(first, hit.id), opened.screen)
            assertEquals(rows, opened.messages)
            assertFalse(opened.loading || opened.pausedForLink)
            assertEquals("draft", opened.draft)
            advanceUntilIdle()
            assertTrue(calls.isEmpty())
            store.dispatch(Action.Back); advanceUntilIdle()
            assertEquals(before.screen, store.state.value.screen)
            assertEquals(hit.id, store.state.value.feedAnchor)
            if (action is Action.Find) assertNotNull(store.state.value.messages.single().match)
            store.dispatch(Action.Back); advanceUntilIdle()
        }
        store.dispatch(Action.Find("plan")); advanceUntilIdle()
        calls.clear()
        store.dispatch(Action.Open(first, 9)); advanceUntilIdle()
        assertEquals(listOf(Feed.Chat(first) to Position.Around(9)), calls)
        sync.cancelAndJoin()
    }

    @Test fun `a loaded match opens the exact live conversation without a request and protects unread state and drafts`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet()), Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Edit("keep"))
        store.dispatch(Action.Back)
        store.dispatch(Action.FilterRecent(RecentFilter(query = "hello")))
        val before = store.state.value
        val match = ConversationSummaries(before, client.me.id, "").search(before.recentFilter).complete().single().match!!
        val fetches = client.fetches
        val open = Action.OpenMatch(before.visit, match)
        store.dispatch(open)
        assertEquals(Screen.Thread(first, match.message.id), store.state.value.screen)
        assertTrue(store.state.value.pausedForLink)
        assertFalse(store.state.value.loading)
        assertEquals("keep", store.state.value.draft)
        store.dispatch(Action.Seen(listOf(match.message.id)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        store.dispatch(Action.Back)
        assertEquals(before.recentFilter, store.state.value.recentFilter)
        store.dispatch(open)
        assertEquals(before.screen, store.state.value.screen)
        store.dispatch(Action.FilterRecent(RecentFilter(query = "another")))
        store.dispatch(open.copy(visit = store.state.value.visit))
        assertEquals(before.screen, store.state.value.screen)
        assertEquals(fetches, client.fetches)
        sync.cancelAndJoin()
    }

    @Test fun `an uncached Direct hit requests its anchor once and Back restores the query without accepting hidden hits`() = runTest {
        val client = Client()
        val sam = Person(2, "Sam")
        val chat = Conversation.Direct.of(listOf(sam), client.me)
        val message = Message(8, sam, chat, 0, "review", true)
        val calls = mutableListOf<Position>()
        client.pageFor = { feed, position ->
            if (feed is Feed.Chat) {
                assertEquals(chat.key, feed.conversation.key)
                calls.add(position)
            }
            Page(listOf(message), true)
        }
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Select(Tab.Direct))
        advanceUntilIdle()
        store.dispatch(Action.FilterDirect("review"))
        val direct = store.state.value
        val match = ConversationSummaries(direct, client.me.id, "").search(RecentFilter(query = direct.directFilter)).complete().single().match!!
        store.dispatch(Action.OpenMatch(direct.visit, match))
        advanceUntilIdle()
        assertEquals(listOf(Position.Around(8)), calls)
        assertTrue(store.state.value.pausedForLink)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals("review", store.state.value.directFilter)
        store.mutes.apply(setOf(sam.id))
        store.dispatch(Action.OpenMatch(store.state.value.visit, match))
        assertEquals(direct.screen, store.state.value.screen)
        store.dispatch(Action.Select(Tab.Recent))
        assertEquals("", store.state.value.directFilter)
    }

    @Test fun `Recent filter and keyword survive Back and tab switches in one workspace only`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val filter = RecentFilter(query = "inbox", participated = true)
        store.dispatch(Action.FilterRecent(filter))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Back)
        assertEquals(filter, store.state.value.recentFilter)
        store.dispatch(Action.Select(Tab.Direct))
        store.dispatch(Action.FilterRecent(RecentFilter()))
        store.dispatch(Action.Select(Tab.Recent))
        advanceUntilIdle()
        assertEquals(filter, store.state.value.recentFilter)
        assertEquals(RecentFilter(), WorkspaceStore(client, this).state.value.recentFilter)
    }

    @Test fun `Back restores each list position once without carrying it to new visits or accepting stale departures`() = runTest {
        val store = WorkspaceStore(Client(), this)
        store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
        val channels = store.state.value.visit
        val places = BrowserPosition(18, 30)
        val topics = BrowserPosition(64, 82)
        store.dispatch(Action.SelectChannel(channel)); advanceUntilIdle()
        val list = store.state.value.visit
        store.rememberBrowserPosition(channels, places)
        assertNull(store.state.value.browserPosition)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.rememberBrowserPosition(list, topics)
        assertNull(store.state.value.browserPosition)
        store.dispatch(Action.Back)
        assertEquals(topics, store.state.value.browserPosition)
        val again = store.state.value.visit
        store.dispatch(Action.Open(second))
        store.rememberBrowserPosition(again, null)
        store.rememberBrowserPosition(list, topics)
        store.dispatch(Action.Back)
        assertNull(store.state.value.browserPosition)
        store.dispatch(Action.Back)
        assertEquals(places, store.state.value.browserPosition)
        store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
        assertNull(store.state.value.browserPosition)
    }

    @Test fun `Recent and Direct keep the visible conversation when activity changes its rank`() {
        val me = Person(1, "Alex")
        val other = Person(2, "Sam")
        val direct = Conversation.Direct.of(listOf(other), me)
        val place = BrowserPosition(1, 21, direct.key)
        fun row(chat: Conversation) = RecentRow(Message(10, me, chat, 1, "Hello", false), false, null, TopicVisibility.Default)
        assertEquals(1, place.indexIn(listOf(row(first), row(direct))))
        assertEquals(2, place.indexIn(listOf(row(second), row(first), row(direct))))
        assertEquals(0, place.indexIn(listOf(row(direct), row(first))))
        assertEquals(1, place.indexIn(listOf(row(first), row(second))))
    }

    @Test fun `Back keeps paged history and live flags beyond the latest cache limit until invalidation`() = runTest {
        val source = Client()
        val limits = mutableListOf<Int>()
        val client = object : ChatClient by source {
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                if (feed == Feed.Recent) limits += limit
                return source.messages(feed, position, limit)
            }
        }
        val rows = (1L..225L).map { Message(it, client.me, first.copy(topic = "Topic $it"), it, "Hello", false) }
        val changed = rows.toMutableList().apply { set(0, first().copy(starred = true)) }
        source.pageFor = { feed, position ->
            if (feed == Feed.Recent) {
                when (position) {
                    Position.Before(151) -> Page(rows.subList(75, 150), false, newest = false)
                    Position.Before(76) -> Page(rows.take(75), true, newest = false, historyLimited = true)
                    else -> if (limits.last() == 225) Page(changed, true, historyLimited = true) else Page(rows.takeLast(75), false)
                }
            } else Page(rows.take(1), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        repeat(2) { store.dispatch(Action.Older); advanceUntilIdle() }
        limits.clear()
        assertEquals(rows, store.state.value.messages)
        repeat(2) {
            val visit = store.state.value.visit
            store.dispatch(Action.Open(rows.first().conversation)); advanceUntilIdle()
            store.rememberBrowserPosition(visit, BrowserPosition(207, 48))
            store.dispatch(Action.Back)
            assertEquals(rows, store.state.value.messages)
            assertFalse(store.state.value.loading)
            assertEquals(BrowserPosition(207, 48), store.state.value.browserPosition)
            advanceUntilIdle()
            assertTrue(limits.isEmpty())
        }
        store.dispatch(Action.Open(rows.first().conversation)); advanceUntilIdle()
        source.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(
            MessageUpdate.Flags(setOf(1L), MessageUpdate.Flag.Starred, true)))))
        advanceUntilIdle()
        store.dispatch(Action.Back)
        assertEquals(changed, store.state.value.messages)
        assertFalse(store.state.value.loading)
        advanceUntilIdle()
        assertTrue(limits.isEmpty())
        store.dispatch(Action.Open(rows.first().conversation)); advanceUntilIdle()
        source.updates.emit(setOf(Change.History))
        advanceUntilIdle()
        store.dispatch(Action.Back)
        assertEquals(changed, store.state.value.messages)
        advanceUntilIdle()
        assertEquals(listOf(225), limits)
        assertEquals(changed, store.state.value.messages)
        assertTrue(store.state.value.historyLimited)
        sync.cancelAndJoin()
    }

    @Test fun `a paged Direct list reflects confirmations before and after Back and rolls back a failed write`() = runTest {
        val source = Client()
        val client = object : ChatClient by source {
            override suspend fun change(id: Long, change: MessageChange) {
                delay(500)
                if (change == MessageChange.Star(false)) throw ChatFailure(Problem.Forbidden)
            }
        }
        val rows = (1L..225L).map { id ->
            val person = Person(id + 100, "Person $id")
            Message(id, person, Conversation.Direct.of(listOf(person), client.me), id, "Hello", false)
        }
        var fetches = 0
        source.pageFor = { feed, position ->
            when (feed) {
                Feed.Directs -> {
                    fetches++
                    val end = (position as? Position.Before)?.id?.toInt()?.minus(1) ?: rows.size
                    Page(rows.subList(end - 75, end), end == 75, newest = end == rows.size)
                }
                is Feed.Chat -> Page(rows.take(1), true)
                Feed.Recent -> Page(rows.takeLast(1), false)
                else -> error("unexpected feed")
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        store.dispatch(Action.Select(Tab.Direct)); advanceUntilIdle()
        repeat(2) { store.dispatch(Action.Older); advanceUntilIdle() }
        assertEquals(rows, store.state.value.messages)
        val before = fetches
        val open = Action.Open(rows.first().conversation)
        store.dispatch(open); advanceUntilIdle()
        store.dispatch(Action.ChangeMessage(1, MessageChange.Star(true))); advanceUntilIdle()
        store.dispatch(Action.Back)
        assertTrue(store.state.value.messages.first().starred)
        store.dispatch(open); advanceUntilIdle()
        val emoji = Emoji("wave")
        store.dispatch(Action.ChangeMessage(1, MessageChange.React(emoji, true)))
        store.dispatch(Action.Back)
        assertEquals(emoji, store.state.value.messages.first().reactions.single().emoji)
        advanceUntilIdle()
        store.dispatch(open); advanceUntilIdle()
        store.dispatch(Action.ChangeMessage(1, MessageChange.Star(false)))
        store.dispatch(Action.Back)
        assertFalse(store.state.value.messages.first().starred)
        advanceUntilIdle()
        assertTrue(store.state.value.messages.first().starred)
        assertEquals(emoji, store.state.value.messages.first().reactions.single().emoji)
        assertEquals(225, store.state.value.messages.size)
        assertEquals(before, fetches)
        sync.cancelAndJoin()
    }

    @Test fun `new activity survives reads and overlapping subscription refreshes without losing folder choices`() = runTest {
        val source = Client()
        val quiet = Subscription(channel, folder = 1, recentlyActive = false)
        var fetches = 0
        val client = object : ChatClient by source {
            override suspend fun subscriptions(): List<Subscription> {
                fetches++
                delay(100)
                return listOf(quiet)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val always = Change.Preferences(mapOf(Preference.InactiveChannels to Setting.Policy.Always), featureLevel = 323)
        val registered = setOf(Change.Registered, Change.Subscriptions(listOf(quiet)), Change.Unreads(emptyList()), always)
        source.updates.emit(registered); advanceUntilIdle()
        store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
        fun hidden() = store.state.value.inactiveChannelIds(store.preferences.state.value)
        assertEquals(setOf(channel.id), hidden())
        val filter = ChannelFilter().toggleInactive(1)
        store.dispatch(Action.FilterChannels(filter))
        source.updates.emit(setOf(Change.Preferences(mapOf(Preference.InactiveChannels to Setting.Policy.Never)))); advanceUntilIdle()
        assertTrue(hidden().isEmpty())
        source.updates.emit(setOf(always)); advanceUntilIdle()
        assertEquals(setOf(channel.id), hidden())
        assertEquals(filter, store.state.value.channelFilter)
        val before = fetches
        store.dispatch(Action.Refresh); runCurrent()
        val message = Message(201, client.me, first, 1000, "update", true)
        source.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(message))),
            Change.Unreads(listOf(UnreadRevision(listOf(201L)).row(first)))))
        advanceUntilIdle()
        source.updates.emit(setOf(Change.Unreads(emptyList()))); advanceUntilIdle()
        assertTrue(hidden().isEmpty())
        assertEquals(before + 1, fetches)
        store.dispatch(Action.OpenChannel(channel)); advanceUntilIdle()
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals(filter, store.state.value.channelFilter)
        assertTrue(hidden().isEmpty())
        source.updates.emit(registered); advanceUntilIdle()
        assertEquals(setOf(channel.id), hidden())
        assertEquals(filter, store.state.value.channelFilter)
        source.updates.emit(setOf(Change.Subscriptions(emptyList()))); advanceUntilIdle()
        assertTrue(store.state.value.orderedSubscriptions.isEmpty())
        assertTrue(hidden().isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `channel search and folded folders survive navigation but stay local to the current Channels visit`() = runTest {
        val store = WorkspaceStore(Client(), this)
        val filter = ChannelFilter("Design", setOf(1L, 3L), setOf(0L, 2L))
        store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
        store.dispatch(Action.FilterChannels(filter))
        for (action in listOf(Action.SelectChannel(channel), Action.OpenFeed(channel))) {
            store.dispatch(action); advanceUntilIdle()
            store.dispatch(Action.FilterChannels(filter.copy(query = "late")))
            assertEquals(ChannelFilter(), store.state.value.channelFilter)
            store.dispatch(Action.Back); advanceUntilIdle()
            assertEquals(filter, store.state.value.channelFilter)
        }
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(filter, store.state.value.channelFilter)
        store.dispatch(Action.Select(Tab.Recent))
        store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
        assertEquals(ChannelFilter(), store.state.value.channelFilter)
    }

    @Test fun `topic filters retain the local selection across Back and distinguish explicit mutes from channel defaults`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val done = Topic("✔ Project: phase-2", 100)
        val filter = TopicFilter(TopicView.Standard, TopicStatus.Resolved, "2 PROJECT")
        val normal = TopicVisibility.Default
        assertTrue(filter.matches(done, normal, "general chat"))
        assertFalse(filter.matches(done, TopicVisibility.Muted, "general chat"))
        assertFalse(filter.matches(done.copy(name = "Project: phase-2"), normal, "general chat"))
        val followed = filter.copy(view = TopicView.Followed, status = TopicStatus.Unresolved, query = "chat")
        assertTrue(followed.matches(Topic("", 1), TopicVisibility.Followed, "general chat"))
        assertFalse(followed.matches(Topic("", 1), TopicVisibility.Unmuted, "general chat"))
        store.dispatch(Action.OpenChannel(channel))
        store.dispatch(Action.FilterTopics(filter))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.FilterTopics(followed))
        assertEquals(TopicFilter(), store.state.value.topicFilter)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(filter, store.state.value.topicFilter)
        store.dispatch(Action.OpenChannel(Channel(30, "engineering")))
        assertEquals(TopicFilter(), store.state.value.topicFilter)
    }

    @Test fun `topic ranking follows account and channel overrides in lists and both top destinations`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val done = first.toggleResolved()
        val recent = Setting.TopicOrder.Recent
        val resolvedLast = Setting.TopicOrder.ResolvedLast
        val key = Preference.TopicOrder
        val snapshot = Change.Preferences(mapOf(key to resolvedLast, Preference.ChannelView to Setting.ChannelView.TopTopic), featureLevel = 524)
        val preferences = store.preferences
        preferences.apply(snapshot, true)
        preferences.set(key, recent)
        assertNull(preferences.state.value.saving)
        assertNull(preferences.state.value.topicOrder)
        val job = store.startRefreshing()
        store.dispatch(Action.Select(Tab.Channels))
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered, snapshot.copy(featureLevel = 525), Change.UserPolicy(525)))
        advanceUntilIdle()
        client.channelTopics = listOf(Topic(done.topic, 15), Topic("", 4), Topic(second.topic, 8), Topic("✔ Previous", 9))
        val order = store.state.value.topicOrder(channel, preferences.state.value)
        assertEquals(listOf(second.topic, "", done.topic, "✔ Previous"), client.channelTopics.orderedBy(order).map { it.name })
        store.dispatch(Action.SelectChannel(channel))
        advanceUntilIdle()
        assertEquals(Screen.Thread(second), store.state.value.screen)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        client.unreadPages = mapOf(Position.Latest to Page(listOf(Message(8, client.me, second, 0, "hello", true),
            Message(15, client.me, done, 0, "done", true)), true))
        preferences.apply(Change.Preferences(mapOf(Preference.ChannelView to Setting.ChannelView.TopUnread)), false)
        store.dispatch(Action.SelectChannel(channel))
        advanceUntilIdle()
        assertEquals(Screen.Thread(second, 8), store.state.value.screen)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        store.channels.options(channel)
        advanceUntilIdle()
        store.channels.editOptions(ChannelOptions(topicOrder = recent))
        store.channels.saveOptions()
        advanceUntilIdle()
        assertEquals(resolvedLast, preferences.state.value.topicOrder)
        assertEquals(recent, store.state.value.topicOrder(channel, preferences.state.value))
        store.dispatch(Action.SelectChannel(channel))
        advanceUntilIdle()
        assertEquals(Screen.Thread(done, 15), store.state.value.screen)
        job.cancel()
    }

    @Test fun `channel color previews cancel locally and survive a failed save until explicit retry`() = runTest {
        val custom = ChannelOptions(color = "#6996Cf", pinned = true)
        var saved = Subscription(channel, custom)
        val writes = mutableListOf<ChannelOptions>()
        val client = object : ChatClient by Client() {
            override suspend fun subscriptions() = listOf(saved)
            override suspend fun updateOptions(original: Subscription, options: ChannelOptions) {
                writes += options
                if (writes.size == 1) throw ChatFailure(Problem.Server)
                saved = original.copy(options = options)
            }
        }
        val store = WorkspaceStore(client, this)
        val channels = store.channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Options
        val picked = custom.copy(color = "#4f8de4")
        channels.options(channel)
        advanceUntilIdle()
        channels.editOptions(picked)
        channels.back()
        assertNull(channels.state.value)
        channels.options(channel)
        advanceUntilIdle()
        assertEquals(custom, panel().input)
        assertTrue(writes.isEmpty())
        channels.editOptions(picked)
        channels.saveOptions()
        channels.editOptions(custom)
        channels.saveOptions()
        channels.back()
        assertTrue(channels.state.value!!.busy)
        advanceUntilIdle()
        assertEquals(listOf(picked), writes)
        assertEquals(Problem.Server, channels.state.value!!.problem)
        assertEquals(picked, panel().input)
        assertEquals(custom, saved.options)
        channels.saveOptions()
        advanceUntilIdle()
        assertNull(channels.state.value)
        assertEquals(listOf(picked, picked), writes)
        assertEquals(picked, store.state.value.subscriptions[channel.id]?.options)
    }

    @Test fun `channel notification reset is staged, preserves inheritance and rechecks defaults before saving`() = runTest {
        val original = ChannelOptions(pinned = true, muted = true, color = "#998877", topicOrder = Setting.TopicOrder.ResolvedLast,
            alerts = mapOf(ChannelAlert.Email to true, ChannelAlert.Push to true))
        var saved = Subscription(channel, original)
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun subscriptions() = listOf(saved)
            override suspend fun updateOptions(original: Subscription, options: ChannelOptions) {
                writes++
                saved = original.copy(options = options)
                throw ChatFailure(Problem.Server) // server committed, response lost
            }
        }
        val store = WorkspaceStore(client, this)
        val settings = store.preferences
        settings.apply(Change.Preferences(mapOf(Preference.ChannelEmail to Setting.Toggle(false), Preference.ChannelPush to Setting.Toggle(false),
            Preference.ChannelSound to Setting.Toggle(true)), NotificationOptions(emptyList(), push = false, digest = true, cloud = true)), true)
        val channels = store.channels
        fun panel() = channels.state.value!!.panel as ChannelPanel.Options
        fun reset() = channels.resetNotifications(panel(), settings.state.value.channelDefaults)
        channels.options(channel)
        advanceUntilIdle()
        channels.editOptions(original.copy(alerts = original.alerts + (ChannelAlert.Sound to false)))
        reset()
        assertEquals(original.copy(muted = false, alerts = original.alerts + (ChannelAlert.Email to false)), panel().input)
        assertEquals(original, saved.options)
        settings.apply(Change.Preferences(mapOf(Preference.ChannelEmail to Setting.Toggle(true))), false)
        channels.saveOptions()
        advanceUntilIdle()
        assertTrue(panel().changed)
        assertEquals(original, panel().input)
        assertEquals(0, writes)
        reset()
        saved = saved.copy(recentlyActive = true) // activity alone does not invalidate the reviewed settings
        channels.saveOptions()
        channels.saveOptions()
        advanceUntilIdle()
        assertEquals(1, writes)
        assertNull(channels.state.value)
        assertEquals(original.copy(muted = false), store.state.value.subscriptions[channel.id]?.options)
        assertEquals(true, store.state.value.subscriptions[channel.id]?.recentlyActive)
        assertTrue(saved.options.differences(settings.state.value.channelDefaults).isEmpty())
        settings.apply(Change.Preferences(mapOf(Preference.ChannelEmail to Setting.Toggle(false), Preference.ChannelSound to Setting.Toggle(false))), false)
        assertEquals(listOf(ChannelAlert.Email), saved.options.differences(settings.state.value.channelDefaults))
    }

    @Test fun `remote channel changes block stale alert resets and merge independent edits`() = runTest {
        var saved = Subscription(channel, ChannelOptions(muted = true, alerts = mapOf(ChannelAlert.Sound to true)))
        var writes = 0
        val client = object : ChatClient by Client() {
            override suspend fun subscriptions() = listOf(saved)
            override suspend fun updateOptions(original: Subscription, options: ChannelOptions) { writes++ }
        }
        val store = WorkspaceStore(client, this)
        store.preferences.apply(Change.Preferences(mapOf(Preference.ChannelSound to Setting.Toggle(false))), true)
        val channels = store.channels
        channels.options(channel)
        advanceUntilIdle()
        fun panel() = channels.state.value!!.panel as ChannelPanel.Options
        channels.resetNotifications(panel(), store.preferences.state.value.channelDefaults)
        channels.editOptions(panel().input.copy(pinned = true))
        saved = saved.copy(options = saved.options.copy(color = "#776655", alerts = emptyMap()))
        channels.saveOptions()
        advanceUntilIdle()
        assertEquals(0, writes)
        assertEquals(saved.options.copy(pinned = true), panel().input)
        assertTrue(panel().changed)
        assertEquals(saved, store.state.value.subscriptions[channel.id])
        channels.back()
        assertNull(channels.state.value)
    }

    @Test fun `channel navigation supports only server choices and explicit destinations bypass the default`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val key = Preference.ChannelView
        val settings = store.preferences
        val initial = Change.Preferences(mapOf(key to Setting.ChannelView.TopTopic), featureLevel = 382)
        settings.apply(initial, true)
        settings.set(key, Setting.ChannelView.Topics)
        assertNull(settings.state.value.saving)
        settings.apply(initial.copy(featureLevel = 383), true)
        settings.set(key, Setting.ChannelView.TopUnread)
        assertNull(settings.state.value.saving)
        settings.set(key, Setting.ChannelView.Topics)
        advanceUntilIdle()
        store.dispatch(Action.SelectChannel(channel))
        assertEquals(Screen.Topics(channel), store.state.value.screen)
        settings.apply(Change.Preferences(mapOf(key to Setting.ChannelView.Feed)), false)
        assertEquals(383, settings.state.value.featureLevel)
        store.dispatch(Action.SelectChannel(channel))
        assertEquals(Screen.Timeline(channel), store.state.value.screen)
        store.dispatch(Action.OpenChannel(channel))
        assertEquals(Screen.Topics(channel), store.state.value.screen)
        settings.apply(initial, true)
        client.channelTopics = emptyList()
        store.dispatch(Action.SelectChannel(channel))
        advanceUntilIdle()
        assertEquals(Screen.Timeline(channel), store.state.value.screen)
    }

    @Test fun `topic completion and channel navigation share a live list including arrivals during lookup`() = runTest {
        val base = Client()
        var loads = 0
        val client = object : ChatClient by base {
            override suspend fun topics(channel: Channel): List<Topic> {
                loads++
                val rows = base.channelTopics
                delay(500)
                return rows
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(base.subscriptions())))
        advanceUntilIdle()
        val suggestions = store.searchSuggestions
        val source = SearchSource.Topics(channel)
        suggestions.show(source); advanceTimeBy(200)
        suspend fun deliver(chat: Conversation.Thread, id: Long) {
            val arrival = MessageUpdate.New(Message(id, base.me, chat, 100, "Hello", false))
            base.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(arrival))))
            advanceUntilIdle()
        }
        deliver(second, 4)
        assertEquals(Topic(second.topic, 4), suggestions.state.value.topics.first())
        deliver(first, 5)
        assertEquals(Topic(first.topic, 5), suggestions.state.value.topics.first())
        base.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(
            MessageUpdate.Flags(setOf(5), MessageUpdate.Flag.Starred, true)))))
        advanceUntilIdle()
        suggestions.show(null); suggestions.show(source)
        assertFalse(suggestions.state.value.loading)
        assertEquals(2, suggestions.state.value.topics.size)
        store.preferences.apply(Change.Preferences(mapOf(Preference.ChannelView to Setting.ChannelView.TopTopic), featureLevel = 401), true)
        store.dispatch(Action.SelectChannel(channel)); advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        store.dispatch(Action.OpenChannel(channel))
        assertFalse(store.state.value.loading)
        assertEquals(2, store.state.value.topics.size)
        assertEquals(1, loads)
        store.dispatch(Action.Back)
        suggestions.show(source)
        base.channelTopics = listOf(Topic("Moved", 5))
        base.updates.emit(setOf(Change.History)); advanceUntilIdle()
        assertEquals(base.channelTopics, suggestions.state.value.topics)
        assertEquals(2, loads)
        base.updates.emit(setOf(Change.Disconnected)); runCurrent()
        assertTrue(suggestions.state.value.topics.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `draft destinations and navigation share live topics but restricted transfers still check the server`() = runTest {
        val source = Client()
        var loads = 0
        val restricted = Subscription(channel, posting = PostingRules(create = GroupPermission(emptySet(), emptySet())))
        val client = object : ChatClient by source {
            override suspend fun subscriptions() = listOf(restricted)
            override suspend fun topics(channel: Channel): List<Topic> {
                loads++
                val rows = source.channelTopics
                delay(200)
                return rows
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("draft")); advanceUntilIdle()
        val picker = store.quotes
        fun panel() = requireNotNull(picker.state.value)
        picker.moveDraft(); picker.channel(channel); runCurrent()
        assertTrue(panel().busy)
        suspend fun deliver(name: String, id: Long) {
            val row = Message(id, source.me, second.copy(topic = name), 12, "Hello", false)
            source.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(row)))))
            advanceUntilIdle()
        }
        deliver(second.topic, 8)
        assertEquals(PostingIssue.RepliesOnly, panel().posting)
        assertEquals(Topic(second.topic, 8), panel().topics.first())
        deliver("Typography", 9)
        assertEquals(2, panel().topics.size)
        picker.reviewTopic("New topic")
        assertEquals(QuoteStep.Topic, panel().step)
        picker.reviewTopic(second.topic)
        val review = panel()
        deliver("TYPOGRAPHY", 10)
        assertSame(review, panel())
        assertEquals(second, panel().destination)
        picker.back()
        assertFalse(panel().busy)
        assertEquals(Topic("TYPOGRAPHY", 10), panel().topics.first())
        picker.close()
        store.dispatch(Action.OpenChannel(channel))
        assertFalse(store.state.value.loading)
        assertEquals(Topic("TYPOGRAPHY", 10), store.state.value.topics.first())
        store.dispatch(Action.Back); advanceUntilIdle()
        picker.moveDraft(); picker.channel(channel)
        assertFalse(panel().busy)
        assertEquals(1, loads)
        picker.reviewTopic(second.topic)
        picker.confirmMove(panel()); advanceUntilIdle()
        assertEquals(2, loads)
        assertEquals(Problem.QuoteUnavailable, panel().problem)
        picker.back(); advanceUntilIdle()
        assertEquals(3, loads)
        assertEquals(source.channelTopics, panel().topics)
        assertEquals("draft", store.state.value.draft)
        assertEquals(0, source.sends)
        sync.cancelAndJoin()
    }

    @Test fun `the topic picker discards old lists and late results after a move disconnect or lost subscription`() = runTest {
        val source = Client()
        val client = object : ChatClient by source {
            override suspend fun topics(channel: Channel): List<Topic> {
                val rows = source.channelTopics
                withContext(NonCancellable) { delay(100) }
                return rows
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val registered = setOf(Change.Registered, Change.Subscriptions(client.subscriptions()))
        source.updates.emit(registered); advanceUntilIdle()
        store.share("draft")
        val picker = store.quotes
        fun panel() = requireNotNull(picker.state.value)
        picker.channel(channel); runCurrent()
        source.channelTopics = listOf(Topic("Moved", 4))
        source.updates.emit(setOf(Change.History)); advanceUntilIdle()
        assertEquals(source.channelTopics, panel().topics)
        source.updates.emit(setOf(Change.Disconnected)); runCurrent()
        assertTrue(panel().topics.isEmpty())
        assertEquals(Problem.Network, panel().problem)
        source.updates.emit(registered); runCurrent()
        source.updates.emit(setOf(Change.Subscriptions(emptyList()))); advanceUntilIdle()
        assertTrue(panel().topics.isEmpty())
        assertEquals(Problem.QuoteUnavailable, panel().problem)
        picker.reviewTopic(first.topic)
        assertEquals(QuoteStep.Topic, panel().step)
        source.updates.emit(registered); runCurrent()
        source.updates.emit(setOf(Change.Disconnected, Change.AccessDenied)); advanceUntilIdle()
        assertNull(picker.state.value)
        sync.cancelAndJoin()
    }

    @Test fun `late topic responses cannot restore a previous subscription or expose suggestions after access loss`() = runTest {
        val base = Client()
        var loads = 0
        val client = object : ChatClient by base {
            override suspend fun topics(channel: Channel): List<Topic> {
                val previous = base.channelTopics
                loads++
                withContext(NonCancellable) { delay(300) }
                return previous
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(base.subscriptions())))
        advanceUntilIdle()
        val source = SearchSource.Topics(channel)
        val suggestions = store.searchSuggestions
        suggestions.show(source); advanceTimeBy(150)
        base.channelTopics = listOf(Topic(second.topic, 12))
        base.updates.emit(setOf(Change.Subscriptions(base.subscriptions())))
        advanceTimeBy(280)
        assertTrue(suggestions.state.value.loading)
        assertTrue(suggestions.state.value.topics.isEmpty())
        advanceUntilIdle()
        assertEquals(base.channelTopics, suggestions.state.value.topics)
        assertEquals(2, loads)
        base.updates.emit(setOf(Change.Channels)); advanceTimeBy(150)
        base.updates.emit(setOf(Change.AccessDenied)); advanceUntilIdle()
        assertEquals(SearchData(source, problem = Problem.Forbidden), suggestions.state.value)
        assertEquals(3, loads)
        sync.cancelAndJoin()
    }

    @Test fun `top unread uses the live first ID and projected reads but falls back for partial or stale indexes`() = runTest {
        val base = Client()
        base.channelTopics = listOf(Topic(first.topic, 11), Topic(second.topic, 7))
        var topics = 0
        var searches = 0
        val client = object : ChatClient by base {
            override suspend fun topics(channel: Channel) = base.topics(channel).also { topics++ }
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                if (feed is Feed.Results) {
                    searches++
                    return Page(listOf(Message(6, base.me, second, 0, "Fallback", true)), true)
                }
                return base.messages(feed, position, limit)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val counts = Change.Unreads(listOf(UnreadRevision(listOf(7)).row(second), UnreadRevision(listOf(3)).row(first)))
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(base.subscriptions()), counts, Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        store.preferences.apply(Change.Preferences(mapOf(Preference.ChannelView to Setting.ChannelView.TopUnread), featureLevel = 401), true)
        store.dispatch(Action.Select(Tab.Channels)); store.dispatch(Action.SelectChannel(channel)); advanceUntilIdle()
        assertEquals(Screen.Thread(first, 3), store.state.value.screen)
        store.dispatch(Action.Seen(listOf(3)))
        store.dispatch(Action.Back); store.dispatch(Action.SelectChannel(channel)); runCurrent()
        assertTrue(base.read.isEmpty())
        assertEquals(Screen.Thread(second, 7), store.state.value.screen)
        advanceUntilIdle()
        base.updates.emit(setOf(Change.Visibility(listOf(second.setting(TopicVisibility.Muted)))))
        runCurrent()
        store.dispatch(Action.Back); store.dispatch(Action.SelectChannel(channel)); advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertEquals(1, topics)
        assertEquals(0, searches)
        base.updates.emit(setOf(counts.copy(incomplete = true), Change.Visibility(listOf(second.setting(TopicVisibility.Default)))))
        runCurrent()
        store.dispatch(Action.Back); store.dispatch(Action.SelectChannel(channel)); advanceUntilIdle()
        assertEquals(Screen.Thread(second, 6), store.state.value.screen)
        assertEquals(1, searches)
        base.updates.emit(setOf(counts)); runCurrent()
        base.updates.emit(setOf(Change.Disconnected)); runCurrent()
        store.dispatch(Action.Back); store.dispatch(Action.SelectChannel(channel)); advanceUntilIdle()
        assertEquals(Screen.Thread(second, 6), store.state.value.screen)
        assertEquals(2, searches)
        assertEquals(2, topics)
        sync.cancelAndJoin()
    }

    @Test fun `unread navigation needs subscriptions and unread membership from the same queue`() {
        val cache = WorkspaceCache()
        val counts = Change.Unreads(listOf(UnreadRevision(listOf(3)).row(first)))
        val subscriptions = Change.Subscriptions(listOf(Subscription(channel)))
        cache.invalidate(setOf(Change.Registered, subscriptions, counts))
        assertTrue(cache.indexedUnreads)
        cache.invalidate(setOf(Change.Registered, counts))
        assertFalse(cache.indexedUnreads)
        cache.invalidate(setOf(subscriptions, counts))
        assertTrue(cache.indexedUnreads)
        cache.invalidate(setOf(Change.History, Change.MessageUpdates(listOf(
            MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Read, true)))))
        assertFalse(cache.indexedUnreads)
        cache.invalidate(setOf(counts))
        assertTrue(cache.indexedUnreads)
        cache.invalidate(setOf(Change.AccessDenied, counts))
        assertFalse(cache.indexedUnreads)
    }

    @Test fun `top unread ranks across pages, skips muted topics, falls back and cancels stale navigation`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Select(Tab.Channels))
        advanceUntilIdle()
        client.channelTopics = listOf(Topic(second.topic, 7), Topic(first.topic, 11))
        val row = Message(7, client.me, second, 0, "hello", true)
        client.unreadPages = mapOf(Position.Latest to Page(listOf(row), false),
            Position.Before(7) to Page(listOf(row.copy(id = 1, conversation = first), row.copy(id = 3, conversation = first)), true))
        store.preferences.apply(Change.Preferences(mapOf(Preference.ChannelView to Setting.ChannelView.TopUnread), featureLevel = 401), true)
        store.dispatch(Action.SelectChannel(channel))
        advanceUntilIdle()
        assertEquals(Screen.Thread(first, 1), store.state.value.screen)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Channels), store.state.value.screen)
        store.dispatch(Action.SelectChannel(channel))
        runCurrent()
        client.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        assertEquals(Screen.Thread(second, 7), store.state.value.screen)
        store.dispatch(Action.Back)
        client.unreadPages = mapOf(Position.Latest to Page(emptyList(), true))
        store.dispatch(Action.SelectChannel(channel))
        advanceUntilIdle()
        assertEquals(Screen.Thread(second), store.state.value.screen)
        store.dispatch(Action.Back)
        store.dispatch(Action.SelectChannel(channel))
        runCurrent()
        store.dispatch(Action.Select(Tab.Direct))
        advanceUntilIdle()
        assertEquals(Screen.Home(Tab.Direct), store.state.value.screen)
        job.cancel()
    }

    @Test fun `channel feed keeps raw cursors while hiding explicitly muted topics and their files`() {
        val sender = Person(2, "Sam")
        val image = """<a href="/user_uploads/1/a/hidden.png">Image</a>"""
        val row = Message(1, sender, first, 0, image, true)
        val dm = Conversation.Direct.of(listOf(sender), Client().me)
        val state = Workspace(screen = Screen.Timeline(channel), messages = listOf(row, row.copy(id = 2, conversation = second),
            row.copy(id = 3, conversation = dm)), mutedUsers = setOf(sender.id),
            topicSettings = TopicSettings().apply(listOf(first.setting(TopicVisibility.Muted))), subscriptions = mapOf(channel.id to Subscription(channel, ChannelOptions(muted = true))))
        assertEquals(Feed.ChannelHistory(channel), state.feed)
        assertEquals(listOf(2L), state.transcriptMessages().map { it.id })
        assertEquals(1L, state.messages.first().id)
        val combined = state.copy(screen = Screen.Timeline())
        assertTrue(combined.transcriptMessages().isEmpty())
        val follow = TopicSettings().apply(listOf(second.setting(TopicVisibility.Followed)))
        assertEquals(listOf(2L), combined.copy(topicSettings = follow).transcriptMessages().map { it.id })
        val hidden = state.copy(mutedUsers = emptySet(), messages = listOf(row))
        assertTrue(hidden.gallery("example.org").isEmpty())
        assertEquals("hidden.png", hidden.copy(topicSettings = TopicSettings()).gallery("example.org").single().name)
    }

    @Test fun `feed restores the tapped message and drafts but explicit unread exits stacked transcripts`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Muted)))))
        runCurrent()
        store.dispatch(Action.Seen(listOf(3)))
        store.dispatch(Action.Older)
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        assertTrue(store.state.value.transcriptMessages().isEmpty())
        client.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Default)))))
        runCurrent()
        assertEquals(1L, store.state.value.transcriptMessages().first().id)
        store.dispatch(Action.Open(first, 3))
        assertEquals("draft", store.state.value.draft)
        store.dispatch(Action.Back)
        assertEquals(3L, store.state.value.feedAnchor)
        store.dispatch(Action.Seen(listOf(3)))
        store.dispatch(Action.ChangeMessage(3, MessageChange.Unread))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        store.openView(NavigationView("feed", true))
        advanceUntilIdle()
        assertEquals(Feed.Results(Search("in:home")), store.state.value.feed)
        client.newest = 4
        client.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Unmuted)))))
        advanceUntilIdle()
        assertEquals(4L, store.state.value.messages.last().id)
        job.cancel()
    }

    @Test fun `lookup shares live pages both ways and keeps Recent current while reading a DM`() = runTest {
        val client = Client()
        val sam = Person(2, "Sam")
        val dm = Conversation.Direct.of(listOf(sam), client.me)
        val hit = Message(10, sam, dm, 101, "reference", true)
        val topic = hit.copy(id = 9, conversation = first)
        val calls = mutableListOf<Feed>()
        client.pageFor = { feed, position ->
            calls += feed
            assertEquals(Position.Latest, position)
            delay(100)
            when (feed) {
                Feed.Recent -> Page(listOf(topic, hit), false)
                Feed.Chat(first) -> Page(listOf(topic), false)
                Feed.Chat(dm) -> Page(listOf(hit.copy(id = 1), hit), true, historyLimited = true)
                else -> error("unexpected feed")
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("reply")); advanceUntilIdle()
        val lookup = store.lookup
        fun page() = requireNotNull(lookup.state.value)
        fun ids() = page().messages.map { it.id }
        calls.clear()
        lookup.open()
        assertFalse(page().loading)
        assertTrue(page().more)
        val position = LookupPosition(topic.id, 38)
        lookup.read(hit, position)
        assertEquals(listOf(10L), ids())
        assertTrue(page().loading)
        runCurrent()
        val arrival = MessageUpdate.New(hit.copy(id = 11))
        val collapse = MessageUpdate.Flags(setOf(1, 10), MessageUpdate.Flag.Collapsed, true)
        val batch = setOf(Change.NewMessage, Change.History, Change.MessageUpdates(listOf(arrival, collapse)))
        client.updates.emit(batch); runCurrent()
        assertEquals(listOf(10L, 11L), ids())
        advanceUntilIdle()
        assertEquals(listOf(1L, 10L, 11L), ids())
        assertTrue(page().messages.take(2).all { it.collapsed })
        assertTrue(page().limited)
        val settled = page()
        val conversation = store.state.value.messages
        client.updates.emit(batch); advanceUntilIdle()
        val unrelated = MessageUpdate.Flags(setOf(5), MessageUpdate.Flag.Read, true)
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(unrelated)))); advanceUntilIdle()
        assertSame(settled, page())
        assertSame(conversation, store.state.value.messages)
        lookup.back()
        assertFalse(page().loading)
        assertEquals(listOf(9L, 10L, 11L), ids())
        assertTrue(page().messages[1].collapsed)
        assertEquals(position, page().returnTo)
        assertEquals(1, position.indexIn(page().visible(store.state.value)))
        repeat(3) {
            lookup.read(page().messages.last())
            assertFalse(page().loading)
            assertTrue(page().limited)
            assertEquals(listOf(1L, 10L, 11L), ids())
            lookup.close(); lookup.open()
            assertFalse(page().loading)
        }
        assertEquals("reply", store.state.value.draft)
        assertTrue(client.read.isEmpty())
        lookup.close()
        store.dispatch(Action.Open(dm)); advanceUntilIdle()
        assertEquals(listOf(1L, 10L, 11L), store.state.value.messages.map { it.id })
        assertTrue(store.state.value.historyLimited)
        assertEquals(listOf<Feed>(Feed.Chat(dm)), calls)
        sync.cancelAndJoin()
    }

    @Test fun `lookup reuses exact DM context for a highlighted result and refreshes around the original ID`() = runTest {
        val client = Client()
        val sam = Person(2, "Sam")
        val dm = Conversation.Direct.of(listOf(sam), client.me)
        val hit = Message(10, sam, dm, 101, "reference", true)
        val result = hit.copy(match = SearchMatch("<b>reference</b>", null))
        val calls = mutableListOf<Pair<Feed, Position>>()
        client.pageFor = { feed, position ->
            calls += feed to position
            when (feed) {
                is Feed.Results -> Page(listOf(result), true)
                Feed.Chat(dm) -> Page(listOf(hit, hit.copy(id = 11)), true, historyLimited = true)
                else -> Page(listOf(hit.copy(id = 9, conversation = first)), true)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.dispatch(Action.Open(dm)); advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("draft"))
        val lookup = store.lookup
        fun page() = requireNotNull(lookup.state.value)
        val query = Search("reference")
        calls.clear()
        lookup.open(); lookup.search(query); advanceUntilIdle()
        lookup.read(result, LookupPosition(hit.id, 26))
        assertFalse(page().loading || page().more || page().newer)
        assertTrue(page().limited)
        assertEquals(Position.Around(hit.id), page().position)
        assertEquals(hit.id, page().anchor)
        assertSame(hit, page().messages.first())
        advanceUntilIdle()
        assertEquals(listOf(Feed.Results(query) to Position.Latest), calls)
        lookup.refresh(); advanceUntilIdle()
        assertEquals(Feed.Chat(dm) to Position.Around(hit.id), calls.last())
        lookup.back()
        assertSame(result, page().messages.single())
        assertEquals(LookupPosition(hit.id, 26), page().returnTo)
        assertEquals("draft", store.state.value.draft)
        assertEquals(Feed.Chat(first), store.state.value.feed)
        assertTrue(client.read.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `lookup bypasses latest pages for searches changed hits refresh and disconnected reads`() = runTest {
        val client = Client()
        val hit = Message(10, client.me, first, 101, "reference", true)
        val calls = mutableListOf<Pair<Feed, Position>>()
        val query = Search("reference")
        var deny = false
        client.pageFor = { feed, position ->
            calls += feed to position
            if (deny) throw ChatFailure(Problem.Forbidden)
            Page(listOf(when {
                feed is Feed.Results -> hit.copy(html = "updated reference")
                position is Position.Around -> hit.copy(html = "context")
                else -> hit
            }), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(client.subscriptions())))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val lookup = store.lookup
        fun page() = requireNotNull(lookup.state.value)
        calls.clear()
        lookup.open(); lookup.read(hit)
        assertFalse(page().loading)
        lookup.search(query); advanceUntilIdle()
        lookup.read(page().messages.single()); advanceUntilIdle()
        assertEquals("context", page().messages.single().html)
        lookup.back(); lookup.back()
        assertFalse(page().loading)
        lookup.read(page().messages.single())
        assertEquals("reference", page().messages.single().html)
        lookup.refresh(); advanceUntilIdle()
        assertEquals(listOf(Feed.Results(query) to Position.Latest, Feed.Chat(first) to Position.Around(10),
            Feed.Chat(first) to Position.Latest), calls)
        deny = true
        lookup.refresh(); advanceUntilIdle()
        assertEquals(Problem.Forbidden, page().problem)
        assertTrue(page().messages.isEmpty())
        lookup.back()
        assertNull(lookup.state.value)
        deny = false
        lookup.open()
        assertTrue(page().loading)
        advanceUntilIdle()
        lookup.close(); lookup.open()
        assertFalse(page().loading)
        client.updates.emit(setOf(Change.Disconnected)); advanceUntilIdle()
        lookup.close(); lookup.open()
        assertTrue(page().messages.isEmpty())
        assertTrue(page().loading)
        advanceUntilIdle()
        assertEquals(2, calls.count { it.first == Feed.Recent })
        sync.cancelAndJoin()
    }

    @Test fun `lookup waits for an anchor and rejects late pages after access changes`() = runTest {
        val client = Client()
        val hit = Message(10, client.me, second, 101, "reference", false)
        val query = Search("reference")
        var fetches = 0
        client.pageFor = { feed, position -> when (feed) {
            Feed.Chat(first) -> Page(listOf(hit.copy(conversation = first)), true)
            Feed.Chat(second) -> {
                val generation = ++fetches
                withContext(NonCancellable) { delay(300) }
                Page(listOf(hit.copy(html = "generation $generation")), false, newest = position == Position.Latest)
            }
            else -> Page(listOf(hit), true)
        } }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        val registered = setOf(Change.Registered, Change.Subscriptions(client.subscriptions()))
        client.updates.emit(registered); advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val lookup = store.lookup
        fun page() = requireNotNull(lookup.state.value)
        lookup.open(); lookup.search(query); advanceUntilIdle()
        lookup.read(hit); runCurrent()
        val arrival = MessageUpdate.New(hit.copy(id = 100))
        client.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(arrival)))); runCurrent()
        assertTrue(page().messages.isEmpty())
        advanceUntilIdle()
        assertTrue(page().newer)
        assertEquals(10L, page().anchor)
        assertEquals(10L, page().messages.single().id)
        lookup.close(); lookup.open(); lookup.read(page().messages.last()); runCurrent()
        assertTrue(page().loading)
        client.updates.emit(registered); runCurrent()
        assertTrue(page().messages.isEmpty())
        advanceUntilIdle()
        assertEquals("generation 3", page().messages.single().html)
        lookup.back(); advanceUntilIdle()
        lookup.read(page().messages.single())
        assertFalse(page().loading)
        assertEquals("generation 3", page().messages.single().html)
        lookup.refresh(); runCurrent()
        client.updates.emit(setOf(Change.Disconnected, Change.AccessDenied)); advanceUntilIdle()
        assertNull(lookup.state.value)
        sync.cancelAndJoin()
    }

    @Test fun `reading another DM while writing preserves both drafts and only sends to the displayed destination`() = runTest {
        val source = Client()
        val person = Person(2, "Sam")
        val dm = Conversation.Direct.of(listOf(person), source.me)
        val hit = Message(10, person, dm, 0, "reference", true)
        val original = Message(3, person, first, 0, "original", true)
        source.pageFor = { feed, _ -> Page(listOf(if (feed == Feed.Chat(first)) original else hit), true) }
        val sent = mutableListOf<Pair<Conversation, String>>()
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID): Long {
                sent += to to text
                return 11
            }
        }, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(dm))
        store.dispatch(Action.Edit("private"))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("reply"))
        advanceUntilIdle()
        val before = store.state.value
        store.lookup.open()
        advanceUntilIdle()
        store.lookup.read(hit)
        advanceUntilIdle()
        assertEquals(Feed.Chat(dm), store.lookup.state.value?.feed)
        assertEquals(before, store.state.value)
        store.dispatch(Action.Seen(listOf(3, 10)))
        store.dispatch(Action.Edit("reply with reference"))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertTrue(source.read.isEmpty())
        assertEquals(listOf(first to "reply with reference"), sent)
        assertNull(store.lookup.state.value)
        assertEquals(11L, store.state.value.sentId)
        store.dispatch(Action.Back)
        assertEquals(Screen.Thread(dm), store.state.value.screen)
        assertEquals("private", store.state.value.draft)
    }

    @Test fun `lookup survives failed sends and respects the live navigation preference and later browsing`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("reply"))
        store.lookup.open()
        advanceUntilIdle()
        client.fail = true
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertNotNull(store.lookup.state.value)
        assertEquals("reply", store.state.value.draft)
        client.fail = false
        val stay = Change.Preferences(mapOf(Preference.GoToSent to Setting.Toggle(false)), featureLevel = 268)
        store.preferences.apply(stay.copy(featureLevel = 267), replace = true)
        assertNull(store.preferences.state.value.goToSent)
        store.preferences.apply(stay, replace = true)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals("", store.state.value.draft)
        assertNotNull(store.lookup.state.value)
        store.preferences.apply(Change.Preferences(mapOf(Preference.GoToSent to Setting.Toggle(true))), replace = false)
        store.dispatch(Action.Edit("another"))
        store.dispatch(Action.Send)
        runCurrent()
        store.lookup.close()
        store.lookup.open()
        store.lookup.search(Search("id:2"))
        advanceUntilIdle()
        assertEquals(3, client.sends)
        assertEquals(Feed.Results(Search("id:2")), store.lookup.state.value?.feed)
    }

    @Test fun `lookup retries a failed page and refreshes the exact older search hit on Back after an event`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val lookup = store.lookup
        val hit = Message(10, client.me, second, 0, "reference", false)
        val recent = hit.copy(id = 90)
        var retries = 0
        var reads = 0
        client.pageFor = { feed, position -> when {
            feed is Feed.Chat -> {
                reads++
                delay(100)
                Page(listOf(hit), true)
            }
            position == Position.Before(90) -> {
                if (retries++ == 0) throw ChatFailure(Problem.Network)
                Page(listOf(hit), true)
            }
            position == Position.Around(10) -> Page(listOf(hit.copy(html = "revised")), true, newest = false)
            else -> Page(listOf(recent), false)
        } }
        lookup.open()
        lookup.search(Search("reference"))
        advanceUntilIdle()
        lookup.older()
        advanceUntilIdle()
        assertEquals(Problem.Network, lookup.state.value?.problem)
        assertEquals(listOf(recent), lookup.state.value?.messages)
        lookup.retry()
        advanceUntilIdle()
        assertEquals(listOf(hit, recent), lookup.state.value?.messages)
        lookup.read(hit, LookupPosition(recent.id, 42))
        runCurrent()
        repeat(3) { lookup.apply(setOf(Change.History)) }
        advanceUntilIdle()
        assertEquals(2, reads)
        lookup.back()
        assertTrue(lookup.state.value!!.messages.isEmpty())
        advanceUntilIdle()
        assertEquals(10L, lookup.state.value?.anchor)
        assertNull(lookup.state.value?.returnTo)
        assertEquals("revised", lookup.state.value!!.messages.single().html)
    }

    @Test fun `lookup anchors and pages independently, filters new mutes and discards late results after navigation`() = runTest {
        val client = Client()
        val person = Person(2, "Sam")
        val dm = Conversation.Direct.of(listOf(person), client.me)
        val hit = Message(10, person, dm, 0, "reference", true)
        val topic = hit.copy(id = 9, conversation = second)
        val query = Search("near:10")
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val original = store.state.value.messages
        client.pageFor = { feed, position -> when {
            position == Position.Before(10) -> Page(listOf(topic), true, historyLimited = true)
            position == Position.After(10) -> Page(listOf(hit.copy(id = 11)), false)
            feed == Feed.Results(query) -> Page(listOf(hit), false, newest = false)
            feed == Feed.Chat(dm) -> Page(listOf(hit), true)
            else -> withContext(NonCancellable) { delay(300); Page(listOf(topic), true) }
        } }
        val lookup = store.lookup
        lookup.open()
        runCurrent()
        lookup.search(query)
        advanceUntilIdle()
        assertEquals(10L, lookup.state.value?.anchor)
        lookup.older()
        advanceUntilIdle()
        lookup.newer()
        advanceUntilIdle()
        val page = lookup.state.value!!
        assertEquals(listOf(11L, 10L, 9L), page.visible(store.state.value).map { it.id })
        assertTrue(page.limited)
        lookup.read(hit)
        advanceUntilIdle()
        assertEquals(Position.Around(10), lookup.state.value?.position)
        store.mutes.apply(setOf(person.id))
        assertEquals(page, lookup.state.value)
        assertEquals(listOf(topic), page.visible(store.state.value))
        lookup.read(hit)
        assertEquals(page, lookup.state.value)
        assertEquals(original, store.state.value.messages)
        lookup.back()
        runCurrent()
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertNull(lookup.state.value)
    }

    @Test fun `a private reply from search restores only the sender draft and returns to the exact hit`() = runTest {
        val sender = Person(2, "Sam")
        val hit = Message(10, sender, first, 0, "hello", true)
        val client = Client().apply { pageFor = { _, _ -> Page(listOf(hit), true) } }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        val direct = Conversation.Direct.of(listOf(sender), client.me)
        store.dispatch(Action.Open(direct))
        store.dispatch(Action.Edit("private"))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("public"))
        store.dispatch(Action.Find("id:10"))
        advanceUntilIdle()
        val visit = store.state.value.visit
        assertTrue(store.replyTo(hit, Reply.Sender, visit))
        val dm = store.state.value.screen as Screen.Thread
        assertEquals(direct.key, dm.chat.key)
        assertNull(dm.target)
        assertEquals("private", store.state.value.draft)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(Screen.Results(Search("id:10")), store.state.value.screen)
        assertEquals(hit.id, store.state.value.feedAnchor)
        assertFalse(store.replyTo(hit, Reply.Mention, visit))
        assertTrue(store.replyTo(hit, Reply.Mention, store.state.value.visit))
        assertEquals(Screen.Thread(first, hit.id), store.state.value.screen)
        assertEquals("public @**Sam|2** ", store.state.value.draft)
        assertEquals(0, client.sends)
        sync.cancelAndJoin()
    }

    @Test fun `conversation replies keep the group while sender replies exclude every other participant`() = runTest {
        val sender = Person(2, "Sam")
        val client = Client()
        val group = Conversation.Direct.of(listOf(sender, Person(3, "Lee")), client.me)
        val hit = Message(10, sender, group, 0, "hello", false)
        client.pageFor = { _, _ -> Page(listOf(hit), true) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        store.openView(NavigationView("feed", true))
        advanceUntilIdle()
        val visit = store.state.value.visit
        assertFalse(store.replyTo(hit.copy(conversation = first), Reply.Sender, visit))
        assertFalse(store.replyTo(hit.copy(sender = client.me), Reply.Sender, visit))
        assertFalse(store.replyTo(hit, Reply.Mention, visit))
        assertTrue(store.replyTo(hit, Reply.Conversation, visit))
        advanceUntilIdle()
        assertEquals(Screen.Thread(group, hit.id), store.state.value.screen)
        store.dispatch(Action.Edit("for everyone"))
        val here = store.state.value.visit
        assertTrue(store.replyTo(hit, Reply.Conversation, here))
        assertEquals(here, store.state.value.visit)
        assertTrue(store.replyTo(hit, Reply.Sender, here))
        assertEquals("dm:2", (store.state.value.screen as Screen.Thread).chat.key)
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Back)
        client.updates.emit(setOf(Change.MutedUsers(setOf(sender.id))))
        advanceUntilIdle()
        assertFalse(store.replyTo(hit, Reply.Sender, store.state.value.visit))
        assertEquals("for everyone", store.state.value.draft)
        assertEquals(0, client.sends)
        sync.cancelAndJoin()
    }

    @Test fun `explicit unread wins over a pending read and quote preserves the current draft`() = runTest {
        val client = Client().apply { linked = first }
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.Inspect(3, Detail.Quote))
        advanceUntilIdle()
        assertEquals("draft\n\n@_**Alex|1** [wrote](#narrow/channel/10-design/topic/Inbox/near/3):\n```quote\noriginal\n```\n\n", store.state.value.draft)
        store.dispatch(Action.Seen(listOf(3)))
        store.dispatch(Action.ChangeMessage(3, MessageChange.Unread))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
    }

    @Test fun `rendered selections quote only visible text and refuse stale or hidden messages`() = runTest {
        val client = Client().apply { linked = first }
        client.pageFor = { _, _ -> Page(listOf(Message(3, Person(2, "Maya"), first, 101, "hello", false)), true) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.MutedUsers(emptySet())))
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val row = store.state.value.messages.last()
        store.dispatch(Action.QuoteRendered(row.copy(html = "different"), "el", true))
        assertNull(store.quotes.state.value)
        store.dispatch(Action.QuoteRendered(row, "el", true))
        assertEquals("el", store.quotes.state.value?.excerpt?.text)
        store.quotes.close()
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.QuoteRendered(row, "el", false)); advanceUntilIdle()
        assertTrue(store.state.value.draft.startsWith("draft\n\n"))
        assertTrue(store.state.value.draft.contains("```quote\nel\n```"))
        assertEquals(0, client.sends)
        client.updates.emit(setOf(Change.MutedUsers(setOf(row.sender.id))))
        advanceUntilIdle()
        store.dispatch(Action.QuoteRendered(row, "el", true))
        assertNull(store.quotes.state.value)
        sync.cancelAndJoin()
    }

    @Test fun `selected Markdown from a search hit uses the displayed text and preserves both drafts and Back anchor`() = runTest {
        val base = Client().apply { linked = first }
        var fetches = 0
        val client = object : ChatClient by base {
            override suspend fun source(id: Long) = if (++fetches == 1) "omit 🚀\n```js\n42\n``` end" else "changed"
        }
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.Open(second))
        store.dispatch(Action.Edit("different"))
        store.dispatch(Action.Find("hello"))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Source))
        advanceUntilIdle()
        val view = store.state.value.inspection!!
        val end = (view.info as MessageInfo.Source).text.indexOf(" end")
        store.dispatch(Action.QuoteSelection(view, 5, end))
        advanceUntilIdle()
        assertEquals(Screen.Thread(first, 3), store.state.value.screen)
        assertEquals("draft\n\n@_**Alex|1** [wrote](#narrow/channel/10-design/topic/Inbox/near/3):\n````quote\n🚀\n```js\n42\n```\n````\n\n", store.state.value.draft)
        assertEquals(1, fetches)
        assertEquals(0, base.sends)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(3L, store.state.value.feedAnchor)
        assertNull(store.state.value.inspection)
        store.dispatch(Action.Back)
        assertEquals("different", store.state.value.draft)
    }

    @Test fun `a changed destination, stale selection or cancelled lookup never quotes into another draft`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("mine"))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Source))
        advanceUntilIdle()
        val old = store.state.value.inspection!!
        store.dispatch(Action.Inspect(3, Detail.Source))
        advanceUntilIdle()
        store.dispatch(Action.QuoteSelection(old, 0, 3))
        advanceUntilIdle()
        assertEquals(Detail.Source, store.state.value.inspection?.detail)
        store.dispatch(Action.Inspect(3, Detail.Quote))
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, store.state.value.problem)
        client.linked = first
        store.dispatch(Action.Inspect(3, Detail.Quote))
        runCurrent()
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertEquals("", store.state.value.draft)
        assertEquals("mine", store.localDrafts.value.single().text)
    }

    @Test fun `multiple quotes are chronological, cancellable and all or nothing even if a later message moved`() = runTest {
        val base = Client()
        var moved = true
        val api = object : ChatClient by base {
            override suspend fun source(id: Long) = "source $id"
            override suspend fun messageConversation(id: Long): Conversation {
                withContext(NonCancellable) { delay(20) }
                return if (moved && id == 3L) second else first
            }
        }
        val store = WorkspaceStore(api, this)
        val quotes = store.quotes
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        advanceUntilIdle()
        store.dispatch(Action.SelectMessages(3))
        quotes.toggle(2)
        quotes.compose()
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, quotes.state.value?.problem)
        assertEquals("draft", store.state.value.draft)
        moved = false
        quotes.compose()
        advanceTimeBy(25)
        quotes.back()
        advanceUntilIdle()
        assertEquals("draft", store.state.value.draft)
        store.dispatch(Action.SelectMessages(3))
        quotes.toggle(2)
        quotes.compose()
        quotes.compose()
        advanceUntilIdle()
        val draft = store.state.value.draft
        assertTrue(draft.startsWith("draft\n\n"))
        assertTrue(draft.indexOf("source 2") in 1 until draft.indexOf("source 3"))
        assertEquals(2, Regex("\\[wrote]").findAll(draft).count())
        assertNull(quotes.state.value)
        assertEquals(0, base.sends)
    }

    @Test fun `changing draft destination keeps an existing draft separate in one durable update and never sends`() = runTest {
        val client = Client()
        val writes = mutableListOf<List<LocalDraft>>()
        val store = WorkspaceStore(client, this, storage = DraftStorage(emptyList()) { writes.add(it) })
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        store.dispatch(Action.Open(second))
        store.dispatch(Action.Edit("other"))
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        val text = "  **Notes**\n🐟  "
        store.dispatch(Action.Edit(text))
        advanceUntilIdle()
        writes.clear()
        val picker = store.quotes
        picker.moveDraft()
        picker.channel(channel)
        advanceUntilIdle()
        picker.reviewTopic(first.topic.uppercase())
        assertTrue(picker.state.value!!.sameDestination)
        picker.confirmMove(picker.state.value!!)
        picker.back()
        picker.reviewTopic(second.topic)
        val review = picker.state.value!!
        assertEquals("other", review.displaced?.text)
        picker.compose()
        picker.back()
        picker.reviewTopic(second.topic)
        picker.confirmMove(review)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        assertEquals(text, store.state.value.draft)
        val fresh = picker.state.value!!
        picker.confirmMove(fresh)
        picker.confirmMove(fresh)
        advanceUntilIdle()
        assertNull(picker.state.value)
        assertEquals(Screen.Thread(second), store.state.value.screen)
        assertEquals(text, store.state.value.draft)
        val snapshot = writes.single()
        assertEquals(listOf(text, "other"), snapshot.map { it.text })
        assertTrue(snapshot.all { it.chat.key == second.key })
        assertNotNull(snapshot.last().parked)
        store.dispatch(Action.Back)
        assertEquals("", store.state.value.draft)
        store.openDraft(snapshot.last())
        assertEquals("other", store.state.value.draft)
        assertEquals(0, client.sends)
        sync.cancelAndJoin()
    }

    @Test fun `a draft change or muted recipient during a destination lookup cancels the transfer`() = runTest {
        val maya = Person(2, "Maya")
        val base = Client().apply { directory = listOf(me, maya) }
        val api = object : ChatClient by base {
            override suspend fun people() = withContext(NonCancellable) { delay(80); base.directory }
        }
        val store = WorkspaceStore(api, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("private"))
        advanceUntilIdle()
        val picker = store.quotes
        fun start() {
            picker.moveDraft()
            picker.direct()
            advanceUntilIdle()
            picker.toggleRecipient(maya)
            picker.reviewPeople()
            picker.confirmMove(picker.state.value!!)
            runCurrent()
        }
        start()
        store.dispatch(Action.Edit("changed"))
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        start()
        picker.back()
        advanceUntilIdle()
        assertEquals(QuoteStep.People, picker.state.value?.step)
        start()
        base.updates.emit(setOf(Change.MutedUsers(setOf(maya.id))))
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        assertEquals("changed", store.localDrafts.value.single().text)
        assertEquals(first.key, store.localDrafts.value.single().key)
        assertEquals(0, base.sends)
        sync.cancelAndJoin()
    }

    @Test fun `pending and uncertain attempts stay put and a freshly restricted topic cannot receive a draft`() = runTest {
        val base = Client().apply { fail = true }
        val restricted = Subscription(channel, posting = PostingRules(create = GroupPermission(emptySet(), emptySet())))
        val api = object : ChatClient by base { override suspend fun subscriptions() = listOf(restricted) }
        val store = WorkspaceStore(api, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("attempt"))
        advanceUntilIdle()
        val picker = store.quotes
        store.dispatch(Action.Send)
        picker.moveDraft()
        assertNull(picker.state.value)
        advanceUntilIdle()
        assertTrue(store.localDrafts.value.single().retry!!.uncertain)
        picker.moveDraft()
        assertNull(picker.state.value)
        store.dispatch(Action.Open(second))
        store.dispatch(Action.Edit("new"))
        picker.moveDraft()
        picker.channel(channel)
        advanceUntilIdle()
        picker.reviewTopic(first.topic)
        picker.confirmMove(picker.state.value!!)
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        picker.back()
        picker.reviewTopic("New topic")
        picker.confirmMove(picker.state.value!!)
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        assertEquals(listOf("new", "attempt"), store.localDrafts.value.map { it.text })
        assertEquals(1, base.sends)
        sync.cancelAndJoin()
    }

    @Test fun `incoming shares preserve exact text and draft boundaries and require a reviewed live audience`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("local"))
        store.dispatch(Action.Back)
        advanceUntilIdle()
        val text = "  https://example.org/a%20b\n**Notes** 🚀  "
        store.share(text)
        val picker = store.quotes
        picker.direct()
        assertEquals(QuoteStep.Channels, picker.state.value?.step)
        assertFalse(picker.state.value.toString().contains("Notes"))
        val subscription = Change.Subscriptions(listOf(Subscription(channel)))
        client.updates.emit(setOf(Change.Registered, subscription))
        advanceUntilIdle()
        picker.channel(channel)
        advanceUntilIdle()
        picker.reviewTopic(first.topic)
        assertEquals("local", store.localDrafts.value.single().text)
        client.updates.emit(setOf(Change.Subscriptions(emptyList())))
        picker.compose()
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        assertEquals("local", store.localDrafts.value.single().text)
        client.updates.emit(setOf(subscription))
        picker.compose()
        picker.compose()
        advanceUntilIdle()
        assertNull(picker.state.value)
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertEquals("local\n\n$text", store.state.value.draft)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        assertEquals(0, client.sends)
        assertTrue(client.indicators.isEmpty())
        sync.cancel()
    }

    @Test fun `a newer share or a live user mute cancels a stale group DM review`() = runTest {
        val maya = Person(2, "Maya")
        val lee = Person(3, "Lee")
        val client = Client().apply { directory = listOf(me, maya, lee) }
        val api = object : ChatClient by client {
            override suspend fun people() = withContext(NonCancellable) { delay(100); client.directory }
        }
        val store = WorkspaceStore(api, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered))
        val picker = store.quotes
        fun review(text: String) {
            store.share(text)
            picker.direct()
            advanceUntilIdle()
            picker.toggleRecipient(maya)
            picker.toggleRecipient(lee)
            picker.reviewPeople()
            picker.compose()
            runCurrent()
        }
        review("private")
        store.share("replacement")
        advanceUntilIdle()
        assertEquals("replacement", picker.state.value?.sharedText)
        assertTrue(store.localDrafts.value.isEmpty())
        review("second")
        client.updates.emit(setOf(Change.MutedUsers(setOf(maya.id))))
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        picker.back()
        picker.back()
        picker.back()
        assertNull(picker.state.value)
        assertTrue(store.localDrafts.value.isEmpty())
        assertEquals(0, client.sends)
        sync.cancel()
    }

    private fun document(name: String, size: Long? = null) = Upload(name, "text/plain", size) { name.byteInputStream() }

    @Test fun `a lost upload response keeps completed links and requires confirmation for just the interrupted file`() = runTest {
        val client = Client()
        val writes = mutableListOf<String>()
        val store = WorkspaceStore(object : ChatClient by client {
            override suspend fun upload(file: Upload): Attachment {
                writes.add(file.name)
                if (writes.size == 2) throw ChatFailure(Problem.Network)
                return Attachment(file.name, "/user_uploads/1/${writes.size}")
            }
        }, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("original"))
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        store.share("  caption  ", listOf(document("A"), document("B"), document("C")))
        val picker = store.quotes
        picker.channel(channel)
        advanceUntilIdle()
        picker.reviewTopic(first.topic)
        assertTrue(writes.isEmpty())
        picker.compose()
        picker.compose()
        advanceUntilIdle()
        val failed = picker.state.value!!
        assertEquals(Problem.Network, failed.problem)
        assertEquals("B", failed.files.single { it.uncertain }.file.name)
        assertEquals("original", store.state.value.draft)
        picker.compose()
        picker.back()
        picker.reviewTopic(first.topic)
        picker.compose(failed)
        advanceUntilIdle()
        assertEquals(listOf("A", "B"), writes)
        picker.compose(picker.state.value!!)
        advanceUntilIdle()
        assertEquals(listOf("A", "B", "B", "C"), writes)
        assertEquals("original\n\n  caption  \n\n[A](/user_uploads/1/1)\n[B](/user_uploads/1/3)\n[C](/user_uploads/1/4)\n", store.state.value.draft)
        assertNull(picker.state.value)
        assertEquals(0, client.sends)
        sync.cancel()
    }

    @Test fun `file drops outside a composer require a fresh destination and release access on navigation or completion`() = runTest {
        val client = Client()
        var releases = 0
        var writes = 0
        val store = WorkspaceStore(object : ChatClient by client {
            override suspend fun upload(file: Upload): Attachment {
                assertEquals(3, releases)
                return Attachment(file.name, "/user_uploads/1/${++writes}")
            }
        }, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered))
        val picker = store.quotes
        val visit = store.state.value.visit
        fun drop(at: Long) = picker.dropFiles(at, 1, { releases++ }) { document("note") }
        drop(visit)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Back)
        drop(visit)
        advanceUntilIdle()
        assertNull(picker.state.value)
        assertEquals(2, releases)
        picker.dropFiles(store.state.value.visit, 1, { releases++ }) { error("denied") }
        picker.state.first { it?.problem == Problem.UploadAccess }
        picker.direct()
        assertEquals(QuoteStep.Channels, picker.state.value?.step)
        picker.back()
        drop(store.state.value.visit)
        picker.state.first { it?.files?.size == 1 }
        picker.direct()
        advanceUntilIdle()
        picker.toggleRecipient(client.me)
        picker.reviewPeople()
        assertEquals(0, writes)
        picker.compose()
        advanceUntilIdle()
        assertEquals("[note](/user_uploads/1/1)\n", store.state.value.draft)
        assertEquals(4, releases)
        assertEquals(0, client.sends)
        sync.cancel()
    }

    @Test fun `file reviews preflight the whole batch and recheck DM availability after uploading`() = runTest {
        val maya = Person(2, "Maya")
        val client = Client().apply { directory = listOf(me, maya) }
        var writes = 0
        val store = WorkspaceStore(object : ChatClient by client {
            override suspend fun upload(file: Upload): Attachment {
                writes++
                client.directory = listOf(me)
                return Attachment(file.name, "/user_uploads/1/$writes")
            }
        }, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered, Change.UploadLimit(1)))
        store.share("", listOf(document("small"), document("large", 1_048_577L)))
        val picker = store.quotes
        picker.direct()
        advanceUntilIdle()
        picker.toggleRecipient(maya)
        picker.reviewPeople()
        picker.compose()
        advanceUntilIdle()
        assertEquals(0, writes)
        assertEquals(Problem.UploadSize, picker.state.value?.problem)
        picker.exclude(picker.state.value!!.files.last())
        picker.compose()
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        assertTrue(store.localDrafts.value.isEmpty())
        assertNotNull(picker.state.value!!.files.single().result)
        client.directory = listOf(client.me, maya)
        picker.compose()
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals("[small](/user_uploads/1/1)\n", store.state.value.draft)
        sync.cancel()
    }

    @Test fun `stop during a batch preserves the first upload and ignores a late completion`() = runTest {
        val client = Client()
        var writes = 0
        val store = WorkspaceStore(object : ChatClient by client {
            override suspend fun upload(file: Upload): Attachment {
                if (++writes == 2) withContext(NonCancellable) { delay(100) }
                return Attachment(file.name, "/user_uploads/1/$writes")
            }
        }, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered))
        store.share("", listOf(document("one"), document("two")))
        val picker = store.quotes
        picker.direct()
        advanceUntilIdle()
        picker.toggleRecipient(client.me)
        picker.reviewPeople()
        picker.compose()
        runCurrent()
        assertEquals("two", picker.state.value?.uploading?.name)
        picker.back()
        advanceUntilIdle()
        assertTrue(store.localDrafts.value.isEmpty())
        assertEquals(QuoteStep.Review, picker.state.value?.step)
        picker.exclude(picker.state.value!!.files.single { it.uncertain })
        picker.compose()
        advanceUntilIdle()
        assertEquals("[one](/user_uploads/1/1)\n", store.state.value.draft)
        assertEquals(2, writes)
        assertEquals(0, client.sends)
        sync.cancel()
    }

    @Test fun `forwarding an excerpt requires the exact active DM audience and appends only at that destination`() = runTest {
        val client = Client().apply { linked = first }
        val maya = Person(2, "Maya")
        val lee = Person(3, "Lee")
        val dm = Conversation.Direct.of(listOf(maya, lee), client.me)
        client.directory = listOf(client.me, maya, lee)
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(dm))
        store.dispatch(Action.Edit("existing"))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("private draft"))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Source))
        advanceUntilIdle()
        val view = store.state.value.inspection!!
        store.dispatch(Action.QuoteSelection(view, 1, 4, forward = true))
        val quotes = store.quotes
        quotes.direct()
        advanceUntilIdle()
        quotes.toggleRecipient(lee)
        quotes.toggleRecipient(maya)
        quotes.toggleRecipient(client.me)
        quotes.reviewPeople()
        assertEquals(dm.key, quotes.state.value?.destination?.key)
        quotes.back()
        assertEquals(listOf(lee, maya), quotes.state.value?.recipients)
        quotes.reviewPeople()
        client.directory = listOf(maya)
        quotes.compose()
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, quotes.state.value?.problem)
        assertEquals("private draft", store.state.value.draft)
        client.directory = listOf(maya, lee)
        quotes.compose()
        advanceUntilIdle()
        assertEquals(dm.key, (store.state.value.screen as Screen.Thread).chat.key)
        val draft = store.state.value.draft
        assertTrue(draft.startsWith("existing\n\n"))
        assertTrue(draft.endsWith("```quote\nrig\n```\n\n"))
        assertFalse(draft.contains("private draft"))
        store.dispatch(Action.Back)
        assertEquals("private draft", store.state.value.draft)
        assertNull(store.state.value.inspection)
        assertEquals(0, client.sends)
    }

    @Test fun `forward from mixed results rechecks channel subscription and topic policy and returns to the source hit`() = runTest {
        val client = Client()
        val hit = Message(2, client.me, first, 0, "first", false)
        client.pageFor = { _, _ -> Page(listOf(hit, hit.copy(id = 3, conversation = second), hit.copy(id = 4, collapsed = true)), true) }
        var subscriptions = listOf(Subscription(channel, topics = TopicPolicy.RequireName))
        val api = object : ChatClient by client {
            override suspend fun subscriptions() = subscriptions
            override suspend fun messageConversation(id: Long) = if (id == 2L) first else second
        }
        val store = WorkspaceStore(api, this)
        store.dispatch(Action.Select(Tab.Channels))
        advanceUntilIdle()
        store.dispatch(Action.Find("hi"))
        advanceUntilIdle()
        store.dispatch(Action.SelectMessages(3))
        val quotes = store.quotes
        quotes.toggle(2)
        quotes.toggle(4)
        assertEquals(listOf(2L, 3L), quotes.state.value!!.selected.map { it.id })
        assertNull(quotes.state.value?.reply)
        quotes.compose()
        assertEquals(QuoteStep.Messages, quotes.state.value?.step)
        quotes.forward()
        quotes.channel(channel)
        advanceUntilIdle()
        quotes.reviewTopic("")
        assertEquals(QuoteStep.Topic, quotes.state.value?.step)
        quotes.reviewTopic("  Decisions ")
        subscriptions = emptyList()
        quotes.compose()
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, quotes.state.value?.problem)
        assertTrue(store.localDrafts.value.isEmpty())
        subscriptions = listOf(Subscription(channel, topics = TopicPolicy.GeneralOnly))
        quotes.compose()
        advanceUntilIdle()
        assertTrue(store.localDrafts.value.isEmpty())
        subscriptions = listOf(Subscription(channel))
        quotes.compose()
        advanceUntilIdle()
        assertEquals(Screen.Thread(Conversation.Thread(channel, "Decisions")), store.state.value.screen)
        assertTrue("/Inbox/near/2" in store.state.value.draft && "/Typography/near/3" in store.state.value.draft)
        store.dispatch(Action.Back)
        assertEquals(3L, store.state.value.feedAnchor)
        assertEquals(0, client.sends)
    }

    @Test fun `upload filters match a filename or exact reference and sort by the latest linked message`() {
        val older = OwnedFile(1, Attachment("Z.txt", "a"), 14, 100, listOf(303, 1))
        val newer = OwnedFile(2, Attachment("b.TXT", "b"), 11, 120, listOf(30))
        val unused = OwnedFile(3, Attachment("A.txt", "c"), 17, 110, emptyList())
        val files = listOf(older, newer, unused)
        assertEquals(listOf(newer, unused, older), UploadView().rows(files))
        assertEquals(listOf(newer), UploadView(query = " #30 ").rows(files))
        assertEquals(listOf(unused), UploadView(query = "TXT", unused = true).rows(files))
        assertEquals(listOf(unused, newer, older), UploadView(order = UploadOrder.Name, descending = false).rows(files))
        assertEquals(listOf(unused, older, newer), UploadView(order = UploadOrder.Size).rows(files))
        assertEquals(listOf(older, newer, unused), UploadView(order = UploadOrder.Message).rows(files))
    }

    @Test fun `upload lists reuse complete metadata until file events refresh deletion or disconnection`() = runTest {
        val source = Client()
        val file = OwnedFile(1, Attachment("Notes", "/user_uploads/1/a/notes"), 10, 100, emptyList())
        var files = listOf(file)
        var reads = 0
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun files(): UploadSnapshot {
                reads++
                val snapshot = UploadSnapshot(files, 123)
                delay(50)
                return snapshot
            }
            override suspend fun removeFile(id: Long) { files = emptyList() }
        }, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        val uploads = store.uploads
        uploads.open(); advanceUntilIdle(); uploads.close()
        repeat(10) {
            uploads.open()
            assertEquals(UploadPanel(UploadView(), UploadSnapshot(files, 123)), uploads.state.value)
            uploads.close()
        }
        assertEquals(1, reads)
        source.updates.emit(setOf(Change.Uploads)); runCurrent()
        assertEquals(1, reads)
        val filter = UploadView(query = "Notes", order = UploadOrder.Size)
        uploads.open(filter); runCurrent()
        val linked = file.copy(uses = listOf(14))
        files = listOf(linked)
        source.updates.emit(setOf(Change.Uploads)); advanceUntilIdle()
        assertEquals(3, reads)
        assertEquals(filter, uploads.state.value!!.view)
        uploads.close(); uploads.open(); assertEquals(files, uploads.state.value!!.snapshot!!.files)
        uploads.change(filter.copy(selected = file.id))
        uploads.refresh(); advanceUntilIdle(); assertEquals(4, reads)
        uploads.remove(linked); advanceUntilIdle(); assertEquals(5, reads)
        assertEquals(UploadNotice.Deleted, uploads.state.value!!.notice)
        uploads.close(); uploads.open(); advanceUntilIdle(); assertEquals(6, reads)
        uploads.close(); uploads.open(); assertFalse(uploads.state.value!!.busy)
        files = listOf(file)
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        assertEquals(files, uploads.state.value!!.snapshot!!.files)
        source.updates.emit(setOf(Change.AccessDenied)); runCurrent()
        assertNull(uploads.state.value)
        uploads.open(); advanceUntilIdle(); uploads.close(); uploads.open(); advanceUntilIdle()
        assertEquals(9, reads)
        sync.cancelAndJoin()
    }

    @Test fun `local uploads invalidate even before an event and large reference lists stay out of memory between visits`() = runTest {
        val source = Client()
        var files = emptyList<OwnedFile>()
        val store = WorkspaceStore(object : ChatClient by source {
            override suspend fun files() = UploadSnapshot(files)
            override suspend fun upload(file: Upload): Attachment = source.upload(file).also {
                files = listOf(OwnedFile(1, it, 1, 100, (1L..20_001L).toList()))
            }
        }, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered)); advanceUntilIdle()
        val uploads = store.uploads
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        uploads.open(); runCurrent(); uploads.close(); uploads.open(); assertFalse(uploads.state.value!!.busy); uploads.close()
        store.composer.selectFiles(1) { Upload("Notes", null, 1) { error("unused") } }
        store.composer.panel.first { it !is ComposerPanel.Working }
        assertEquals(1, files.size)
        repeat(2) {
            uploads.open(); assertTrue(uploads.state.value!!.busy); runCurrent()
            assertEquals(files, uploads.state.value!!.snapshot!!.files)
            uploads.close()
        }
        sync.cancelAndJoin()
    }

    @Test fun `opening an upload reference checks the current destination and returns to a refreshed selection`() = runTest {
        val file = OwnedFile(1, Attachment("Notes", "/user_uploads/1/a/notes"), 10, 100, listOf(2))
        var files = listOf(file)
        val client = Client()
        val store = WorkspaceStore(object : ChatClient by client {
            override suspend fun files() = UploadSnapshot(files)
        }, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        client.updates.emit(setOf(Change.Registered))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Original"))
        val uploads = store.uploads
        val view = UploadView(query = "Notes", order = UploadOrder.Size, selected = file.id)
        uploads.open(view)
        advanceUntilIdle()
        uploads.message(2)
        runCurrent()
        uploads.close()
        advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        uploads.open(view)
        advanceUntilIdle()
        uploads.message(2)
        advanceUntilIdle()
        assertEquals(Screen.Thread(second, 2), store.state.value.screen)
        assertNull(uploads.state.value)
        val updated = file.copy(uses = listOf(4, 2))
        files = listOf(updated)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(view, uploads.state.value?.view)
        assertEquals(updated, uploads.state.value?.selected)
        store.attachUpload(file)
        assertEquals("Original", store.state.value.draft)
        store.attachUpload(updated)
        assertEquals("Original\n[Notes](/user_uploads/1/a/notes)\n", store.state.value.draft)
        assertNull(uploads.state.value)
        assertEquals(0, client.sends)
        sync.cancel()
    }

    @Test fun `deleting an upload rechecks the exact links and reconciles a lost response without replay`() = runTest {
        val file = OwnedFile(10, Attachment("file", "url"), 15, 123, listOf(2))
        var files = listOf(file)
        var deletes = 0
        val uploads = WorkspaceStore(object : ChatClient by Client() {
            override suspend fun files() = UploadSnapshot(files)
            override suspend fun removeFile(id: Long) {
                deletes++
                files = files.filterNot { it.id == id }
                throw ChatFailure(Problem.Network)
            }
        }, this).uploads
        uploads.open(UploadView(selected = file.id))
        advanceUntilIdle()
        val changed = file.copy(uses = listOf(3))
        files = listOf(changed)
        uploads.remove(file)
        advanceUntilIdle()
        assertEquals(UploadNotice.Changed, uploads.state.value?.notice)
        assertEquals(changed, uploads.state.value?.selected)
        assertEquals(0, deletes)
        uploads.remove(changed)
        uploads.remove(changed)
        advanceUntilIdle()
        assertEquals(UploadNotice.Deleted, uploads.state.value?.notice)
        assertNull(uploads.state.value?.selected)
        assertEquals(1, deletes)
    }

    @Test fun `converting pasted text reviews original bytes and replaces only the shortened insertion after upload`() = runTest {
        val base = Client()
        val uploads = mutableListOf<Upload>()
        val store = WorkspaceStore(object : ChatClient by base {
            override suspend fun upload(file: Upload): Attachment {
                uploads.add(file)
                if (uploads.size == 1) throw ChatFailure(Problem.Network)
                return base.upload(file)
            }
        }, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val before = Selection("📬  tail", 3)
        assertNull(PastedText.from(before, before.insert("🚀".repeat(1999))))
        assertNull(PastedText.from(before, Selection("abc" + "x".repeat(2000) + " tail", 2003)))
        val url = "https://example.org/42"
        val raw = "🚀".repeat(2000) + "\r\n$url\n"
        val pasted = before.insert(raw)
        val shortcuts = LinkShortcuts(listOf(Linkifier(1, LinkRule("#(?P<id>[0-9]+)", "https://example.org/{id}", "#1", "#{id}"))))
        val links = store.links.topics.formatPaste(before, pasted, store.state.value, 525, shortcuts)!!.finish()
        assertTrue("#42" in links.current.text)
        val conversion = PastedText.from(before, pasted)!!.displayed(links.current, links)!!
        store.dispatch(Action.Edit(links.current.text))
        store.convertPaste(conversion, store.state.value.visit)
        val review = store.composer.panel.first { it is ComposerPanel.Files } as ComposerPanel.Files
        assertTrue(review.replacesPaste)
        assertTrue(uploads.isEmpty())
        store.composer.upload(review)
        advanceUntilIdle()
        val retry = store.composer.panel.value as ComposerPanel.Files
        assertTrue(retry.files.single().uncertain)
        assertEquals(links.current.text, store.state.value.draft)
        store.composer.upload(review, confirmed = true)
        store.composer.upload(retry)
        advanceUntilIdle()
        val file = uploads.single()
        assertEquals("text/plain", file.mime)
        assertEquals(raw.toByteArray().size.toLong(), file.size)
        assertArrayEquals(raw.toByteArray(), file.open().use { it.readBytes() })
        store.composer.upload(retry, confirmed = true)
        advanceUntilIdle()
        assertEquals("📬 [pasted-text.txt](/user_uploads/1/a/b/file) tail", store.state.value.draft)
        assertEquals(2, uploads.size)
        assertEquals(0, base.sends)
    }

    @Test fun `paste conversion cannot overwrite a changed draft or a different edit`() = runTest {
        val base = Client().apply { linked = first }
        val store = WorkspaceStore(object : ChatClient by base {
            override suspend fun upload(file: Upload): Attachment {
                withContext(NonCancellable) { delay(100) }
                return base.upload(file)
            }
        }, this)
        val job = store.startRefreshing()
        store.dispatch(Action.Open(first))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true))))
        advanceUntilIdle()
        val before = Selection("a b", 2)
        val paste = PastedText.from(before, before.insert("x".repeat(2000)))!!
        val visit = store.state.value.visit
        store.dispatch(Action.Edit(paste.current.text))
        store.convertPaste(paste, visit - 1)
        assertNull(store.composer.panel.value)
        store.convertPaste(paste, visit)
        store.composer.upload(store.composer.panel.first { it is ComposerPanel.Files } as ComposerPanel.Files)
        runCurrent()
        store.dispatch(Action.Edit("new reply"))
        advanceUntilIdle()
        assertEquals("new reply", store.state.value.draft)
        assertEquals(Problem.Forbidden, (store.composer.panel.value as ComposerPanel.Files).problem)
        store.composer.close()
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        store.updateEdit(store.state.value.inspection!!, paste.current)
        store.convertPaste(paste, visit, 3)
        store.editTools.upload(store.editTools.panel.first { it is ComposerPanel.Files } as ComposerPanel.Files)
        advanceUntilIdle()
        val inserted = before.insert("[pasted-text.txt](/user_uploads/1/a/b/file)")
        assertEquals(inserted, store.state.value.inspection?.edit)
        assertEquals("new reply", store.state.value.draft)
        store.updateEdit(store.state.value.inspection!!, paste.current)
        store.convertPaste(paste, visit, 3)
        store.editTools.upload(store.editTools.panel.first { it is ComposerPanel.Files } as ComposerPanel.Files)
        runCurrent()
        store.dispatch(Action.CloseInspection)
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        assertEquals("original", store.state.value.inspection?.edit?.text)
        job.cancel()
    }

    @Test fun `leaving a conversation cancels pending composer work without attaching to another draft`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Original"))
        val opened = CompletableDeferred<Unit>()
        store.composer.selectFiles(1) {
            opened.complete(Unit)
            awaitCancellation()
        }
        opened.await()
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertNull(store.composer.panel.value)
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        store.composer.insert(Attachment("file", "/user_uploads/1/example"))
        assertEquals("Original\n[file](/user_uploads/1/example)\n", store.state.value.draft)
        sync.cancelAndJoin()
    }

    @Test fun `posting revocation prevents calls and uploads even after returning from the picker`() = runTest {
        val base = Client()
        var calls = 0
        var uploads = 0
        val store = WorkspaceStore(object : ChatClient by base {
            override suspend fun createCall(options: CallOptions, name: String, voice: Boolean): String {
                calls++
                return base.createCall(options, name, voice)
            }
            override suspend fun upload(file: Upload): Attachment {
                uploads++
                return base.upload(file)
            }
        }, this)
        val sync = store.startRefreshing()
        runCurrent()
        val allowed = Change.Subscriptions(listOf(Subscription(channel)))
        val denied = Change.Subscriptions(listOf(Subscription(channel, posting = PostingRules(post = GroupPermission(emptySet(), emptySet())))))
        base.updates.emit(setOf(Change.Registered, allowed, Change.Calls(CallOptions(CallProvider.Jitsi))))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("preserved"))
        store.calls.open()
        assertNotNull(store.calls.editor.value)
        base.updates.emit(setOf(denied))
        store.calls.create()
        store.composer.selectFiles(1) { error("must not query provider") }
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.calls.editor.value?.problem)
        assertEquals(ComposerPanel.Failed(Problem.Forbidden), store.composer.panel.value)
        store.calls.close()
        store.calls.open()
        assertNull(store.calls.editor.value)
        base.updates.emit(setOf(allowed))
        val opened = CompletableDeferred<Unit>()
        val metadata = CompletableDeferred<Upload>()
        store.composer.selectFiles(1) { opened.complete(Unit); metadata.await() }
        opened.await()
        base.updates.emit(setOf(denied))
        metadata.complete(document("file"))
        assertEquals(ComposerPanel.Failed(Problem.Forbidden), store.composer.panel.first { it != ComposerPanel.Working })
        assertEquals(0, calls)
        assertEquals(0, uploads)
        assertEquals("preserved", store.state.value.draft)
        sync.cancelAndJoin()
    }

    @Test fun `snippet picker checks the exact editor and refreshed entry and inserts inline only once`() = runTest {
        val client = Client()
        val first = SavedText.Snippet(4, "**Welcome**", "Team greeting")
        val other = SavedText.Snippet(9, "Team greeting", "Closing")
        client.savedItems = listOf(first, other)
        val library = Library(client, this, { SavedFeatures(368) }) { fail("Must not append to a reply") }
        val target = SnippetTarget(3, 109, Selection("🙌HELLO there", 2, 7))
        library.open(CollectionKind.Snippets, target)
        advanceUntilIdle()
        assertEquals(listOf(first), library.state.value!!.filtered("gree TEA"))
        assertEquals(emptyList<SavedText>(), library.state.value!!.filtered("welcome"))
        assertNull(library.pick(first, target.copy(editing = null)))
        assertNull(library.pick(first, target.copy(visit = 4)))
        assertNull(library.pick(first, target.copy(selection = target.selection.copy(end = 2))))
        val updated = first.copy(text = "Hi")
        client.savedItems = listOf(updated)
        library.invalidate()
        assertNull(library.pick(first, target))
        advanceUntilIdle()
        assertNull(library.pick(first, target))
        assertEquals(Selection("🙌 Hi there", 5), library.pick(updated, target))
        assertNull(library.pick(updated, target))
        assertNull(library.state.value)
        assertEquals(Selection("one\ntwo ", 8), Selection("one\n", 4).insertSnippet("two"))
        assertEquals(Selection("one two three", 8), Selection("onethree", 3).insertSnippet("two"))
    }

    @Test fun `snippet results cannot cross editors or replace a changed draft`() = runTest {
        val snippet = SavedText.Snippet(4, "Hi", "Greeting")
        val client = Client().apply { linked = first; savedItems = listOf(snippet) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("reply"))
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525),
            Change.MessageRules(MessagePolicy(525, editing = true))))
        advanceUntilIdle()
        val reply = SnippetTarget(store.state.value.visit, null, Selection("reply", 0, 5))
        store.library.open(CollectionKind.Snippets, reply)
        advanceUntilIdle()
        store.dispatch(Action.Edit("updated"))
        assertNull(store.pickSnippet(snippet, reply))
        store.library.close()
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        val view = store.state.value.inspection!!
        val target = reply.copy(editing = view.id, selection = view.edit!!)
        store.library.open(CollectionKind.Snippets, target)
        advanceUntilIdle()
        val inserted = store.pickSnippet(snippet, target)!!
        store.updateEdit(view, inserted)
        assertEquals(Selection("original Hi ", 12), store.state.value.inspection?.edit)
        assertEquals("updated", store.state.value.draft)
        store.library.open(CollectionKind.Snippets, target.copy(selection = inserted))
        advanceUntilIdle()
        store.dispatch(Action.CloseInspection)
        assertNull(store.pickSnippet(snippet, target.copy(selection = inserted)))
        assertEquals(0, client.sends)
        sync.cancelAndJoin()
    }

    @Test fun `snippet limits count trimmed code points and keep rejected text editable`() = runTest {
        val writes = mutableListOf<SavedText>()
        val client = object : LibraryClient by Client() {
            override suspend fun save(entry: SavedText): Long { writes.add(entry); return 7L }
        }
        val library = Library(client, this, { SavedFeatures(368, messageLimit = 3) }) {}
        val title = "🌿".repeat(60)
        val entry = SavedText.Snippet(null, "   Hi👋\n", " $title ")
        for (invalid in listOf(entry.copy(title = title + "x"), entry.copy(text = "Hi👋!"), entry.copy(text = "  "))) {
            library.edit(invalid)
            library.save()
            advanceUntilIdle()
            assertEquals(invalid, library.state.value!!.editing)
            assertTrue(writes.isEmpty())
        }
        library.edit(entry)
        library.save()
        advanceUntilIdle()
        assertEquals(entry.copy(title = title, text = "Hi👋"), writes.single())
    }

    @Test fun `private export permission requires a current personal review and respects live revocation`() = runTest {
        val key = Preference.PrivateExport
        val preferences = Preferences(Client(), this)
        val off = Change.Preferences(mapOf(key to Setting.Toggle(false)), featureLevel = 293)
        assertNull(preferences.state.value.privateExport)
        preferences.apply(off.copy(featureLevel = 292), replace = true)
        assertNull(preferences.state.value.privateExport)
        preferences.apply(off, replace = true)
        val stale = preferences.state.value
        assertNull(stale.newUserSettings().privateExport)
        preferences.set(key, Setting.Toggle(true))
        assertNull(preferences.state.value.saving)
        preferences.apply(Change.Preferences(mapOf(Preference.Clock24 to Setting.Toggle(true))), replace = false)
        preferences.allowPrivateExport(stale)
        assertNull(preferences.state.value.saving)
        preferences.allowPrivateExport(preferences.state.value)
        assertEquals(key, preferences.state.value.saving)
        preferences.apply(off, replace = false)
        advanceUntilIdle()
        assertEquals(false, preferences.state.value.privateExport)
        preferences.allowPrivateExport(preferences.state.value)
        advanceUntilIdle()
        assertEquals(true, preferences.state.value.privateExport)
        preferences.set(key, Setting.Toggle(false))
        advanceUntilIdle()
        assertEquals(false, preferences.state.value.privateExport)
    }

    private inner class DraftClient(val source: Client = Client()) : ChatClient by source {
        val writes = mutableListOf<SavedText.Draft>()
        val deleted = mutableListOf<Long>()
        var reads = 0
        var offline = false
        var onSave: suspend () -> Unit = {}
        val on = Change.Preferences(mapOf(Preference.DraftSync to Setting.Toggle(true)), featureLevel = 87)
        suspend fun register() = source.updates.emit(setOf(Change.Registered, on))
        suspend fun changed() = source.updates.emit(setOf(Change.Saved(CollectionKind.Drafts)))
        override suspend fun draftSnapshot(): List<SavedText.Draft> {
            reads++
            if (offline) throw ChatFailure(Problem.Network)
            return source.savedItems.filterIsInstance<SavedText.Draft>()
        }
        override suspend fun save(entry: SavedText): Long {
            val draft = entry as SavedText.Draft
            writes.add(draft)
            val id = draft.id ?: 40L + writes.size
            source.savedItems = source.savedItems.filterNot { it.id == id } + draft.copy(id = id, text = draft.text.messageBody())
            onSave()
            return id
        }
        override suspend fun delete(kind: CollectionKind, id: Long) {
            assertEquals(CollectionKind.Drafts, kind)
            deleted.add(id)
            source.savedItems = source.savedItems.filterNot { it.id == id }
        }
    }

    @Test fun `only edits with advertised sync create a debounced draft and later edits patch the same id`() = runTest {
        val client = DraftClient()
        var disk = emptyList<LocalDraft>()
        val store = WorkspaceStore(client, this, storage = DraftStorage(disk) { disk = it })
        val job = store.startRefreshing(); runCurrent()
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("private"))
        client.source.updates.emit(setOf(Change.Registered, client.on.copy(featureLevel = 86))); advanceUntilIdle()
        store.dispatch(Action.Edit("unsupported")); advanceUntilIdle()
        assertEquals(0, client.reads)
        client.register(); advanceUntilIdle()
        assertTrue(client.writes.isEmpty())
        store.dispatch(Action.Edit("one")); advanceTimeBy(800)
        store.dispatch(Action.Edit("\n  two \n")); advanceTimeBy(999)
        assertTrue(client.writes.isEmpty())
        advanceUntilIdle()
        assertEquals("\n  two \n", store.state.value.draft)
        assertNull(client.writes.single().id)
        assertEquals(41L, disk.single().sync?.base?.id)
        store.dispatch(Action.Edit("three")); store.dispatch(Action.Open(second)); advanceUntilIdle()
        assertEquals(41L, client.writes.last().id)
        assertEquals(first.key, client.writes.last().to?.key)
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Back); store.dispatch(Action.Edit("")); advanceUntilIdle()
        assertEquals(listOf(41L), client.deleted)
        assertTrue(store.localDrafts.value.isEmpty())
        assertEquals(0, client.source.sends)
        job.cancelAndJoin()
    }

    @Test fun `live draft edits advance a clean mirror but never replace concurrent local edits or recreate a deletion`() = runTest {
        val client = DraftClient()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing(); runCurrent(); client.register(); runCurrent()
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("initial")); advanceUntilIdle()
        val original = client.source.savedItems.single() as SavedText.Draft
        client.source.savedItems = listOf(original.copy(text = "remote")); client.changed(); advanceUntilIdle()
        assertEquals("remote", store.state.value.draft)
        store.dispatch(Action.Edit("local"))
        val other = original.copy(text = "new remote")
        client.source.savedItems = listOf(other); client.changed(); advanceUntilIdle()
        assertEquals(DraftSyncIssue.Conflict, store.draftSyncIssues.value.values.single())
        assertEquals("local", store.state.value.draft)
        store.library.open(CollectionKind.Drafts); runCurrent(); store.library.use(other); advanceUntilIdle()
        assertEquals("new remote", store.state.value.draft)
        assertEquals("local", store.localDrafts.value.single { it.parked != null }.text)
        client.source.savedItems = emptyList(); client.changed(); advanceUntilIdle()
        assertEquals(DraftSyncIssue.Conflict, store.draftSyncIssues.value.values.single())
        assertEquals("new remote", store.state.value.draft)
        assertEquals(1, client.writes.size)
        store.dispatch(Action.Edit("")); advanceUntilIdle()
        assertTrue(client.deleted.isEmpty()); assertEquals(0, client.source.sends)
        job.cancelAndJoin()
    }

    @Test fun `a cancelled create is journaled before dispatch and reconciled after restart without a duplicate or send`() = runTest {
        val client = DraftClient()
        var disk = emptyList<LocalDraft>()
        client.onSave = {
            assertEquals("first", disk.single().sync?.pending?.text)
            awaitCancellation()
        }
        val store = WorkspaceStore(client, this, storage = DraftStorage(disk) { disk = it })
        val job = store.startRefreshing(); runCurrent(); client.register(); runCurrent()
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("first")); advanceUntilIdle()
        store.dispatch(Action.Edit("latest")); runCurrent(); job.cancelAndJoin()
        assertEquals("latest", disk.single().text)
        val copy = client.source.savedItems
        client.source.savedItems = emptyList()
        client.onSave = {}
        val resumed = WorkspaceStore(client, this, storage = DraftStorage(disk) { disk = it })
        val secondJob = resumed.startRefreshing(); runCurrent(); client.register(); advanceUntilIdle()
        assertEquals(DraftSyncIssue.Unconfirmed, resumed.draftSyncIssues.value.values.single())
        assertEquals(1, client.writes.size)
        client.source.savedItems = copy; client.changed(); advanceUntilIdle()
        assertEquals(listOf(null, 41L), client.writes.map { it.id })
        assertEquals("latest", client.writes.last().text)
        assertNull(disk.single().sync?.pending); assertEquals(0, client.source.sends)
        secondJob.cancelAndJoin()
    }

    @Test fun `disconnection pauses drafts and disabling even briefly invalidates outstanding saves`() = runTest {
        val client = DraftClient()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing(); runCurrent(); client.register(); runCurrent()
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("before")); advanceTimeBy(500)
        client.source.updates.emit(setOf(Change.Disconnected)); runCurrent()
        store.dispatch(Action.Edit("offline")); advanceUntilIdle()
        assertTrue(client.writes.isEmpty())
        client.offline = true; client.register(); advanceUntilIdle()
        assertEquals(DraftSyncIssue.Unavailable, store.draftSyncIssues.value.values.single())
        client.offline = false; store.checkDraftSync(); advanceUntilIdle()
        assertEquals("offline", client.writes.single().text)
        store.dispatch(Action.Edit("keep locally"))
        client.source.updates.emit(setOf(client.on.copy(draftsCleared = true))); advanceUntilIdle()
        assertNull(store.localDrafts.value.single().sync)
        assertEquals("keep locally", store.state.value.draft)
        store.preferences.disableDraftSync(store.preferences.state.value); advanceUntilIdle()
        store.dispatch(Action.Edit("disabled")); advanceUntilIdle()
        assertEquals(1, client.writes.size); assertTrue(client.deleted.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun `an unrelated server copy is offered for review and successful delivery never deletes a changed copy`() = runTest {
        val client = DraftClient()
        val remote = SavedText.Draft(70, "independent", first, 123)
        client.source.savedItems = listOf(remote)
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing(); runCurrent(); client.register(); runCurrent()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertTrue(first.key in store.serverDraftDestinations.value)
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Edit("new reply")); advanceUntilIdle()
        assertEquals(DraftSyncIssue.Conflict, store.draftSyncIssues.value.values.single())
        assertTrue(client.writes.isEmpty())
        store.library.open(CollectionKind.Drafts); runCurrent(); store.library.use(remote); advanceUntilIdle()
        store.dispatch(Action.Send); runCurrent()
        client.source.savedItems = listOf(remote.copy(text = "different"))
        client.changed(); advanceUntilIdle()
        assertEquals(1, client.source.sends)
        assertTrue(client.deleted.isEmpty()); assertTrue(client.writes.isEmpty())
        assertEquals("new reply", store.localDrafts.value.single().text)
        job.cancelAndJoin()
    }

    @Test fun `muted directs pause sync and a changed recipient set cannot inherit the server link`() = runTest {
        val client = DraftClient()
        val me = client.source.me
        val person = Person(4, "Pat")
        val direct = Conversation.Direct.of(listOf(person), me)
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing(); runCurrent(); client.register(); runCurrent()
        store.dispatch(Action.Open(direct)); store.dispatch(Action.Edit("private reply"))
        client.source.updates.emit(setOf(Change.MutedUsers(setOf(person.id)))); advanceUntilIdle()
        assertTrue(client.writes.isEmpty())
        client.source.updates.emit(setOf(Change.MutedUsers(emptySet()))); advanceUntilIdle()
        assertEquals(direct.key, client.writes.single().to?.key)
        val original = client.source.savedItems.single() as SavedText.Draft
        val group = Conversation.Direct.of(listOf(me, person, Person(7, "Sam")), me)
        client.source.savedItems = listOf(original.copy(to = group))
        store.dispatch(Action.Edit("still private")); client.changed(); advanceUntilIdle()
        assertEquals(DraftSyncIssue.Conflict, store.draftSyncIssues.value.values.single())
        assertEquals("still private", store.localDrafts.value.single().text)
        assertEquals(1, client.writes.size)
        store.dispatch(Action.Edit("")); advanceUntilIdle()
        assertTrue(client.deleted.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun `reset during an outstanding create preserves the latest text and never replays the write`() = runTest {
        val client = DraftClient()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing(); runCurrent(); client.register(); runCurrent()
        val gate = CompletableDeferred<Unit>()
        client.onSave = { gate.await() }
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("original")); advanceUntilIdle()
        store.dispatch(Action.Edit("keep"))
        client.source.savedItems = emptyList()
        client.source.updates.emit(setOf(client.on.copy(draftsCleared = true))); runCurrent()
        gate.complete(Unit); advanceUntilIdle()
        assertEquals("keep", store.state.value.draft)
        assertNull(store.localDrafts.value.single().sync)
        assertEquals(1, client.writes.size)
        assertTrue(client.deleted.isEmpty())
        job.cancelAndJoin()
    }

    @Test fun `a late response follows its parked draft and only foreground account edits sync`() = runTest {
        val client = DraftClient()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing(); runCurrent(); client.register(); runCurrent()
        val gate = CompletableDeferred<Unit>()
        client.onSave = { gate.await() }
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("parked")); advanceUntilIdle()
        val original = store.localDrafts.value.single()
        assertTrue(store.putAside(original, store.state.value.visit))
        store.dispatch(Action.Edit("new reply")); gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(null, null), client.writes.map { it.id })
        store.dispatch(Action.Edit("updated")); advanceUntilIdle()
        assertEquals(42L, client.writes.last().id)
        assertEquals("parked", store.localDrafts.value.single { it.parked != null }.text)
        store.dispatch(Action.Edit("paused")); job.cancelAndJoin()
        val other = DraftClient()
        val another = WorkspaceStore(other, this)
        val visible = another.startRefreshing(); runCurrent(); other.register(); runCurrent()
        another.dispatch(Action.Open(first)); another.dispatch(Action.Edit("elsewhere")); advanceUntilIdle()
        assertEquals("elsewhere", other.writes.single().text)
        assertEquals("updated", client.writes.last().text)
        assertEquals(0, client.source.sends + other.source.sends)
        visible.cancelAndJoin()
    }

    @Test fun `disabling server drafts needs a current review and preserves local and in-progress text`() = runTest {
        val key = Preference.DraftSync
        val remote = SavedText.Draft(7, "Server", first, 123)
        val client = Client().apply { savedItems = listOf(remote) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Local"))
        runCurrent()
        val preferences = store.preferences
        val on = Change.Preferences(mapOf(key to Setting.Toggle(true)), featureLevel = 526)
        client.updates.emit(setOf(Change.Registered, on))
        advanceUntilIdle()
        val stale = preferences.state.value
        preferences.set(key, Setting.Toggle(false))
        assertNull(preferences.state.value.saving)
        client.updates.emit(setOf(Change.Preferences(mapOf(Preference.Clock24 to Setting.Toggle(true)))))
        advanceUntilIdle()
        preferences.disableDraftSync(stale)
        assertNull(preferences.state.value.saving)
        store.library.open(CollectionKind.Drafts)
        advanceUntilIdle()
        assertEquals(listOf(remote), store.library.state.value?.entries)
        preferences.disableDraftSync(preferences.state.value)
        advanceUntilIdle()
        assertNull(store.library.state.value)
        store.library.open(CollectionKind.Drafts)
        store.library.use(remote)
        assertNull(store.library.state.value)
        assertEquals("Local", store.state.value.draft)
        assertTrue(preferences.state.value.savedFeatures.available(CollectionKind.Snippets))
        client.updates.emit(setOf(on))
        advanceUntilIdle()
        val edit = remote.copy(text = "Unsaved revision")
        store.library.edit(edit)
        val beforeReset = preferences.state.value
        client.updates.emit(setOf(on.copy(draftsCleared = true)))
        advanceUntilIdle()
        assertTrue(preferences.state.value.savedFeatures.serverDrafts)
        preferences.disableDraftSync(beforeReset)
        assertNull(preferences.state.value.saving)
        assertEquals(edit.copy(id = null), store.library.state.value?.editing)
        client.updates.emit(setOf(Change.Preferences(mapOf(key to Setting.Toggle(false)))))
        advanceUntilIdle()
        store.library.save()
        advanceUntilIdle()
        assertEquals(edit.copy(id = null), store.library.state.value?.editing)
        assertEquals("Local", store.state.value.draft)
        store.library.back()
        assertNull(store.library.state.value)
        sync.cancelAndJoin()
    }

    @Test fun `opening an addressed draft preserves both local compositions and never sends`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val local = SavedText.Draft(6, "local", first, 122)
        val remote = SavedText.Draft(7, "remote", first, 123)
        client.savedItems = listOf(local, remote)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("local"))
        store.library.open(CollectionKind.Drafts); runCurrent()
        store.library.use(local)
        assertEquals("local", store.state.value.draft)
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(second))
        store.dispatch(Action.Edit("other"))
        store.library.open(CollectionKind.Drafts); runCurrent()
        store.library.use(remote.copy(to = second))
        assertEquals("other", store.state.value.draft)
        store.library.use(remote)
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertEquals("local\nremote", store.state.value.draft)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals("other", store.state.value.draft)
        assertEquals(0, client.sends)
    }

    @Test fun `send now backs up before cancellation preserves another draft and waits for an explicit send`() = runTest {
        var saved = emptyList<LocalDraft>()
        val client = Client()
        val to = Conversation.Direct.of(listOf(Person(2, "Sam")), client.me)
        val item = Delivery(DeliveryTarget.Message(to), "scheduled", 3165826990, 7)
        var cancels = 0
        val api = object : ChatClient by client {
            override suspend fun pending(kind: ScheduleKind) = listOf(item.copy(target = DeliveryTarget.Message(
                Conversation.Direct.of(to.people, me))))
            override suspend fun unschedule(kind: ScheduleKind, id: Long) {
                assertEquals(7L, id)
                assertEquals(ScheduleKind.Messages, kind)
                assertEquals("scheduled", saved.single { it.unconfirmedSchedule == id }.text)
                assertEquals("separate", saved.single { it.key == to.key }.text)
                cancels++
                delay(50)
            }
        }
        val store = WorkspaceStore(api, this, storage = DraftStorage(saved) { delay(80); saved = it })
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(to))
        store.dispatch(Action.Edit("separate"))
        store.dispatch(Action.Back)
        store.schedule.open(ScheduleKind.Messages)
        advanceUntilIdle()
        val listed = store.schedule.state.value!!.items.single()
        store.schedule.sendNow(listed)
        store.schedule.sendNow(listed)
        store.schedule.back()
        advanceUntilIdle()
        assertNull(store.schedule.state.value)
        assertEquals(1, cancels)
        assertEquals(0, client.sends)
        assertEquals(to.key, (store.state.value.screen as Screen.Thread).chat.key)
        assertEquals("scheduled", store.state.value.draft)
        assertEquals("separate", saved.single { it.parked != null }.text)
        assertTrue(saved.none { it.unconfirmedSchedule != null })
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(1, client.sends)
        assertEquals("separate", saved.single().text)
    }

    @Test fun `changed schedules muted targets and failed local backups stop before destructive cancellation`() = runTest {
        var failures = true
        var cancels = 0
        val dm = Conversation.Direct.of(listOf(Person(2, "Sam")), Person(1, "Alex"))
        val client = Client()
        val listed = Delivery(DeliveryTarget.Message(first), "one", 3165826990, 7)
        client.deliveries = listOf(listed)
        val api = object : ChatClient by client {
            override suspend fun unschedule(kind: ScheduleKind, id: Long) { cancels++ }
        }
        val store = WorkspaceStore(api, this, storage = DraftStorage(emptyList()) { if (failures) throw ChatFailure(Problem.Storage) })
        store.mutes.apply(setOf(2L))
        store.schedule.open(ScheduleKind.Messages)
        advanceUntilIdle()
        store.schedule.sendNow(listed)
        advanceUntilIdle()
        assertEquals(Problem.Storage, store.schedule.state.value!!.problem)
        assertTrue(store.localDrafts.value.isEmpty())
        failures = false
        val updated = listed.copy(target = DeliveryTarget.Message(dm))
        client.deliveries = listOf(updated)
        store.schedule.sendNow(listed)
        advanceUntilIdle()
        assertEquals(ScheduleNotice.Changed, store.schedule.state.value!!.notice)
        assertEquals(updated, store.schedule.state.value!!.items.single())
        store.schedule.sendNow(updated)
        advanceUntilIdle()
        assertEquals(ScheduleNotice.Blocked, store.schedule.state.value!!.notice)
        assertTrue(store.localDrafts.value.isEmpty())
        assertEquals(0, cancels)
        assertEquals(0, client.sends)
    }

    @Test fun `lost cancellation response leaves a separate copy that needs review even after restarting`() = runTest {
        var saved = emptyList<LocalDraft>()
        val item = Delivery(DeliveryTarget.Message(first), "Check me", 3165826990, 7)
        val client = Client().apply { deliveries = listOf(item) }
        var attempts = 0
        val api = object : ChatClient by client {
            override suspend fun unschedule(kind: ScheduleKind, id: Long) {
                attempts++
                client.deliveries = emptyList()
                throw ChatFailure(Problem.Network)
            }
        }
        fun restart() = WorkspaceStore(api, this, storage = DraftStorage(saved) { saved = it })
        val store = restart()
        store.mutes.apply(emptySet())
        store.schedule.open(ScheduleKind.Messages)
        advanceUntilIdle()
        store.schedule.sendNow(item)
        advanceUntilIdle()
        assertEquals(ScheduleNotice.Unconfirmed, store.schedule.state.value!!.notice)
        assertTrue(store.schedule.state.value!!.items.isEmpty())
        val copy = saved.single()
        assertEquals(7L, copy.unconfirmedSchedule)
        val restored = restart()
        restored.dispatch(Action.Open(first))
        restored.openDraft(copy)
        assertEquals("", restored.state.value.draft)
        restored.openDraft(copy, reviewed = true)
        advanceUntilIdle()
        assertNull(saved.single().unconfirmedSchedule)
        assertEquals("Check me", restored.state.value.draft)
        assertEquals(1, attempts)
        assertEquals(0, client.sends)
    }

    @Test fun `a schedule tap is single flight and failure keeps the draft for recovery`() = runTest {
        val client = Client().apply { fail = true }
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Later"))
        store.dispatch(Action.SendLater)
        store.schedule.save()
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(1, client.scheduled)
        assertEquals(Problem.Network, store.schedule.state.value?.problem)
        assertEquals("Later", store.state.value.draft)
        client.fail = false
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(15L, store.schedule.state.value?.confirmed?.id)
        assertEquals("", store.state.value.draft)
        assertEquals(0, client.sends)
    }

    @Test fun `composer audience checks ignore quotes code silent mentions and foreign links and key by complete references`() {
        val private = Channel(40, "releases", true)
        val state = Workspace(mutesLoaded = true, subscriptions = listOf(channel, private).associate { it.id to Subscription(it) })
        fun query(text: String, chat: Conversation = first) = state.audienceQuery(chat, text, "https://demo.example.org", 525)
        assertNull(query("@_**Lee|6** @_ *Team* @**topic** @**everyone** @Ma #**design**"))
        assertNull(query("`@**Lee|6**` \\@*Team*\n> @**Maya|2**\n````quote\n#**releases**\n````"))
        assertNull(query("https://other.example.org/#narrow/channel/40-releases http://demo.example.org/#narrow/channel/40"))
        assertNull(query("#**releases**", Conversation.Thread(private, "Status")))
        assertNull(query("@**Lee|6**", Conversation.Direct.of(listOf(Client().me), Client().me)))
        val input = "@**Lee|6** @*Team* #**releases>Android beta**"
        val refs = query(input)!!
        assertEquals(setOf("Lee|6"), refs.users)
        assertEquals(setOf("Team"), refs.groups)
        assertEquals(setOf(private), refs.links)
        assertEquals(refs, query("$input plus @**Lee|6** and other text"))
        assertEquals(refs.links, query("[link](#narrow/channel/40-releases/topic/A/near/22)")?.links)
        assertEquals(refs.links, query("https://demo.example.org/app/#narrow/channel/40-releases")?.links)
        assertFalse(refs.toString().contains("Lee"))
    }

    @Test fun `composer notices compare subscriber sets and recursive groups without revealing muted inactive or bot identities`() = runTest {
        val base = Client()
        val private = Channel(40, "releases", true)
        val state = Workspace(mutesLoaded = true, mutedUsers = setOf(6L), subscriptions = mapOf(40L to Subscription(private)))
        val pat = Person(2, "Pat")
        var members = setOf(1L, 3L)
        var linked = setOf(1L, 2L)
        var loads = 0
        var broken = false
        val client = object : ChatClient by base {
            override suspend fun subscriberIds(id: Long): Set<Long> {
                loads++
                if (id == 40L && broken) throw ChatFailure(Problem.Network)
                return if (id == 40L) linked else members
            }
            override suspend fun groups() = listOf(UserGroup(10, "Team", "", emptySet(), setOf(11)),
                UserGroup(11, "Sub", "", setOf(2L), setOf(10)))
            override suspend fun organizationUsersById(ids: Set<Long>): List<OrganizationUser> {
                assertFalse(6L in ids)
                return listOf(OrganizationUser(me, UserRole.Member, true), OrganizationUser(pat, UserRole.Member, true),
                    OrganizationUser(Person(6, "Hidden"), UserRole.Member, true), OrganizationUser(Person(4, "Bot"), UserRole.Bot, true),
                    OrganizationUser(Person(5, "Former"), UserRole.Member, false))
            }
        }
        val hints = ComposeAudience(client, this, ProfileSubscriptions(client, this)) { state }
        val text = "@**Pat|2** @**Hidden|6** @**Bot|4** @**Former|5** @*Team* #**releases**"
        fun show(content: String) = hints.show(state.audienceQuery(first, content, client.webOrigin, 525))
        show(text)
        advanceTimeBy(130)
        show("$text hello")
        advanceUntilIdle()
        assertEquals(2, loads)
        assertEquals(AudienceHints(listOf(pat), listOf("Team"), listOf(private)), hints.state.value)
        members = members + 2L
        linked = members + 7L
        hints.refresh()
        advanceUntilIdle()
        assertEquals(AudienceHints(), hints.state.value)
        broken = true
        hints.refresh()
        advanceUntilIdle()
        assertEquals(listOf(private), hints.state.value.privateLinks)
        assertEquals(Problem.Network, hints.state.value.problem)
        show("")
        assertEquals(AudienceHints(), hints.state.value)
    }

    @Test fun `subscribing a mentioned person checks current access and reconciles lost responses without sending or replaying`() = runTest {
        val base = Client()
        val pat = Person(2, "Pat")
        val rows = listOf(OrganizationUser(base.me, UserRole.Owner, true), OrganizationUser(pat, UserRole.Member, true))
        var info = ChannelInfo(channel)
        var joined = false
        var writes = 0
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = info
            override suspend fun organizationUsersById(ids: Set<Long>) = rows
            override suspend fun subscriptionUsers(id: Long) = rows
            override suspend fun subscriberIds(id: Long) = if (joined) setOf(1L, 2L) else setOf(1L)
            override suspend fun isSubscribed(user: Long, channel: Long): Boolean {
                withContext(NonCancellable) { delay(100) }
                return joined
            }
            override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?, notify: Boolean?) {
                assertTrue(join)
                assertEquals(pat, user)
                assertEquals(false, notify)
                writes++
                joined = true
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.UserPolicy(525)))
        advanceUntilIdle()
        val text = "Check @**Pat|2**"
        store.dispatch(Action.Edit(text))
        val audience = store.audience
        fun review() {
            audience.show(store.state.value.audienceQuery(first, text, client.webOrigin, 525)!!)
            advanceUntilIdle()
            audience.review(pat)
            assertEquals(pat, audience.state.value.review)
        }
        review()
        audience.confirm(null)
        assertFalse(audience.state.value.saving)
        audience.confirm(false)
        runCurrent()
        audience.show(null)
        advanceUntilIdle()
        assertEquals(0, writes)
        review()
        audience.confirm(false)
        runCurrent()
        base.updates.emit(setOf(Change.UserPolicy(525, addSubscribers = GroupPermission(emptySet(), emptySet()))))
        advanceUntilIdle()
        assertEquals(0, writes)
        review()
        info = info.copy(channel = channel.copy(private = true))
        audience.confirm(false)
        advanceUntilIdle()
        assertEquals(0, writes)
        assertTrue(audience.state.value.expired)
        info = ChannelInfo(channel)
        audience.refresh()
        review()
        audience.confirm(false)
        audience.confirm(false)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(AudienceHints(), audience.state.value)
        assertEquals(text, store.state.value.draft)
        assertEquals(0, base.sends)
        sync.cancelAndJoin()
    }

    private val wildcard = """<span class="user-mention channel-wildcard-mention" data-user-id="*">@all</span>"""

    @Test fun `wildcards only interrupt active large channel mentions and recheck even same size audience changes`() = runTest {
        val base = Client()
        var audience = (1L..15).toSet()
        var renders = 0
        var lists = 0
        val client = object : ChatClient by base {
            override suspend fun render(text: String): String {
                renders++
                return if ('`' in text) "<code>@**all**</code>" else wildcard
            }
            override suspend fun subscriberIds(id: Long): Set<Long> { lists++; return audience }
        }
        val store = WorkspaceStore(client, this)
        val checks = store.broadcasts
        fun send(text: String) {
            store.dispatch(Action.Edit(text))
            store.dispatch(Action.Send)
            advanceUntilIdle()
        }
        store.dispatch(Action.Open(Conversation.Direct.of(listOf(client.me), client.me)))
        send("@**all**")
        store.dispatch(Action.Open(first))
        send("@_**all** @_**topic** @**all|1**")
        assertEquals(0, renders)
        send("`@**all**`")
        assertEquals(0, lists)
        send("@**everyone**")
        assertEquals(4, base.sends)
        audience = audience + 16L
        send("@**channel**")
        val review = checks.state.value!!
        assertEquals(16, review.subscribers)
        assertEquals(BroadcastStep.Confirm, review.step)
        assertNull(store.localDrafts.value.single().retry)
        audience = audience - 16L + 17L
        checks.confirm(review)
        advanceUntilIdle()
        val changed = checks.state.value!!
        assertTrue(changed.changed)
        checks.confirm(review)
        advanceUntilIdle()
        assertSame(changed, checks.state.value)
        assertEquals(4, base.sends)
        checks.confirm(changed)
        checks.confirm(changed)
        advanceUntilIdle()
        assertEquals(5, base.sends)
        assertEquals("", store.state.value.draft)
        assertNull(checks.state.value)
    }

    @Test fun `rendered wildcard checks ignore quotes code silent spans and numeric mentions`() {
        val topic = """<span class="topic-mention">@topic</span>"""
        val examples = "<blockquote>$wildcard$topic</blockquote><pre>$wildcard</pre><code>$topic</code>" +
            wildcard.replace("user-mention", "user-mention silent") + wildcard.replace("*", "10")
        assertEquals(Wildcards(null, false), renderedBroadcast(examples))
        assertEquals(Wildcards("@all", true), renderedBroadcast(examples + wildcard + topic))
        assertEquals(Wildcards("@stream", false), renderedBroadcast(wildcard.replace(" channel-wildcard-mention", "").replace("@all", "@stream")))
    }

    @Test fun `topic mentions count distinct senders and reactors in the exact topic without warning the channel`() = runTest {
        val base = Client()
        var actors = 15L
        val client = object : ChatClient by base {
            override suspend fun render(text: String): String {
                assertEquals("@**topic**", text)
                return """<span class="topic-mention">@topic</span>"""
            }
            override suspend fun subscriberIds(id: Long): Set<Long> = error("not a channel mention")
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                val reactions = (3L..actors).map { Reaction(Emoji("wave"), it) }
                val post = Message(10, Person(2, "Sam"), first, 1, "", false, reactions = reactions + reactions)
                return Page(listOf(post, post.copy(id = 11, conversation = second, sender = Person(30, "Pat"))), true)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        runCurrent()
        val denied = Change.MessageRules(MessagePolicy(351, legacyBroadcast = 6))
        base.updates.emit(setOf(Change.Registered, denied))
        advanceUntilIdle()
        fun send() {
            store.dispatch(Action.Edit("\n@**topic**  "))
            store.dispatch(Action.Send)
            advanceUntilIdle()
        }
        send()
        assertEquals(1, base.sends)
        actors = 16L
        base.updates.emit(setOf(Change.History))
        advanceUntilIdle()
        send()
        assertEquals(BroadcastStep.Denied, store.broadcasts.state.value?.step)
        assertEquals("@topic", store.broadcasts.state.value?.mention)
        assertEquals("\n@**topic**  ", store.state.value.draft)
        store.broadcasts.close()
        base.updates.emit(setOf(Change.MessageRules(MessagePolicy(351, legacyBroadcast = 1))))
        advanceUntilIdle()
        send()
        assertEquals(2, base.sends)
        assertNull(store.broadcasts.state.value)
        sync.cancelAndJoin()
    }

    @Test fun `broadcast review respects current recursive and legacy permissions and cancels without sending`() = runTest {
        val base = Client()
        var failed = false
        val client = object : ChatClient by base {
            override suspend fun render(text: String) = wildcard
            override suspend fun subscriberIds(id: Long): Set<Long> {
                withContext(NonCancellable) { delay(100) }
                if (failed) throw ChatFailure(Problem.Network)
                return (1L..20).toSet()
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        val checks = store.broadcasts
        store.dispatch(Action.Open(first))
        runCurrent()
        val policy = MessagePolicy(352, broadcast = GroupPermission(emptySet(), setOf(11)))
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(policy)))
        store.dispatch(Action.Edit("@**stream**"))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(BroadcastStep.Denied, checks.state.value?.step)
        checks.close()
        base.groups = listOf(UserGroup(11, "A", "", emptySet(), setOf(12)), UserGroup(12, "B", "", setOf(1), emptySet()))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        val permitted = checks.state.value!!
        assertEquals(BroadcastStep.Confirm, permitted.step)
        base.updates.emit(setOf(Change.Groups))
        runCurrent()
        checks.confirm(permitted)
        advanceUntilIdle()
        assertEquals(BroadcastStep.Changed, checks.state.value?.step)
        checks.close()
        failed = true
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(BroadcastStep.Failed, checks.state.value?.step)
        checks.close()
        failed = false
        store.dispatch(Action.Send)
        runCurrent()
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertNull(checks.state.value)
        assertEquals(0, base.sends)
        assertEquals("@**stream**", store.localDrafts.value.single().text)
        assertFalse(client.mayBroadcast(MessagePolicy(351, legacyBroadcast = 5)))
        base.admin = true
        assertTrue(client.mayBroadcast(MessagePolicy(351, legacyBroadcast = 5)))
        assertFalse(client.mayBroadcast(MessagePolicy(351, legacyBroadcast = 6)))
        sync.cancelAndJoin()
    }

    @Test fun `broadcast approval is specific to the exact edit or scheduled time and never applies to another action`() = runTest {
        val base = Client().apply { linked = first }
        var edits = 0
        val client = object : ChatClient by base {
            override suspend fun render(text: String) = wildcard
            override suspend fun subscriberIds(id: Long) = (1L..16L).toSet()
            override suspend fun change(id: Long, change: MessageChange) { edits++ }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        val checks = store.broadcasts
        store.dispatch(Action.Open(first))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525, editing = true))))
        advanceUntilIdle()
        val text = "@**all** Demo update"
        store.dispatch(Action.Edit(text))
        store.dispatch(Action.SendLater)
        store.schedule.save()
        advanceUntilIdle()
        val review = checks.state.value!!
        assertEquals(BroadcastAction.Schedule, review.action)
        val item = store.schedule.state.value!!.editing!!
        store.schedule.edit(item.copy(at = item.at + 600))
        checks.confirm(review)
        advanceUntilIdle()
        assertEquals(0, base.scheduled)
        checks.close()
        store.schedule.save()
        advanceUntilIdle()
        checks.confirm(checks.state.value!!)
        advanceUntilIdle()
        assertEquals(1, base.scheduled)
        store.schedule.close()
        store.dispatch(Action.Find("hello"))
        advanceUntilIdle()
        store.dispatch(Action.Inspect(3, Detail.Edit))
        advanceUntilIdle()
        store.updateEdit(store.state.value.inspection!!, Selection(text, 0))
        val save = Action.ChangeMessage(3, MessageChange.Edit("original", text))
        store.dispatch(save)
        advanceUntilIdle()
        assertEquals(BroadcastAction.Edit, checks.state.value?.action)
        assertEquals(0, edits)
        checks.close()
        assertEquals(text, store.state.value.inspection?.edit?.text)
        store.dispatch(save)
        advanceUntilIdle()
        checks.confirm(checks.state.value!!)
        advanceUntilIdle()
        assertEquals(1, edits)
        assertEquals(0, base.sends)
        sync.cancelAndJoin()
    }

    @Test fun `DM authorization includes the sender and nested recipient grants with bot and self exceptions`() = runTest {
        val base = Client()
        val maya = Person(2, "Maya")
        val bot = Person(7, "Bot")
        val other = Person(4, "Robin")
        var fetches = 0
        val client = object : ChatClient by base {
            override suspend fun groups(): List<UserGroup> = error("Guests cannot list managed groups")
            override suspend fun permissionGroups(): List<UserGroup> {
                fetches++
                return listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Design", "", setOf(2), emptySet()))
            }
            override suspend fun organizationUsersById(ids: Set<Long>) = listOf(me, maya, other, bot).filter { it.id in ids }.map {
                OrganizationUser(it, if (it == bot) UserRole.Bot else UserRole.Guest, true)
            }
        }
        val check = PostingCheck(client)
        val nested = GroupPermission(emptySet(), setOf(11))
        val mine = GroupPermission(setOf(1), emptySet())
        val none = GroupPermission(emptySet(), emptySet())
        val rules = DirectRules(nested, mine)
        fun chat(vararg people: Person) = Conversation.Direct.of(people.toList(), base.me)
        assertNull(check.direct(chat(base.me), rules))
        assertNull(check.direct(chat(other), DirectRules(mine, mine)))
        assertEquals(0, fetches)
        assertNull(check.direct(chat(maya, other), rules))
        assertEquals(PostingIssue.DirectStart, check.direct(chat(maya), DirectRules(nested, nested)))
        assertEquals(PostingIssue.DirectDenied, check.direct(chat(other, bot), rules))
        assertNull(check.direct(chat(bot), DirectRules(none, none)))
        assertEquals(1, fetches)
        assertEquals(PostingIssue.Retry, check.direct(chat(other), DirectRules(GroupPermission(emptySet(), setOf(50)), mine)))
        assertEquals(PostingIssue.DirectDenied, check.direct(chat(other), DirectRules(legacy = 2)))
        assertNull(check.direct(chat(other), DirectRules(legacy = 1)))
        val robot = PostingCheck(object : ChatClient by client { override val me = bot })
        assertNull(robot.direct(Conversation.Direct.of(listOf(maya), bot), DirectRules(none, none)))
    }

    @Test fun `DM restrictions preserve the draft and recheck exact history and membership on live changes`() = runTest {
        val client = Client()
        val maya = Person(2, "Maya")
        val theo = Person(3, "Theo")
        client.directory = listOf(client.me, maya, theo)
        val direct = Conversation.Direct.of(listOf(maya), client.me)
        val group = Conversation.Direct.of(listOf(theo, maya), client.me)
        val member = UserGroup(11, "Team", "", setOf(2), emptySet())
        client.groups = listOf(member)
        val rules = DirectRules(GroupPermission(emptySet(), setOf(11)), GroupPermission(emptySet(), emptySet()))
        val previous = Message(8, maya, direct, 1, "hello", false)
        var page = Page(emptyList(), true, historyLimited = true)
        client.pageFor = { feed, _ -> if ((feed as? Feed.Chat)?.conversation?.key == group.key) page else Page(listOf(previous), true) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(emptyList()), Change.MessageRules(MessagePolicy(530, direct = rules)),
            Change.Calls(CallOptions(CallProvider.Jitsi))))
        store.dispatch(Action.Open(group)); advanceUntilIdle()
        fun issue() = store.state.value.postingIssue(group)
        store.dispatch(Action.Edit("keep this"))
        assertEquals(PostingIssue.DirectHistory, issue())
        for (incomplete in listOf(Page(emptyList(), false), Page(emptyList(), true, newest = false), Page(listOf(previous), true))) {
            page = incomplete
            store.dispatch(Action.Refresh); advanceUntilIdle()
            assertEquals(PostingIssue.DirectHistory, issue())
        }
        page = Page(emptyList(), true)
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(PostingIssue.DirectStart, issue())
        store.dispatch(Action.Send)
        assertTrue(store.state.value.outgoing.isEmpty())
        val incoming = previous.copy(id = 9, conversation = group)
        client.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(MessageUpdate.New(incoming)))))
        advanceUntilIdle()
        assertNull(issue())
        assertTrue(store.canAttachUpload())
        store.calls.open()
        assertNotNull(store.calls.editor.value)
        store.dispatch(Action.SendLater)
        assertNotNull(store.schedule.state.value?.editing)
        client.groups = listOf(member.copy(members = emptySet()))
        client.updates.emit(setOf(Change.Groups)); advanceUntilIdle()
        assertEquals(PostingIssue.DirectDenied, issue())
        assertFalse(store.canAttachUpload())
        assertNull(store.calls.editor.value)
        store.schedule.save(); store.schedule.back()
        store.dispatch(Action.Send); advanceUntilIdle()
        assertEquals(0, client.scheduled)
        assertEquals(0, client.sends)
        assertEquals("keep this", store.state.value.draft)
        client.updates.emit(setOf(Change.MessageRules(MessagePolicy(530, direct = rules.copy(authorize = GroupPermission(setOf(1), emptySet()))))))
        advanceUntilIdle()
        assertNull(issue())
        store.dispatch(Action.Send); advanceUntilIdle()
        assertEquals(1, client.sends)
        sync.cancelAndJoin()
    }

    @Test fun `forwarding and incoming shares check the exact DM before uploading or displacing a reply`() = runTest {
        val client = Client()
        val maya = Person(2, "Maya")
        client.directory = listOf(client.me, maya)
        val direct = Conversation.Direct.of(listOf(maya), client.me)
        val permitted = GroupPermission(setOf(1), emptySet())
        val nobody = GroupPermission(emptySet(), emptySet())
        fun policy(grant: GroupPermission) = Change.MessageRules(MessagePolicy(530, direct = DirectRules(grant, nobody)))
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(emptyList()), policy(permitted)))
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("stay here"))
        var page = Page(emptyList(), true)
        client.pageFor = { feed, position ->
            assertEquals(direct.key, (feed as Feed.Chat).conversation.key)
            assertEquals(Position.Latest, position)
            page
        }
        val picker = store.quotes
        picker.open(3, true)
        picker.direct(); advanceUntilIdle()
        picker.toggleRecipient(maya); picker.reviewPeople(); advanceUntilIdle()
        assertEquals(PostingIssue.DirectStart, picker.state.value?.posting)
        picker.close()
        page = Page(listOf(Message(7, maya, direct, 10, "hello", false)), true)
        store.share("caption", listOf(document("file")))
        picker.direct(); advanceUntilIdle()
        picker.toggleRecipient(maya); picker.reviewPeople(); advanceUntilIdle()
        assertEquals(QuoteStep.Review, picker.state.value?.step)
        client.updates.emit(setOf(policy(nobody))); advanceUntilIdle()
        picker.compose(); advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, picker.state.value?.problem)
        assertNull(picker.state.value?.files?.single()?.result)
        assertEquals("stay here", store.state.value.draft)
        sync.cancelAndJoin()
    }

    @Test fun `posting and topic creation are independent and live membership changes preserve drafts`() = runTest {
        val client = Client()
        val parent = UserGroup(11, "Team", "", emptySet(), setOf(12))
        val child = UserGroup(12, "Writers", "", setOf(client.me.id), emptySet())
        client.groups = listOf(parent, child)
        val grants = PostingRules(GroupPermission(emptySet(), setOf(11)), GroupPermission(emptySet(), emptySet()))
        val subscription = Subscription(channel, posting = grants)
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        suspend fun update(vararg changes: Change) {
            client.updates.emit(changes.toSet())
            advanceUntilIdle()
        }
        update(Change.Registered, Change.Subscriptions(listOf(subscription)),
            Change.PrivacySettings(mapOf(Privacy.ChannelTyping to true), TypingTiming()))
        store.dispatch(Action.Open(second))
        advanceUntilIdle()
        assertEquals(PostingIssue.RepliesOnly, store.state.value.postingIssue(second))
        store.dispatch(Action.Edit("new topic"))
        store.dispatch(Action.Typing())
        store.dispatch(Action.Send)
        runCurrent()
        assertTrue(client.indicators.isEmpty())
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        assertNull(store.state.value.postingIssue(first))
        store.dispatch(Action.Edit("reply"))
        store.dispatch(Action.SendLater)
        assertNotNull(store.schedule.state.value?.editing)
        client.groups = listOf(parent, child.copy(members = emptySet()))
        update(Change.Groups)
        assertEquals(PostingIssue.ReadOnly, store.state.value.postingIssue(first))
        store.schedule.save()
        store.schedule.back()
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(0, client.scheduled)
        assertEquals(0, client.sends)
        assertEquals("reply", store.state.value.draft)
        update(Change.Channels)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(1, client.sends)
        store.dispatch(Action.Back)
        assertEquals("new topic", store.state.value.draft)
        assertNull(store.state.value.postingIssue(second))
        sync.cancelAndJoin()
    }

    @Test fun `guest access private history and legacy posting policy do not imply an administrative bypass`() = runTest {
        val base = Client()
        var role = UserRole.Guest
        val me = GroupPermission(setOf(base.me.id), emptySet())
        var info = ChannelInfo(channel, post = me)
        val client = object : ChatClient by base {
            override suspend fun currentRole() = role
            override suspend fun channelInfo(id: Long) = info
        }
        suspend fun issue() = PostingCheck(client).issue(info.channel, null)
        assertEquals(PostingIssue.Join, issue())
        info = info.copy(webPublic = true)
        assertNull(issue())
        role = UserRole.Member
        info = info.copy(webPublic = false)
        assertNull(issue())
        info = info.copy(channel = channel.copy(private = true))
        assertEquals(PostingIssue.Join, issue())
        info = info.copy(permissions = SubscriberPermissions(subscribe = me))
        assertNull(issue())
        info = info.copy(sharedHistory = false)
        assertEquals(PostingIssue.Join, issue())
        info = ChannelInfo(channel, legacyPost = 4)
        assertEquals(PostingIssue.ReadOnly, issue())
        role = UserRole.Moderator
        assertNull(issue())
        role = UserRole.Owner
        info = info.copy(post = GroupPermission(emptySet(), emptySet()))
        assertEquals(PostingIssue.ReadOnly, issue())
    }

    @Test fun `a late posting lookup cannot disable another chat and failed checks can be retried`() = runTest {
        val base = Client()
        var fail = false
        val restricted = Subscription(channel, posting = PostingRules(post = GroupPermission(emptySet(), setOf(8))))
        val client = object : ChatClient by base {
            override suspend fun subscriptions() = listOf(restricted)
            override suspend fun groups(): List<UserGroup> {
                withContext(NonCancellable) { delay(100) }
                if (fail) throw ChatFailure(Problem.Network)
                return emptyList()
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(restricted))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        assertEquals(PostingIssue.Checking, store.state.value.posting)
        store.dispatch(Action.Open(Conversation.Direct.of(listOf(client.me), client.me)))
        advanceUntilIdle()
        assertNull(store.state.value.posting)
        fail = true
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(PostingIssue.Retry, store.state.value.posting)
        fail = false
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertEquals(PostingIssue.ReadOnly, store.state.value.posting)
        sync.cancelAndJoin()
    }

    @Test fun `missing registration subscriptions and manual refresh discard stale posting grants`() = runTest {
        val base = Client()
        val allowed = Subscription(channel)
        val denied = Subscription(channel, posting = PostingRules(post = GroupPermission(emptySet(), emptySet())))
        var latest = denied
        val client = object : ChatClient by base {
            override suspend fun subscriptions(): List<Subscription> {
                val snapshot = latest
                withContext(NonCancellable) { delay(100) }
                return listOf(snapshot)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(allowed))))
        advanceUntilIdle()
        store.dispatch(Action.Edit("unsent"))
        base.updates.emit(setOf(Change.Registered))
        runCurrent()
        assertEquals(PostingIssue.Checking, store.state.value.posting)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(PostingIssue.ReadOnly, store.state.value.posting)
        latest = allowed
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertNull(store.state.value.posting)
        store.dispatch(Action.Refresh)
        base.updates.emit(setOf(Change.Subscriptions(listOf(denied))))
        advanceUntilIdle()
        assertEquals(PostingIssue.ReadOnly, store.state.value.posting)
        assertEquals(denied, store.state.value.subscriptions[channel.id])
        assertEquals(0, base.sends)
        assertEquals("unsent", store.state.value.draft)
        sync.cancelAndJoin()
    }

    @Test fun `empty anchored windows check topic existence for replies and forget a deleted or moved topic`() = runTest {
        val base = Client()
        val restricted = Subscription(channel, posting = PostingRules(create = GroupPermission(emptySet(), emptySet())))
        val general = Conversation.Thread(channel, "")
        base.pageFor = { _, _ -> Page(emptyList(), oldest = true, historyLimited = true) }
        var topics = listOf(Topic("INBOX", 2), Topic("", 3))
        var refreshes = 0
        val client = object : ChatClient by base {
            override suspend fun subscriptions(): List<Subscription> {
                refreshes++
                delay(50)
                return listOf(restricted)
            }
            override suspend fun topics(channel: Channel): List<Topic> {
                val snapshot = topics
                withContext(NonCancellable) { delay(100) }
                return snapshot
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(restricted))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first, 22))
        runCurrent()
        assertEquals(PostingIssue.Checking, store.state.value.postingIssue(first))
        advanceUntilIdle()
        assertNull(store.state.value.postingIssue(first))
        assertEquals(PostingIssue.RepliesOnly, store.state.value.newTopicIssue(channel))
        store.dispatch(Action.Edit("retained"))
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertEquals(1, refreshes)
        assertNull(store.state.value.postingIssue(first))
        topics = listOf(Topic("", 3))
        base.updates.emit(setOf(Change.History))
        advanceUntilIdle()
        assertEquals(PostingIssue.RepliesOnly, store.state.value.postingIssue(first))
        store.dispatch(Action.Send)
        assertEquals("retained", store.state.value.draft)
        store.dispatch(Action.Open(general))
        advanceUntilIdle()
        assertNull(store.state.value.postingIssue(general))
        store.dispatch(Action.Open(first))
        runCurrent()
        store.dispatch(Action.Open(Conversation.Direct.of(listOf(client.me), client.me)))
        advanceUntilIdle()
        assertNull(store.state.value.posting)
        assertEquals(0, base.sends)
        sync.cancelAndJoin()
    }

    @Test fun `new topic entry from channel feeds and replies requires current creation permission`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val joined = Subscription(channel)
        val replies = joined.copy(posting = PostingRules(create = GroupPermission(emptySet(), emptySet())))
        client.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(joined))))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("reply draft"))
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        assertNull(store.state.value.newTopicIssue(channel))
        client.updates.emit(setOf(Change.Subscriptions(listOf(replies))))
        advanceUntilIdle()
        assertEquals(PostingIssue.RepliesOnly, store.state.value.newTopicIssue(channel))
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals("reply draft", store.state.value.draft)
        assertNull(store.state.value.postingIssue(first))
        assertEquals(PostingIssue.RepliesOnly, store.state.value.newTopicIssue(channel))
        client.updates.emit(setOf(Change.Subscriptions(listOf(joined))))
        advanceUntilIdle()
        assertNull(store.state.value.newTopicIssue(channel))
        assertEquals(PostingIssue.Unavailable, store.state.value.newTopicIssue(channel.copy(name = "renamed")))
        store.dispatch(Action.OpenFeed(channel))
        client.updates.emit(setOf(Change.Subscriptions(emptyList())))
        advanceUntilIdle()
        assertEquals(PostingIssue.Unavailable, store.state.value.newTopicIssue(channel))
        sync.cancelAndJoin()
    }

    @Test fun `offscreen posting checks prevent new topics during sharing rescheduling and send now`() = runTest {
        val base = Client()
        val item = Delivery(DeliveryTarget.Message(second), "scheduled", 3165826990, 7)
        base.deliveries = listOf(item)
        var cancels = 0
        val subscription = Subscription(channel, posting = PostingRules(create = GroupPermission(emptySet(), emptySet())))
        val client = object : ChatClient by base {
            override suspend fun subscriptions() = listOf(subscription)
            override suspend fun unschedule(kind: ScheduleKind, id: Long) { cancels++ }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(subscription))))
        advanceUntilIdle()
        store.share("share")
        store.quotes.channel(channel)
        advanceUntilIdle()
        store.quotes.reviewTopic(second.topic)
        assertEquals(QuoteStep.Topic, store.quotes.state.value?.step)
        store.quotes.reviewTopic(first.topic.uppercase())
        assertEquals(QuoteStep.Review, store.quotes.state.value?.step)
        base.channelTopics = emptyList()
        store.quotes.compose()
        advanceUntilIdle()
        assertEquals(Problem.QuoteUnavailable, store.quotes.state.value?.problem)
        store.quotes.close()
        store.schedule.open(ScheduleKind.Messages)
        advanceUntilIdle()
        store.schedule.edit(item)
        store.schedule.save()
        advanceUntilIdle()
        assertEquals(PostingIssue.RepliesOnly, store.schedule.state.value?.posting)
        assertEquals(0, base.scheduled)
        store.schedule.back()
        store.schedule.sendNow(item)
        advanceUntilIdle()
        assertEquals(ScheduleNotice.Blocked, store.schedule.state.value?.notice)
        assertEquals(0, cancels)
        assertTrue(store.localDrafts.value.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `general chat keeps its empty key and draft when organization and channel rules change`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        val rules = TopicRules("general chat", true, 6, true)
        val empty = Conversation.Thread(channel, "")
        suspend fun policy(allow: Boolean, policy: TopicPolicy) {
            client.updates.emit(setOf(Change.Topics(rules.copy(allowEmpty = allow)), Change.Subscriptions(listOf(Subscription(channel, topics = policy)))))
            advanceUntilIdle()
        }
        policy(true, TopicPolicy.Inherit)
        store.dispatch(Action.Open(empty))
        store.dispatch(Action.Edit("Unsent"))
        store.dispatch(Action.SendLater)
        assertEquals(DeliveryTarget.Message(empty), store.schedule.state.value!!.editing!!.target)
        policy(false, TopicPolicy.Inherit)
        store.schedule.save()
        store.schedule.close()
        store.dispatch(Action.SendLater)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(0, client.scheduled)
        assertEquals(0, client.sends)
        assertNull(store.schedule.state.value)
        assertEquals(TopicIssue.Required, store.state.value.topicIssue(empty))
        policy(false, TopicPolicy.AllowEmpty)
        assertNull(store.state.value.topicIssue(empty))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Separate"))
        store.dispatch(Action.Back)
        assertEquals("Unsent", store.state.value.draft)
        assertEquals("general chat", store.state.value.topicRules.emptyLabel)
        policy(true, TopicPolicy.RequireName)
        assertEquals(TopicIssue.Required, store.state.value.topicIssue(empty))
        policy(false, TopicPolicy.GeneralOnly)
        assertEquals(TopicIssue.GeneralOnly, store.state.value.topicIssue(first))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(1, client.sends)
        assertEquals("", store.state.value.draft)
        sync.cancel()
    }

    @Test fun `live topic moves gate replies and scheduling until reviewed and survive a restart with both drafts`() = runTest {
        val client = Client()
        var saved = emptyList<LocalDraft>()
        fun restart() = WorkspaceStore(client, this, storage = DraftStorage(saved) { saved = it })
        val store = restart()
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(second))
        store.dispatch(Action.Edit("Destination"))
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Source"))
        store.dispatch(Action.SendLater)
        advanceUntilIdle()
        client.updates.emit(setOf(Change.PrivacySettings(mapOf(Privacy.ChannelTyping to true), TypingTiming())))
        val rename = TopicMove(first.key, channel.id, "", 2, MoveRange.FromHere)
        val next = TopicMove(rename.to, channel.id, second.topic, 3, MoveRange.EntireTopic)
        client.updates.emit(setOf(Change.History, Change.TopicMoves(listOf(rename, next))))
        advanceUntilIdle()
        store.dispatch(Action.Edit("Source updated"))
        store.schedule.save()
        store.schedule.close()
        store.dispatch(Action.Typing())
        store.dispatch(Action.SendLater)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertNull(store.schedule.state.value)
        assertEquals(0, client.scheduled)
        assertEquals(0, client.sends)
        assertTrue(client.indicators.isEmpty())
        assertEquals("Source updated", store.state.value.draft)
        sync.cancel()
        val restored = restart()
        restored.openDraft(saved.single { it.key == first.key })
        val move = restored.state.value.topicMoves.getValue(first.key)
        assertEquals(MoveRange.FromHere, move.range)
        assertEquals(second.key, move.to)
        restored.dispatch(Action.ReviewMove(move))
        advanceUntilIdle()
        val review = restored.state.value.moveReview!!
        assertEquals(second, review.destination)
        restored.dispatch(Action.FollowMove(review, transfer = true))
        advanceUntilIdle()
        assertEquals(Screen.Thread(second, 3), restored.state.value.screen)
        assertEquals("Source updated", restored.state.value.draft)
        assertEquals("Destination", saved.single { it.parked != null }.text)
        assertTrue(saved.all { it.chat.key == second.key && it.redirect == null })
        restored.dispatch(Action.Back)
        assertEquals("", restored.state.value.draft)
        assertEquals(0, client.sends)
    }

    @Test fun `delayed move checks cannot redirect navigation or transfer a draft to a different audience`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        val move = TopicMove(first.key, channel.id, second.topic, 2, MoveRange.EntireTopic)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Here"))
        advanceUntilIdle()
        client.updates.emit(setOf(Change.History, Change.TopicMoves(listOf(move))))
        store.dispatch(Action.ReviewMove(move))
        runCurrent()
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertNull(store.state.value.moveReview)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.ReviewMove(move))
        advanceUntilIdle()
        val review = store.state.value.moveReview!!
        client.linked = Conversation.Direct.of(listOf(client.me), client.me)
        store.dispatch(Action.FollowMove(review, true))
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.state.value.moveReview?.problem)
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertEquals(first, store.localDrafts.value.single().chat)
        val onward = TopicMove(second.key, 20, "Another", 2, MoveRange.EntireTopic)
        client.updates.emit(setOf(Change.TopicMoves(listOf(onward))))
        advanceUntilIdle()
        assertNull(store.state.value.moveReview)
        store.dispatch(Action.StayHere(move))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(0, client.sends)
        store.dispatch(Action.StayHere(store.state.value.topicMoves.getValue(first.key)))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(1, client.sends)
        sync.cancel()
    }

    @Test fun `an uncertain delivery stays with its original request when following moved messages`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Uncertain"))
        client.fail = true
        store.dispatch(Action.Send)
        advanceUntilIdle()
        val attempt = store.localDrafts.value.single().retry!!
        client.fail = false
        val move = TopicMove(first.key, channel.id, second.topic, 2, MoveRange.EntireTopic)
        client.updates.emit(setOf(Change.TopicMoves(listOf(move))))
        store.dispatch(Action.ReviewMove(move))
        advanceUntilIdle()
        val review = store.state.value.moveReview!!
        store.dispatch(Action.FollowMove(review, true))
        advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        store.dispatch(Action.FollowMove(review, false))
        advanceUntilIdle()
        assertEquals(Screen.Thread(second, 2), store.state.value.screen)
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Back)
        assertEquals("Uncertain", store.state.value.draft)
        assertEquals(attempt, store.localDrafts.value.single().retry)
        assertEquals(1, client.sends)
        sync.cancel()
    }

    @Test fun `topic moves combine recursive grants with independent resolution destination and time rules`() = runTest {
        val base = Client().apply {
            groups = listOf(UserGroup(11, "Team", "", emptySet(), setOf(12)), UserGroup(12, "Review", "", setOf(1), emptySet()))
        }
        val permit = GroupPermission(emptySet(), setOf(11))
        val deny = GroupPermission(emptySet(), emptySet())
        val source = ChannelInfo(channel, move = MoveGroups(across = permit))
        val target = ChannelInfo(Channel(20, "engineering"), move = MoveGroups(within = permit), post = deny)
        val policy = MessagePolicy(525, move = MovePolicy(withinLimit = 120, acrossLimit = 30))
        val crossing = Move(3, first, second.copy(channel = target.channel), MoveRange.One)
        val resolve = crossing.copy(to = first.toggleResolved(), range = MoveRange.EntireTopic)
        val check = MessageCheck(base, policy)
        val here = check.access(source)
        assertTrue(here.across)
        assertFalse(here.within)
        assertEquals(MoveIssue.Resolve, here.issue(resolve, 0, 1000))
        assertEquals(MoveIssue.Post, check.access(source, target).issue(crossing, 990, 1000))
        assertEquals(MoveIssue.Post, check.access(source, target.copy(post = null)).issue(crossing, 990, 1000))
        val allowed = check.access(source, target.copy(post = permit))
        assertNull(allowed.issue(crossing, 971, 1000))
        assertEquals(MoveIssue.Expired, allowed.issue(crossing, 970, 1000))
        val local = ChannelInfo(channel, move = MoveGroups(resolve = permit))
        assertNull(check.access(local).issue(resolve, 0, 1000))
        assertFalse(MessageCheck(base, policy.copy(level = 401)).access(local).resolve)
        assertFalse(MessageCheck(base, policy.copy(level = 395)).access(source).across)
        val old = policy.copy(level = 366, move = MovePolicy(MoveGroups(within = permit)))
        assertTrue(MessageCheck(base, old).access(source).resolve)
        val legacy = MessageCheck(base, MessagePolicy(250, move = MovePolicy(legacyWithin = 1, legacyAcross = 2))).access(source)
        assertTrue(legacy.resolve)
        assertFalse(legacy.across)
        base.admin = true
        val admin = MessageCheck(base, policy).access(source)
        assertTrue(admin.within && admin.across && !admin.resolve)
        assertNull(admin.issue(crossing, 0, 1000))
        assertEquals(first, first.copy(topic = "✔ ✔✔ Inbox").toggleResolved())
    }

    @Test fun `moving a search hit refreshes the same query and leaves offscreen drafts for review`() = runTest {
        val base = Client().apply { linked = first; admin = true }
        val writes = mutableListOf<Move>()
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, createTopic = GroupPermission(setOf(1), emptySet()))
            override suspend fun move(move: Move) { writes += move; base.linked = move.to }
        }
        base.pageFor = { _, _ -> Page(listOf(Message(20, base.me, base.linked, 0, "hello", false)), false) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525))))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Original draft"))
        store.dispatch(Action.Find("id:20"))
        advanceUntilIdle()
        val view = store.state.value
        assertTrue(view.screen is Screen.Results)
        val source = store.messageAccess(view.messages.single()).move!!
        store.dispatch(Action.MoveMessage(source))
        advanceUntilIdle()
        val editor = store.state.value.moving!!
        assertEquals(Move(20, first, first, MoveRange.One), editor.move)
        val whole = editor.move.copy(to = second, range = MoveRange.EntireTopic)
        store.dispatch(Action.EditMove(whole))
        store.dispatch(Action.ConfirmMove)
        advanceUntilIdle()
        assertEquals(listOf(whole), writes)
        assertNull(store.state.value.moving)
        assertEquals(view.visit, store.state.value.visit)
        assertEquals(view.screen, store.state.value.screen)
        assertEquals(second, store.state.value.messages.single().conversation)
        assertEquals(first, store.localDrafts.value.single().chat)
        store.dispatch(Action.Back)
        assertEquals("Original draft", store.state.value.draft)
        assertEquals(second.key, store.state.value.topicMoves[first.key]?.to)
        sync.cancelAndJoin()
    }

    @Test fun `feed move reviews reject revoked permission stale visits hidden authors and navigation during confirmation`() = runTest {
        val base = Client().apply { linked = first; admin = true }
        val writes = mutableListOf<Move>()
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, createTopic = GroupPermission(setOf(1), emptySet()))
            override suspend fun move(move: Move) { writes += move }
        }
        val author = Person(2, "Sam")
        val row = Message(20, author, first, 0, "hello", false)
        base.pageFor = { _, _ -> Page(listOf(row, row.copy(id = 21, conversation = Conversation.Direct.of(listOf(author), base.me))), false) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.MessageRules(MessagePolicy(525))))
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        suspend fun review() = Action.MoveMessage(store.messageAccess(row).move!!)
        assertNull(store.messageAccess(store.state.value.messages.last()).move)
        val before = review()
        store.dispatch(Action.Find("id:20"))
        store.dispatch(Action.Back)
        advanceUntilIdle()
        store.dispatch(before)
        assertNull(store.state.value.moving)
        val revoked = review()
        base.admin = false
        base.updates.emit(setOf(Change.AccountChanged))
        advanceUntilIdle()
        store.dispatch(revoked)
        store.dispatch(review())
        assertNull(store.state.value.moving)
        base.admin = true
        store.dispatch(review())
        advanceUntilIdle()
        val move = Move(20, first, second, MoveRange.One)
        store.dispatch(Action.EditMove(move))
        store.dispatch(Action.ConfirmMove)
        runCurrent()
        base.updates.emit(setOf(Change.MutedUsers(setOf(2L))))
        advanceUntilIdle()
        assertEquals(Problem.Forbidden, store.state.value.problem)
        assertEquals(move, store.state.value.moving?.move)
        base.updates.emit(setOf(Change.MutedUsers(emptySet())))
        store.dispatch(Action.ConfirmMove)
        runCurrent()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        store.dispatch(review())
        store.dispatch(Action.EditMove(move))
        store.dispatch(Action.ConfirmMove)
        advanceUntilIdle()
        assertEquals(listOf(move), writes)
        assertEquals(Screen.Timeline(channel), store.state.value.screen)
        sync.cancelAndJoin()
    }

    @Test fun `move audiences use the selected range and channel subscriber IDs across history pages`() = runTest {
        val base = Client()
        val other = Person(7, "Someone")
        val row = Message(10, other, first, 101, "Hello", false)
        base.pageFor = { _, position -> if (position == Position.Latest) Page(listOf(row, row.copy(id = 11, sender = base.me)), false)
            else Page(listOf(row.copy(id = 9, sender = Person(8, "Earlier"))), true) }
        val page = base.participants(first)
        assertEquals(setOf(1L), page.subscribers); assertEquals(10L, page.before)
        assertEquals(listOf(1L, 7L, 8L), base.participants(first, page).people.map { it.id })
        val move = Move(10, first, second.copy(channel = Channel(11, "Target")), MoveRange.FromHere)
        val options = MoveOptions(MoveAccess(true, true, true, true, true, true, null, null), 1, null, TopicPolicy.Inherit)
        assertEquals(listOf(other), base.moveImpact(move, options, row)?.missing)
        assertEquals(listOf(7L, 8L), base.moveImpact(move.copy(range = MoveRange.EntireTopic), options, row)?.missing?.map { it.id })
        assertNull(base.moveImpact(move.copy(to = first.copy(topic = "INBOX")), options, row))
    }

    @Test fun `whole moves check unpaged history and refuse lost grants or a moved anchor before writing`() = runTest {
        val base = Client().apply { linked = first }
        val allow = GroupPermission(setOf(1), emptySet())
        val writes = mutableListOf<Move>()
        val now = System.currentTimeMillis() / 1000
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, createTopic = GroupPermission(emptySet(), emptySet()))
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                val old = position == Position.Oldest
                return Page(listOf(Message(if (old) 1 else 3, me, first, now - if (old) 3600 else 10, "hello", false)), old)
            }
            override suspend fun move(move: Move) { writes += move }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val live = Change.MessageRules(MessagePolicy(525, move = MovePolicy(MoveGroups(within = allow), withinLimit = 300)))
        base.updates.emit(setOf(live))
        store.dispatch(Action.MoveTopic(store.state.value.topicDeletion()!!))
        advanceUntilIdle()
        val move = store.state.value.moving!!.move.copy(to = second)
        val one = move.copy(range = MoveRange.One)
        assertEquals(MoveIssue.Expired, store.moveOptions(move).issue(move, now))
        assertEquals(MoveIssue.Create, store.moveOptions(one).issue(one, now))
        base.channelTopics = listOf(Topic("typography", 2))
        assertNull(store.moveOptions(one).issue(one, now))
        store.dispatch(Action.EditMove(move))
        store.dispatch(Action.ConfirmMove)
        advanceUntilIdle()
        store.dispatch(Action.EditMove(one))
        store.dispatch(Action.ConfirmMove)
        runCurrent()
        base.updates.emit(setOf(Change.MessageRules(MessagePolicy(525))))
        advanceUntilIdle()
        assertEquals(one, store.state.value.moving?.move)
        base.updates.emit(setOf(live))
        base.linked = second
        store.dispatch(Action.ConfirmMove)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        base.linked = first
        store.dispatch(Action.ConfirmMove)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        val impact = requireNotNull(store.state.value.moving?.impact)
        assertTrue(impact.merge)
        store.dispatch(Action.AcceptMove(impact.copy(move = move))); advanceUntilIdle()
        assertTrue(writes.isEmpty())
        store.dispatch(Action.AcceptMove(impact)); advanceUntilIdle()
        assertEquals(listOf(one), writes)
        sync.cancel()
    }

    @Test fun `reviewing the allowed suffix looks up its exact unpaged start and never submits it automatically`() = runTest {
        val base = Client().apply { linked = first }
        val allow = GroupPermission(setOf(1), emptySet())
        val now = System.currentTimeMillis() / 1000
        val writes = mutableListOf<Move>()
        val client = object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, createTopic = allow)
            override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
                val id = (position as? Position.Around)?.id ?: 3L
                return Page(listOf(Message(id, me, first, now - 20, "hello", false)), false, anchor = id)
            }
            override suspend fun move(move: Move) {
                writes += move
                if (move.range == MoveRange.EntireTopic) throw MoveDeadline(MoveWindow(2, 2, 3))
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        base.updates.emit(setOf(Change.MessageRules(MessagePolicy(525, move = MovePolicy(MoveGroups(within = allow))))))
        store.dispatch(Action.MoveTopic(store.state.value.topicDeletion()!!))
        advanceUntilIdle()
        val request = Move(3, first, second, MoveRange.EntireTopic, true, false)
        store.dispatch(Action.EditMove(request))
        store.dispatch(Action.ConfirmMove)
        advanceUntilIdle()
        val editor = store.state.value.moving!!
        assertEquals(MoveWindow(2, 2, 3), editor.deadline)
        store.dispatch(Action.ConfirmMove)
        store.dispatch(Action.ReviewRecentMove(editor))
        advanceUntilIdle()
        val adjusted = request.copy(messageId = 2, range = MoveRange.FromHere)
        assertEquals(adjusted, store.state.value.moving!!.move)
        assertEquals(MoveStart(2, now - 20), store.state.value.moving!!.start)
        assertEquals(listOf(request), writes)
        store.dispatch(Action.ConfirmMove)
        advanceUntilIdle()
        assertEquals(listOf(request, adjusted), writes)
        sync.cancel()
    }

    @Test fun `recent move cutoff uses the stricter deadline and rejects the newest fallback`() = runTest {
        val access = MoveAccess(true, true, false, true, true, false, 300, 60)
        val move = Move(3, first, second.copy(channel = Channel(20, "other")), MoveRange.EntireTopic)
        val rules = MessagePolicy(525)
        val now = rules.now()
        assertEquals(now - 59, access.recentSince(move, now))
        val choices = MoveOptions(access, now - 1000, null, TopicPolicy.Inherit)
        var sent = now - 100
        val client = Client().apply {
            pageFor = { _, position ->
                assertTrue(position is Position.Date)
                Page(listOf(Message(3, me, first, sent, "hello", false)), false, anchor = 3)
            }
        }
        assertNull(client.recentStart(move, null, choices, rules))
        sent = now - 20
        assertEquals(MoveStart(3, sent), client.recentStart(move, null, choices, rules))
        assertNull(client.recentStart(move, MoveWindow(null), choices, rules))
    }

    @Test fun `moving to the general chat alias normalizes before moving drafts and respects Unicode limits`() = runTest {
        val base = Client().apply { linked = first; admin = true }
        val writes = mutableListOf<Move>()
        val store = WorkspaceStore(object : ChatClient by base {
            override suspend fun channelInfo(id: Long) = ChannelInfo(channel, createTopic = GroupPermission(setOf(1), emptySet()))
            override suspend fun move(move: Move) { writes += move }
        }, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        val rules = TopicRules("general chat", true, 5, true)
        assertNull(rules.issue("abcd🎨", TopicPolicy.RequireName))
        assertEquals(TopicIssue.TooLong, rules.issue("abcde🎨", TopicPolicy.Inherit))
        assertEquals(TopicIssue.Required, rules.issue(" (no topic) ", TopicPolicy.RequireName))
        assertEquals("(no topic)", rules.copy(noTopicAlias = false).canonical("(no topic)"))
        base.updates.emit(setOf(Change.Topics(rules), Change.Subscriptions(listOf(Subscription(channel))), Change.MessageRules(MessagePolicy(525))))
        val empty = first.copy(topic = "")
        store.dispatch(Action.Open(empty))
        store.dispatch(Action.Edit("Earlier"))
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Unsent"))
        advanceUntilIdle()
        store.dispatch(Action.MoveTopic(store.state.value.topicDeletion()!!))
        advanceUntilIdle()
        val original = store.state.value.moving!!.move
        fun move(name: String) {
            store.dispatch(Action.EditMove(original.copy(to = first.copy(topic = name))))
            store.dispatch(Action.ConfirmMove)
            advanceUntilIdle()
        }
        move(" Inbox ")
        move("abcdef")
        assertTrue(writes.isEmpty())
        move(" general chat ")
        assertEquals(empty, writes.single().to)
        assertEquals(Screen.Thread(empty), store.state.value.screen)
        assertEquals("Unsent", store.state.value.draft)
        assertEquals("Earlier", store.localDrafts.value.single { it.parked != null }.text)
        sync.cancel()
    }

    @Test fun `resolving a topic follows the rename and preserves both unsent drafts`() = runTest {
        val base = Client().apply { linked = first }
        val client = object : ChatClient by base {
            override suspend fun move(move: Move) { base.linked = move.to }
            override suspend fun messages(feed: Feed, position: Position, limit: Int) =
                Page(listOf(Message(3, me, base.linked, 0, "hello", false)), true)
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        advanceUntilIdle()
        base.updates.emit(setOf(Change.MessageRules(MessagePolicy(525, move = MovePolicy(MoveGroups(resolve = GroupPermission(setOf(1), emptySet())))))))
        store.dispatch(Action.Open(first.toggleResolved()))
        store.dispatch(Action.Edit("previous"))
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("current"))
        advanceUntilIdle()
        store.dispatch(Action.ToggleResolved)
        advanceUntilIdle()
        assertEquals(Screen.Thread(first.toggleResolved()), store.state.value.screen)
        assertEquals("current", store.state.value.draft)
        val previous = store.localDrafts.value.single { it.parked != null }
        assertEquals("previous", previous.text)
        store.dispatch(Action.ToggleResolved)
        advanceUntilIdle()
        assertEquals(Screen.Thread(first.toggleResolved()), store.state.value.screen)
        store.dispatch(Action.AcceptMove(requireNotNull(store.state.value.moving?.impact)))
        advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        assertEquals("current", store.state.value.draft)
        store.openDraft(store.localDrafts.value.single { it.parked != null })
        assertEquals("previous", store.state.value.draft)
        assertEquals(first.toggleResolved().key, store.localDrafts.value.first().chat.key)
        sync.cancel()
    }

    @Test fun `configured topics search across joined channels preserving case empty names and original timestamps`() {
        val empty = ConfiguredTopic(30, "", TopicVisibility.Muted, 18)
        val design = first.setting(TopicVisibility.Unmuted, 25)
        val followed = ConfiguredTopic(30, "InBox: layout", TopicVisibility.Followed, 30)
        val settings = TopicSettings().apply(listOf(empty, first.setting(TopicVisibility.Followed, 6), design,
            ConfiguredTopic(40, "Not joined", TopicVisibility.Muted, 60), followed))
        val subs = listOf(Subscription(channel, ChannelOptions(muted = true)), Subscription(Channel(30, "mobile"))).associateBy { it.channel.id }
        val list = ConfiguredTopicList(settings, subs, "general chat")
        fun rows(query: String = "", filter: TopicVisibility? = null, byChannel: Boolean = false) =
            list.matching(TopicBrowser(query, filter, byChannel)).map { it.topic }
        assertEquals(listOf(followed, design, empty), rows())
        assertEquals(listOf(design, empty, followed), rows(byChannel = true))
        assertEquals(listOf(empty), rows("chat #MOB general", TopicVisibility.Muted))
        assertEquals(listOf(followed), rows("layout INBOX", TopicVisibility.Followed))
        assertEquals(listOf(design), rows("inbox", TopicVisibility.Unmuted))
        assertTrue(rows("design", TopicVisibility.Muted).isEmpty())
    }

    @Test fun `configured topics retain filters on Back reject stale menus and let live changes supersede delayed writes`() = runTest {
        val source = Client()
        val writes = mutableListOf<ConfiguredTopic>()
        val client = object : ChatClient by source {
            override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) {
                writes += thread.setting(value)
                delay(100)
                if (source.fail) throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val initial = first.setting(TopicVisibility.Muted, 10)
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525),
            Change.Subscriptions(listOf(Subscription(channel))), Change.Visibility(listOf(initial))))
        advanceUntilIdle()
        val browser = TopicBrowser("inbox", byChannel = true)
        store.dispatch(Action.BrowseTopics(browser))
        val visit = store.state.value.visit
        store.dispatch(Action.Open(first))
        val position = BrowserPosition(4, 17, first.key)
        store.rememberTopicPosition(visit, position)
        store.rememberBrowserPosition(visit, BrowserPosition(8, 24))
        store.rememberTopicPosition(visit + 1, null)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals(browser.copy(position = position), store.state.value.topicBrowser)
        assertEquals(BrowserPosition(8, 24), store.state.value.browserPosition)
        val follow = Action.SetVisibility(TopicVisibility.Followed, first, initial)
        store.dispatch(follow)
        assertEquals(TopicVisibility.Followed, store.state.value.policies[first.key])
        runCurrent()
        val remote = first.setting(TopicVisibility.Unmuted, 11)
        source.updates.emit(setOf(Change.Visibility(listOf(remote))))
        advanceUntilIdle()
        store.dispatch(follow)
        advanceUntilIdle()
        assertEquals(listOf(first.setting(TopicVisibility.Followed)), writes)
        assertEquals(remote, store.state.value.topicSettings.entries[first.key])
        source.fail = true
        val clear = Action.SetVisibility(TopicVisibility.Default, first, remote)
        store.dispatch(clear)
        assertNull(store.state.value.policies[first.key])
        advanceUntilIdle()
        assertEquals(Problem.Network, store.state.value.topicFailure)
        assertEquals(remote, store.state.value.topicSettings.entries[first.key])
        source.fail = false
        store.dispatch(clear)
        advanceUntilIdle()
        assertNull(store.state.value.topicFailure)
        assertTrue(store.state.value.policies.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `private topics in Recent retain menu actions through live arrivals Back and lookup without accepting stale targets`() = runTest {
        val source = Client()
        val joined = channel.copy(private = true)
        val thread = first.copy(channel = joined)
        val initial = Message(10, source.me, first, 0, "hello", false)
        source.pageFor = { _, _ -> Page(listOf(initial), true) }
        val writes = mutableListOf<Conversation.Thread>()
        val client = object : ChatClient by source {
            override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) { writes += thread }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525),
            Change.Unreads(emptyList()), Change.Subscriptions(listOf(Subscription(joined)))))
        advanceUntilIdle()
        val recent = store.state.value
        assertEquals(thread, recent.messages.single().conversation)
        assertNotNull(recent.listedUnread(Feed.Chat(thread), 525))
        assertNull(recent.listedUnread(Feed.Chat(first), 525))
        store.dispatch(Action.SetVisibility(TopicVisibility.Followed, first))
        store.dispatch(Action.SetVisibility(TopicVisibility.Followed, thread))
        advanceUntilIdle()
        assertEquals(listOf(thread), writes)
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        assertEquals(Screen.Thread(thread), store.state.value.screen)
        store.lookup.open()
        advanceUntilIdle()
        store.lookup.refresh()
        advanceUntilIdle()
        assertEquals(thread, store.lookup.state.value!!.messages.single().conversation)
        val arrival = initial.copy(id = 11, conversation = second)
        source.updates.emit(setOf(Change.MessageUpdates(listOf(MessageUpdate.New(arrival)))))
        advanceUntilIdle()
        val next = second.copy(channel = joined)
        assertEquals(next, store.lookup.state.value!!.messages.last().conversation)
        store.lookup.close()
        store.dispatch(Action.Back)
        assertEquals(next, store.state.value.messages.last().conversation)
        val follow = Action.SetVisibility(TopicVisibility.Followed, next)
        for (items in listOf(listOf(Subscription(joined.copy(name = "Renamed"))), emptyList())) {
            source.updates.emit(setOf(Change.Subscriptions(items)))
            advanceUntilIdle()
            store.dispatch(follow)
            advanceUntilIdle()
        }
        assertEquals(listOf(thread), writes)
        sync.cancelAndJoin()
    }

    @Test fun `late channel privacy changes update the open topic and its history without replacing drafts`() = runTest {
        val source = Client()
        val initial = Message(10, source.me, first, 0, "hello", false)
        source.pageFor = { _, _ -> Page(listOf(initial), true) }
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing()
        runCurrent()
        store.dispatch(Action.Open(first, 10))
        advanceUntilIdle()
        store.dispatch(Action.Edit("keep"))
        val visit = store.state.value.visit
        for (private in listOf(true, false)) {
            val joined = channel.copy(private = private)
            source.updates.emit(setOf(Change.Subscriptions(listOf(Subscription(joined)))))
            advanceUntilIdle()
            val state = store.state.value
            assertEquals(visit, state.visit)
            assertEquals("keep", state.draft)
            assertEquals(Screen.Thread(first.copy(channel = joined), 10), state.screen)
            assertEquals(first.copy(channel = joined), state.messages.single().conversation)
            assertSame(initial.body, state.messages.single().body)
        }
        sync.cancelAndJoin()
    }

    @Test fun `Inbox and Recent topic menus check exact current destinations without opening or reading messages`() = runTest {
        val source = Client()
        val writes = mutableListOf<ConfiguredTopic>()
        val client = object : ChatClient by source {
            override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) { writes += thread.setting(value) }
        }
        source.pageFor = { _, _ -> Page(listOf(Message(20, client.me, first, 0, "hello", true)), true) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        val row = UnreadRow(second.copy(channel = Channel(10, "#10")), 8, 8, 1, 0)
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525), Change.Unreads(listOf(row)),
            Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        val follow = Action.SetVisibility(TopicVisibility.Followed, second)
        store.dispatch(follow)
        store.dispatch(follow.copy(target = first))
        advanceUntilIdle()
        assertEquals(listOf(first.setting(TopicVisibility.Followed)), writes)
        store.openView(NavigationView("inbox", true))
        advanceUntilIdle()
        store.dispatch(follow.copy(target = second.copy(topic = second.topic.lowercase())))
        store.dispatch(follow.copy(target = second.copy(channel = channel.copy(name = "renamed"))))
        store.dispatch(follow)
        advanceUntilIdle()
        val mute = Action.SetVisibility(TopicVisibility.Muted, second, store.state.value.topicSettings.entries.getValue(second.key))
        source.updates.emit(setOf(Change.Unreads(emptyList())))
        advanceUntilIdle()
        store.dispatch(mute)
        advanceUntilIdle()
        assertEquals(listOf(first, second).map { it.setting(TopicVisibility.Followed) }, writes)
        assertEquals(BuiltInView.Inbox, store.state.value.screen.navigationView)
        assertTrue(store.state.value.messages.single().unread)
        sync.cancelAndJoin()
    }

    @Test fun `focused topic shortcuts require a visible unmuted sender in feeds and search`() = runTest {
        val source = Client()
        val writes = mutableListOf<ConfiguredTopic>()
        val client = object : ChatClient by source {
            override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) { writes += thread.setting(value) }
        }
        source.pageFor = { _, _ -> Page(listOf(Message(20, Person(2, "Sam"), first, 0, "hello", true)), true) }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525),
            Change.Subscriptions(listOf(Subscription(channel)))))
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        val toggle = Action.ToggleTopicMute(first)
        store.dispatch(Action.ToggleTopicMute(second))
        store.dispatch(toggle)
        advanceUntilIdle()
        assertTrue(store.state.value.transcriptMessages().isEmpty())
        store.dispatch(toggle)
        advanceUntilIdle()
        store.dispatch(Action.Find("id:20"))
        source.updates.emit(setOf(Change.MutedUsers(setOf(2L))))
        advanceUntilIdle()
        store.dispatch(toggle)
        advanceUntilIdle()
        assertEquals(listOf(first.setting(TopicVisibility.Muted)), writes)
        source.updates.emit(setOf(Change.MutedUsers(emptySet())))
        advanceUntilIdle()
        store.dispatch(toggle)
        advanceUntilIdle()
        assertEquals(listOf(first.setting(TopicVisibility.Muted), first.setting(TopicVisibility.Default)), writes)
        sync.cancelAndJoin()
    }

    @Test fun `mute shortcut follows current channel defaults and rejects a stale conversation or subscription`() = runTest {
        val source = Client()
        val writes = mutableListOf<ConfiguredTopic>()
        val client = object : ChatClient by source {
            override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) { writes += thread.setting(value) }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525),
            Change.Subscriptions(listOf(Subscription(channel))), Change.Visibility(listOf(first.setting(TopicVisibility.Followed)))))
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val toggle = Action.ToggleTopicMute(first)
        store.dispatch(Action.ToggleTopicMute(second))
        store.dispatch(toggle)
        store.dispatch(toggle)
        advanceUntilIdle()
        store.dispatch(toggle)
        advanceUntilIdle()
        source.updates.emit(setOf(Change.Subscriptions(listOf(Subscription(channel, ChannelOptions(muted = true))))))
        advanceUntilIdle()
        store.dispatch(toggle)
        advanceUntilIdle()
        source.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Followed)))))
        advanceUntilIdle()
        store.dispatch(toggle)
        advanceUntilIdle()
        source.updates.emit(setOf(Change.Subscriptions(emptyList())))
        advanceUntilIdle()
        store.dispatch(toggle)
        advanceUntilIdle()
        assertEquals(listOf(TopicVisibility.Muted, TopicVisibility.Default, TopicVisibility.Unmuted, TopicVisibility.Default)
            .map { first.setting(it) }, writes)
        sync.cancelAndJoin()
    }

    @Test fun `channel feed shortcut returns only to the same channel and keeps the originating draft and anchor`() = runTest {
        val store = WorkspaceStore(Client(), this)
        store.dispatch(Action.Open(first, 77))
        store.dispatch(Action.Edit("untouched"))
        val toggle = Action.ToggleChannelFeed(channel)
        store.dispatch(toggle)
        advanceUntilIdle()
        assertEquals(Screen.Timeline(channel), store.state.value.screen)
        store.dispatch(toggle)
        assertEquals(Screen.Thread(first, 77), store.state.value.screen)
        assertEquals("untouched", store.state.value.draft)
        val other = Channel(11, "other")
        store.dispatch(Action.OpenFeed(other))
        store.dispatch(Action.ToggleChannelFeed(other))
        assertEquals(Screen.Timeline(other), store.state.value.screen)
        store.dispatch(Action.Back)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
    }

    @Test fun `policy changes survive navigation and reconnect replaces stale visibility`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 219)))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.SetVisibility(TopicVisibility.Muted))
        advanceUntilIdle()
        store.dispatch(Action.Back)
        assertEquals(TopicVisibility.Muted, store.state.value.policies[first.key])
        client.updates.emit(setOf(Change.Visibility(listOf(second.setting(TopicVisibility.Followed)))))
        advanceUntilIdle()
        assertEquals(2, store.state.value.policies.size)
        client.updates.emit(setOf(Change.Registered))
        advanceUntilIdle()
        assertTrue(store.state.value.policies.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `unread from here waits for visible reads and leaves the thread`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 155)))
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Seen(listOf(3)))
        store.dispatch(Action.MarkUnreadFrom(store.state.value.unreadFrom(3, 155)!!))
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        sync.cancelAndJoin()
    }

    @Test fun `unread from a search hit keeps the original filters and a stale or hidden anchor never writes`() = runTest {
        val base = Client()
        val writes = mutableListOf<Pair<Feed, Long?>>()
        val client = object : ChatClient by base {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
                assertFalse(read)
                writes += feed to start
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525)))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.Find("sender:me -is:unread", first))
        advanceUntilIdle()
        val view = store.state.value
        val review = Action.MarkUnreadFrom(view.unreadFrom(2, 525)!!)
        assertNull(view.unreadFrom(2, 154))
        assertNull(view.unreadFrom(4, 525))
        assertNull(view.copy(mutedUsers = setOf(base.me.id)).unreadFrom(2, 525))
        for (query in listOf("with:2", "near:3", "date:2026-03-08 is:starred", ""))
            assertNull(view.copy(screen = Screen.Results(Search(query))).unreadFrom(2, 525))
        assertNull(view.copy(screen = Screen.Results(Search("is:unread"), inbox = true)).unreadFrom(2, 525))
        store.dispatch(review)
        store.dispatch(review)
        advanceUntilIdle()
        assertEquals(view.visit, store.state.value.visit)
        store.dispatch(Action.Back)
        assertEquals("draft", store.state.value.draft)
        store.dispatch(Action.Find("sender:me -is:unread", first))
        advanceUntilIdle()
        store.dispatch(review)
        advanceUntilIdle()
        assertEquals(listOf(Feed.Results(Search("sender:me -is:unread", first)) to 2L), writes)
        sync.cancelAndJoin()
    }

    @Test fun `feed unread ranges honor navigation while waiting for reads and keep skipped channels open`() = runTest {
        val base = Client()
        val writes = mutableListOf<Feed>()
        val client = object : ChatClient by base {
            override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) {
                assertFalse(read)
                assertEquals(3L, start)
                writes += feed
                if (base.fail) throw ChatFailure(Problem.Unsubscribed)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        base.updates.emit(setOf(Change.Registered, Change.Preferences(emptyMap(), featureLevel = 525)))
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        fun mark() = store.dispatch(Action.MarkUnreadFrom(store.state.value.unreadFrom(3, 525)!!))
        store.dispatch(Action.Seen(listOf(3)))
        mark()
        runCurrent()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        base.fail = true
        mark()
        advanceUntilIdle()
        assertEquals(Screen.Timeline(channel), store.state.value.screen)
        assertEquals(Problem.Unsubscribed, store.state.value.problem)
        base.fail = false
        store.openView(NavigationView("feed", true))
        advanceUntilIdle()
        mark()
        advanceUntilIdle()
        assertEquals(listOf(Feed.ChannelHistory(channel), Feed.Results(Search("in:home"))), writes)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        sync.cancelAndJoin()
    }

    @Test fun `restart restores local drafts by exact audience without replaying an uncertain send`() = runTest {
        var saved = emptyList<LocalDraft>()
        val requests = mutableListOf<java.util.UUID>()
        val client = object : ChatClient by Client() {
            override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID): Long {
                assertEquals(requestId, saved.single { it.chat.key == to.key }.retry?.id)
                requests.add(requestId)
                if (requests.size == 1) throw ChatFailure(Problem.Network)
                return 42L
            }
        }
        fun restart() = WorkspaceStore(client, this, storage = DraftStorage(saved) { delay(10); saved = it })
        val a = Person(3, "Sam")
        val b = Person(4, "Lee")
        val group = Conversation.Direct.of(listOf(a, b), client.me)
        val empty = first.copy(topic = "")
        val store = restart()
        store.dispatch(Action.Open(empty))
        store.dispatch(Action.Edit("new topic draft"))
        store.dispatch(Action.Open(group))
        store.dispatch(Action.Edit("group only"))
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(listOf(group.key, empty.key), saved.map { it.chat.key })
        val restored = restart()
        restored.dispatch(Action.Open(Conversation.Direct.of(listOf(a), client.me)))
        assertEquals("", restored.state.value.draft)
        restored.dispatch(Action.Open(Conversation.Direct.of(listOf(b, a), client.me)))
        advanceUntilIdle()
        assertEquals("group only", restored.state.value.draft)
        assertEquals(Problem.Send, restored.state.value.sendProblem)
        assertEquals(1, requests.size)
        restored.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(2, requests.size)
        assertEquals(requests.first(), requests.last())
        assertEquals(empty, saved.single().chat)
        val last = restart()
        last.dispatch(Action.Open(empty))
        assertEquals("new topic draft", last.state.value.draft)
        last.discardDraft(saved.single())
        advanceUntilIdle()
        assertEquals("", last.state.value.draft)
        assertTrue(saved.isEmpty())
    }

    @Test fun `save and start another keeps exact text through restart and swaps drafts without a duplicate DM route`() = runTest {
        val client = Client()
        val writes = mutableListOf<List<LocalDraft>>()
        val sam = Person(2, "Sam")
        fun dm() = Conversation.Direct.of(listOf(sam), client.me)
        fun start() = WorkspaceStore(client, this, storage = DraftStorage(writes.lastOrNull().orEmpty()) { writes.add(it) })
        val store = start()
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        store.dispatch(Action.Open(dm()))
        val firstVisit = store.state.value.visit
        store.dispatch(Action.Edit("  Aa\n"))
        advanceUntilIdle()
        val draft = store.localDrafts.value.single()
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(dm()))
        assertFalse(store.putAside(draft, firstVisit))
        assertTrue(store.putAside(draft, store.state.value.visit))
        assertFalse(store.putAside(draft, store.state.value.visit))
        assertEquals("", store.state.value.draft)
        advanceUntilIdle()
        assertNotNull(writes.last().single().parked)
        store.dispatch(Action.Edit("Bb"))
        advanceUntilIdle()
        sync.cancelAndJoin()
        val restored = start()
        restored.dispatch(Action.Open(dm()))
        assertEquals("Bb", restored.state.value.draft)
        val visit = restored.state.value.visit
        restored.openDraft(restored.localDrafts.value.last())
        assertEquals(visit, restored.state.value.visit)
        assertEquals("  Aa\n", restored.state.value.draft)
        val other = restored.localDrafts.value.single { it.parked != null }
        assertEquals("Bb", other.text)
        assertTrue(restored.discardDraft(other))
        assertEquals("  Aa\n", restored.state.value.draft)
        restored.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Recent), restored.state.value.screen)
        assertEquals(0, client.sends)
    }

    @Test fun `bulk local discard checks every reviewed draft and commits one exact snapshot`() = runTest {
        val client = Client()
        val sam = Person(2, "Sam")
        val direct = Conversation.Direct.of(listOf(sam), client.me)
        val writes = mutableListOf<List<LocalDraft>>()
        val store = WorkspaceStore(client, this, storage = DraftStorage(emptyList()) { writes.add(it) })
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        for (chat in listOf(direct, second, first)) {
            store.dispatch(Action.Open(chat))
            store.dispatch(Action.Edit(chat.title))
        }
        val stale = store.localDrafts.value
        store.dispatch(Action.Edit("new"))
        assertFalse(store.discardDrafts(stale))
        val all = store.localDrafts.value
        client.updates.emit(setOf(Change.MutedUsers(setOf(sam.id))))
        advanceUntilIdle()
        assertFalse(store.discardDrafts(all))
        assertEquals(3, store.localDrafts.value.size)
        writes.clear()
        val selected = all.take(2)
        assertTrue(store.discardDrafts(selected))
        assertFalse(store.discardDrafts(selected))
        assertEquals("", store.state.value.draft)
        advanceUntilIdle()
        assertEquals(direct.key, writes.single().single().key)
        store.dispatch(Action.Back)
        assertEquals("", store.state.value.draft)
        sync.cancelAndJoin()
    }

    @Test fun `saving another composition cannot displace an in-flight or uncertain delivery`() = runTest {
        val client = Client().apply { fail = true }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Registered))
        store.dispatch(Action.Open(second))
        store.dispatch(Action.Edit("untouched"))
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("check"))
        val visit = store.state.value.visit
        val original = store.localDrafts.value.first()
        store.dispatch(Action.Send)
        val pending = store.localDrafts.value
        assertFalse(store.putAside(original, visit))
        assertFalse(store.putAside(pending.first(), visit))
        assertFalse(store.discardDrafts(pending))
        advanceUntilIdle()
        val uncertain = store.localDrafts.value.first()
        assertTrue(uncertain.retry!!.uncertain)
        assertFalse(store.putAside(uncertain, visit))
        assertEquals(listOf("check", "untouched"), store.localDrafts.value.map { it.text })
        sync.cancelAndJoin()
    }

    @Test fun `a slow draft write cannot overwrite newer edits and failed saves can be retried`() = runTest {
        var writes = 0
        var saved = emptyList<LocalDraft>()
        val store = WorkspaceStore(Client(), this, storage = DraftStorage(saved) {
            writes++
            delay(100)
            if (writes == 2) throw ChatFailure(Problem.Storage)
            saved = it
        })
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("a"))
        runCurrent()
        val stale = store.localDrafts.value.single()
        store.dispatch(Action.Edit("ab"))
        store.dispatch(Action.Edit("abc"))
        store.discardDraft(stale)
        advanceUntilIdle()
        assertEquals("a", saved.single().text)
        assertTrue(store.draftSaveFailed.value)
        assertEquals("abc", store.state.value.draft)
        store.retryDraftSave()
        advanceUntilIdle()
        assertFalse(store.draftSaveFailed.value)
        assertEquals("abc", saved.single().text)
        store.dispatch(Action.Send)
        runCurrent()
        store.dispatch(Action.Edit("next reply"))
        advanceUntilIdle()
        assertEquals("next reply", saved.single().text)
        assertNull(saved.single().retry)
    }

    @Test fun `a displaced send survives failure and restart without replacing or combining a newer reply`() = runTest {
        var saved = emptyList<LocalDraft>()
        val client = Client().apply { fail = true }
        fun restart() = WorkspaceStore(client, this, storage = DraftStorage(saved) { saved = it })
        val store = restart()
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("first message"))
        store.dispatch(Action.Send)
        store.dispatch(Action.Edit("next reply"))
        runCurrent()
        val pending = saved.single { it.sending }
        store.openDraft(pending)
        store.discardDraft(pending)
        assertEquals("next reply", store.state.value.draft)
        advanceUntilIdle()
        assertNull(store.state.value.sendProblem)
        val failed = saved.single { it.problem == Problem.Send }
        val retry = requireNotNull(failed.retry)
        assertEquals(pending.retry?.id, retry.id)
        assertTrue(retry.duplicateRisk(528, retry.started))
        assertFalse(retry.duplicateRisk(529, retry.started + 86_399_999))
        assertTrue(retry.duplicateRisk(529, retry.started + 86_400_000))
        assertTrue(retry.duplicateRisk(529, retry.started - 1))
        val restored = restart()
        restored.dispatch(Action.Open(first))
        assertEquals("next reply", restored.state.value.draft)
        restored.openDraft(failed)
        assertEquals("first message", restored.state.value.draft)
        assertEquals(Problem.Send, restored.state.value.sendProblem)
        restored.discardDraft(failed)
        client.fail = false
        restored.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals("next reply", saved.single().text)
        restored.openDraft(saved.single())
        assertEquals("next reply", restored.state.value.draft)
        assertNull(restored.state.value.sendProblem)
        assertEquals(2, client.sends)
    }

    @Test fun `matching topic and user IDs across accounts never share drafts and removal forgets one store`() = runTest {
        val accounts = Workspaces(backgroundScope)
        val alex = Client()
        val other = object : ChatClient by Client() { override val me = Person(2, "Sam") }
        val home = accounts.open("https://home.example.org", alex)
        home.dispatch(Action.Open(first))
        home.dispatch(Action.Edit("draft at home"))
        val work = accounts.open("https://work.example.org", alex)
        val sam = accounts.open("https://home.example.org", other)
        for (store in listOf(work, sam)) {
            store.dispatch(Action.Open(first))
            assertEquals("", store.state.value.draft)
        }
        work.dispatch(Action.Edit("draft at work"))
        assertEquals("draft at home", accounts.open("https://home.example.org", alex).state.value.draft)
        accounts.remove(WorkspaceId("https://home.example.org", alex.me.id))
        val again = accounts.open("https://home.example.org", alex)
        again.dispatch(Action.Open(first))
        assertEquals("", again.state.value.draft)
        assertSame(sam, accounts[WorkspaceId("https://home.example.org", other.me.id)])
        assertEquals("draft at work", accounts.open("https://work.example.org", alex).state.value.draft)
    }

    @Test fun `local Markdown appears before sending in the thread and Recent without exposing spoiler text or server actions`() = runTest {
        val source = Client()
        val sent = mutableListOf<String>()
        val client = object : ChatClient by source {
            override suspend fun render(text: String): String = error("No preview request")
            override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID): Long {
                sent += text
                delay(500)
                throw ChatFailure(Problem.Rejected)
            }
        }
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val before = store.state.value.messages
        val text = "**Hello** `code` <b>safe</b>\n```spoiler Details\nsecret\n```"
        store.dispatch(Action.Edit(text)); store.dispatch(Action.Send)
        val local = store.state.value.outgoing.single().preview
        assertTrue(sent.isEmpty())
        assertEquals(before, store.state.value.messages)
        val spans = (local.body.blocks.first() as Block.Paragraph).spans
        assertTrue(spans.any { it.text == "Hello" && it.bold })
        assertTrue(spans.any { it.text == "code" && it.code })
        assertTrue(local.preview.contains("<b>safe</b>"))
        assertFalse(local.preview.contains("secret"))
        store.dispatch(Action.Back)
        assertSame(local, store.state.value.recentRows(client.me.id, "").first().latest)
        store.dispatch(Action.Select(Tab.Direct))
        assertTrue(store.state.value.outgoing.isEmpty())
        store.dispatch(Action.Open(first)); store.dispatch(Action.Edit("next"))
        advanceUntilIdle()
        assertEquals(listOf(text), sent)
        assertTrue(store.state.value.outgoing.isEmpty())
        assertEquals("next", store.state.value.draft)
        assertEquals(text, store.localDrafts.value.single { it.parked != null }.text)
    }

    @Test fun `pending replies and edits use loaded group mentions and destination code defaults without fetching previews`() = runTest {
        val source = Client().apply {
            linked = first
            groups = listOf(UserGroup(11, "Design team", "", setOf(1), emptySet()))
        }
        var channelChecks = 0
        val client = object : ChatClient by source {
            override suspend fun renderAt(text: String, destination: Conversation?): String = error("Unexpected preview")
            override suspend fun channelInfo(id: Long): ChannelInfo {
                channelChecks++
                return ChannelInfo(channel, codeTag = "py3")
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.UserPolicy(530), Change.CodeDefault("ruby"),
            Change.MessageRules(MessagePolicy(530, editing = true)), Change.Subscriptions(listOf(Subscription(channel, codeTag = "py3")))))
        advanceUntilIdle()
        store.groups.suggest(); advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val text = "@*Design team*\n```\npass\n```\n```rust\nlet a = 1;\n```"
        fun checkPreview(row: Message, expected: String) {
            val blocks = row.body.blocks
            assertEquals(11L, (blocks.first() as Block.Paragraph).spans.single().group)
            assertEquals(listOf(expected, "Rust"), blocks.filterIsInstance<Block.Code>().map { it.language })
        }
        store.dispatch(Action.Inspect(3, Detail.Edit)); advanceUntilIdle()
        store.updateEdit(store.state.value.inspection!!, Selection(text, text.length))
        store.dispatch(Action.ChangeMessage(3, MessageChange.Edit("original", text)))
        checkPreview(store.state.value.messages.last(), "Python")
        advanceUntilIdle()
        fun send(language: String) {
            store.dispatch(Action.Edit(text)); store.dispatch(Action.Send)
            checkPreview(store.state.value.outgoing.last().preview, language)
        }
        send("Python")
        store.dispatch(Action.Open(Conversation.Direct.of(listOf(client.me), client.me))); advanceUntilIdle()
        send("Ruby")
        source.updates.emit(setOf(Change.CodeDefault("kotlin"))); runCurrent()
        send("Kotlin")
        advanceUntilIdle(); sync.cancelAndJoin()
        assertEquals(2, channelChecks) // Opening and saving the edit both revalidate access.
    }

    @Test fun `outgoing actions and widgets render locally and a server echo replaces the exact preview`() = runTest {
        val source = Client()
        val client = object : ChatClient by source, EchoClient {
            override val echoQueue = "active"
            override suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long {
                delay(900)
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        for (text in listOf("/me **waves**", "/poll Pick\n- One\n- Two", "/todo Work\n- Review: now")) {
            store.dispatch(Action.Edit(text)); store.dispatch(Action.Send)
        }
        val (action, poll, tasks) = store.state.value.outgoing
        assertTrue(action.preview.body.action)
        assertEquals("Alex waves", action.preview.preview)
        assertEquals(listOf("One", "Two"), poll.preview.widget!!.items.map { it.label })
        assertEquals("now", tasks.preview.widget!!.items.single().description)
        val server = Message(10, client.me, first, 11, "<p>Final rendering</p>", false)
        source.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(server, action.id.toString())))))
        runCurrent()
        assertEquals(listOf(poll, tasks), store.state.value.outgoing)
        assertEquals("Final rendering", store.state.value.messages.last().preview)
        advanceUntilIdle(); sync.cancelAndJoin()
    }

    @Test fun `HTTP delivery survives a failed history refresh until the rendered row arrives`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        client.pageFor = { _, _ -> throw ChatFailure(Problem.Network) }
        store.dispatch(Action.Edit("**hello**")); store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(4L, store.state.value.outgoing.single().delivered)
        assertTrue(store.localDrafts.value.isEmpty())
        client.pageFor = null
        client.newest = 4L
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertTrue(store.state.value.outgoing.isEmpty())
        assertEquals(4L, store.state.value.messages.last().id)
        assertEquals(1, client.sends)
    }

    @Test fun `a successful older or empty page cannot retire a delivered reply after navigating away`() = runTest {
        val source = Client()
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("New reply")); store.dispatch(Action.Send)
        store.dispatch(Action.Open(second)); advanceUntilIdle()
        assertTrue(store.state.value.outgoing.isEmpty())
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals(4L, store.state.value.outgoing.single().delivered)
        source.pageFor = { _, _ -> Page(emptyList(), true) }
        store.dispatch(Action.Back); advanceUntilIdle()
        assertEquals("New reply", store.state.value.recentRows(1, "").single().latest.preview)
        source.pageFor = { _, _ -> Page(listOf(Message(5, source.me, second, 102, "Unrelated", false)), true) }
        store.dispatch(Action.Refresh); advanceUntilIdle()
        assertEquals(4L, store.state.value.outgoing.single().delivered)
        assertEquals(listOf(second, first), store.state.value.recentRows(1, "").map { it.latest.conversation })
        source.pageFor = null; source.newest = 4L
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertTrue(store.state.value.outgoing.isEmpty())
        assertEquals(1, store.state.value.messages.count { it.id == 4L })
        assertEquals(1, source.sends)
        sync.cancelAndJoin()
    }

    @Test fun `an echo releases the next send during a slow page even when the first POST later fails`() = runTest {
        for (mixed in listOf(false, true)) {
            val source = Client()
            val attempts = mutableListOf<SendAttempt>()
            val client = object : ChatClient by source, EchoClient {
                override val echoQueue = "live"
                override suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long {
                    attempts.add(attempt)
                    delay(200)
                    throw ChatFailure(Problem.Network)
                }
            }
            val store = WorkspaceStore(client, this)
            val sync = store.startRefreshing(); runCurrent()
            source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
            advanceUntilIdle()
            store.dispatch(Action.Open(first)); advanceUntilIdle()
            val blocked = CompletableDeferred<Page>()
            source.pageFor = { _, _ -> blocked.await() }
            store.dispatch(Action.Refresh); runCurrent()
            for (text in listOf("First", "Second")) {
                store.dispatch(Action.Edit(text)); store.dispatch(Action.Send)
            }
            runCurrent()
            val row = Message(4, client.me, first, 101, "Final", false)
            val echo = MessageUpdate.New(row, attempts.single().id.toString())
            // A previous poll must not block later polls on the same history request.
            val older = MessageUpdate.Flags(setOf(3), MessageUpdate.Flag.Starred, true)
            source.updates.emit(setOf(Change.History, Change.MessageUpdates(listOf(older))))
            runCurrent()
            assertTrue(store.state.value.messages.last().starred)
            source.updates.emit(if (mixed) setOf(Change.NewMessage, Change.History, Change.Delivered(echo))
                else setOf(Change.NewMessage, Change.MessageUpdates(listOf(echo))))
            runCurrent()
            assertEquals(2, attempts.size)
            fun assertDelivered() {
                val state = store.state.value
                if (mixed) assertEquals(4L, state.outgoing.first().delivered)
                else assertSame(row, state.messages.last())
                assertEquals(1, state.outgoing.count { it.delivered == 4L } + state.messages.count { it.id == 4L })
            }
            assertDelivered()
            advanceTimeBy(300); runCurrent()
            assertEquals("Second", store.localDrafts.value.single().text)
            assertDelivered()
            source.pageFor = { _, _ -> Page(listOf(row), true) }
            blocked.complete(Page(emptyList(), true)); advanceUntilIdle()
            assertTrue(store.state.value.outgoing.isEmpty())
            assertEquals("Final", store.state.value.messages.single().preview)
            assertEquals("Second", store.state.value.draft)
            sync.cancelAndJoin()
        }
    }

    @Test fun `arrivals during device restore survive a lagging first page and reopen`() = runTest {
        val source = Client()
        val reading = DeviceReading(this, object : ReadPolicyStorage {
            override suspend fun load(): ReadingOptions { delay(1000); return ReadingOptions() }
            override suspend fun save(options: ReadingOptions) = Unit
        })
        val store = WorkspaceStore(source, this, reading)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(source.subscriptions())))
        runCurrent()
        store.dispatch(Action.Open(first)); runCurrent()
        val sent = Message(4, source.me, first, 101, "New", true)
        source.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(sent)))))
        runCurrent()
        assertNull(reading.state.value.options)
        assertEquals(sent, store.state.value.messages.last())
        advanceUntilIdle()
        val calls = source.fetches
        store.dispatch(Action.Select(Tab.Channels)); store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertEquals(listOf(2L, 3L, 4L), store.state.value.messages.map { it.id })
        assertEquals(calls, source.fetches)
        sync.cancelAndJoin()
    }

    @Test fun `ordered live messages and flags survive an older page and mixed batches share one follow up`() = runTest {
        val source = Client()
        val store = WorkspaceStore(source, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        val before = store.state.value.messages
        val arrival = Message(4, source.me, first, 101, "New", true)
        var fetches = 0
        source.pageFor = { _, _ -> fetches++; delay(500); Page(before, true) }
        store.dispatch(Action.Refresh); runCurrent()
        suspend fun poll(vararg changes: MessageUpdate) {
            source.updates.emit(setOf(Change.History, Change.MessageUpdates(changes.toList())))
            runCurrent()
        }
        poll(MessageUpdate.New(arrival), MessageUpdate.Flags(setOf(4), MessageUpdate.Flag.Read, true))
        poll(MessageUpdate.New(arrival), MessageUpdate.Flags(setOf(4), MessageUpdate.Flag.Starred, true))
        val visible = store.state.value.messages
        assertEquals(listOf(2L, 3L, 4L), visible.map { it.id })
        assertFalse(visible.last().unread)
        assertTrue(visible.last().starred)
        advanceUntilIdle()
        assertEquals(visible, store.state.value.messages)
        assertEquals(1, fetches)
        // Even a busy queue should leave the reconciled page ready for the next visit.
        store.dispatch(Action.Select(Tab.Channels)); advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        assertEquals(visible, store.state.value.messages)
        assertEquals(1, fetches)
        store.dispatch(Action.Refresh); runCurrent()
        repeat(3) { source.updates.emit(setOf(Change.History)); runCurrent() }
        advanceUntilIdle()
        assertEquals(3, fetches)
        sync.cancelAndJoin()
    }

    @Test fun `a deletion in the delivery batch removes the preview even if history is unavailable`() = runTest {
        val source = Client()
        val client = object : ChatClient by source, EchoClient {
            override val echoQueue = "live"
            override suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long {
                delay(500)
                return 4L
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing(); runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first)); advanceUntilIdle()
        store.dispatch(Action.Edit("Transient")); store.dispatch(Action.Send); runCurrent()
        val preview = store.state.value.outgoing.single()
        val echo = MessageUpdate.New(preview.preview.copy(id = 4), preview.id.toString())
        source.pageFor = { _, _ -> throw ChatFailure(Problem.Network) }
        source.updates.emit(setOf(Change.NewMessage, Change.History, Change.Delivered(echo),
            Change.MessageLinks(listOf(LinkUpdate(listOf(4L), deleted = true)))))
        advanceUntilIdle()
        assertTrue(store.state.value.outgoing.isEmpty())
        assertTrue(store.state.value.messages.none { it.id == 4L })
        assertTrue(store.localDrafts.value.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `local rows release the composer immediately and the queue can confirm before or after HTTP`() = runTest {
        val source = Client()
        val attempts = mutableListOf<SendAttempt>()
        val client = object : ChatClient by source, EchoClient {
            override val echoQueue = "live"
            override suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long {
                attempts.add(attempt)
                if (attempts.size == 1) {
                    delay(2000)
                    throw ChatFailure(Problem.Network)
                }
                return 5
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        val before = source.fetches
        repeat(2) {
            store.dispatch(Action.Edit("identical"))
            store.dispatch(Action.Send)
            assertEquals("", store.state.value.draft)
            assertEquals(it + 1, store.state.value.outgoing.size)
        }
        store.dispatch(Action.Edit("next reply"))
        runCurrent()
        assertEquals("live", attempts.single().queue)
        suspend fun deliver(id: Long, attempt: SendAttempt) {
            val row = Message(id, client.me, first, 101, "<p>identical</p>", false)
            source.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(row, attempt.id.toString())))))
            runCurrent()
        }
        deliver(4, attempts.first())
        assertEquals(2, attempts.size)
        assertNotEquals(attempts[0].id, attempts[1].id)
        assertEquals(5L, store.state.value.outgoing.single().delivered)
        repeat(2) { deliver(5, attempts.last()) }
        advanceUntilIdle()
        assertTrue(store.state.value.outgoing.isEmpty())
        assertEquals(listOf(2L, 3L, 4L, 5L), store.state.value.messages.map { it.id })
        assertEquals("next reply", store.state.value.draft)
        assertEquals("next reply", store.localDrafts.value.single().text)
        assertNull(store.state.value.sendProblem)
        assertEquals(before, source.fetches)
        sync.cancelAndJoin()
    }

    @Test fun `a late local echo retires only the matching uncertain draft even after navigation`() = runTest {
        val source = Client()
        val client = object : ChatClient by source, EchoClient {
            override val echoQueue = "queue-a"
            override suspend fun send(to: Conversation, text: String, attempt: SendAttempt): Long {
                delay(500)
                throw ChatFailure(Problem.Network)
            }
        }
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        source.updates.emit(setOf(Change.Registered, Change.Subscriptions(listOf(Subscription(channel)))))
        advanceUntilIdle()
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Edit("one"))
        store.dispatch(Action.Send)
        val id = store.state.value.outgoing.single().id
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        assertEquals("", store.state.value.draft)
        assertEquals(id, store.state.value.outgoing.single().id)
        advanceUntilIdle()
        assertEquals(Problem.Send, store.state.value.sendProblem)
        assertEquals("one", store.state.value.draft)
        suspend fun arrive(message: Message) {
            source.updates.emit(setOf(Change.NewMessage, Change.MessageUpdates(listOf(MessageUpdate.New(message, id.toString())))))
            advanceUntilIdle()
        }
        val row = Message(6, client.me, first, 101, "one", false)
        arrive(row.copy(id = 4, sender = Person(2, "Sam")))
        arrive(row.copy(id = 5, conversation = second))
        assertEquals(Problem.Send, store.state.value.sendProblem)
        arrive(row)
        assertNull(store.state.value.sendProblem)
        assertEquals("", store.state.value.draft)
        assertTrue(store.localDrafts.value.isEmpty())
        sync.cancelAndJoin()
    }

    @Test fun `overlapping sends finish independently and late failures follow only their own draft`() = runTest {
        val client = object : ChatClient by Client() {
            override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID): Long {
                if (to == first) {
                    delay(50)
                    throw ChatFailure(Problem.BroadcastDenied)
                }
                delay(100)
                return 21
            }
        }
        val store = WorkspaceStore(client, this)
        for (chat in listOf(first, second)) {
            store.dispatch(Action.Open(chat))
            assertFalse(store.state.value.sending)
            store.dispatch(Action.Edit("same text"))
            store.dispatch(Action.Send)
        }
        advanceTimeBy(75)
        assertTrue(store.state.value.sending)
        assertNull(store.state.value.problem)
        assertNull(store.state.value.sendProblem)
        store.dispatch(Action.Back)
        assertFalse(store.state.value.sending)
        assertEquals(Problem.BroadcastDenied, store.state.value.sendProblem)
        advanceUntilIdle()
        assertNull(store.state.value.sentId)
        assertEquals("same text", store.state.value.draft)
        assertEquals(Problem.BroadcastDenied, store.state.value.sendProblem)
        store.dispatch(Action.Open(second))
        assertEquals("", store.state.value.draft)
        assertNull(store.state.value.sendProblem)
    }

    @Test fun `manual retry keeps its request ID only for an exact retry of a retryable failure`() = runTest {
        val ids = mutableListOf<java.util.UUID>()
        var failure = Problem.Network
        val client = object : ChatClient by Client() {
            override suspend fun send(to: Conversation, text: String, requestId: java.util.UUID): Long {
                ids.add(requestId)
                throw ChatFailure(failure)
            }
        }
        val store = WorkspaceStore(client, this)
        fun send() {
            store.dispatch(Action.Send)
            advanceUntilIdle()
        }
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("hello"))
        send()
        store.dispatch(Action.Latest)
        advanceUntilIdle()
        assertEquals(Problem.Send, store.state.value.sendProblem)
        store.dispatch(Action.DismissSendProblem)
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        for (issue in listOf(Problem.SendPending, Problem.RateLimit, Problem.Credentials, Problem.Forbidden)) {
            failure = issue
            send()
            assertEquals(issue, store.state.value.sendProblem)
            assertEquals(ids.first(), ids.last())
        }
        failure = Problem.Server
        send()
        assertNotEquals(ids.first(), ids.last())
        store.dispatch(Action.Edit("changed"))
        assertNull(store.state.value.sendProblem)
        send()
        store.dispatch(Action.Open(first.copy(topic = "INBOX")))
        send()
        assertEquals(4, ids.distinct().size)
    }

    @Test fun `drafts survive navigation and failed sends without leaking into other topics`() = runTest {
        val client = Client().apply { fail = true }
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        store.dispatch(Action.Send)
        store.dispatch(Action.Send)
        advanceUntilIdle()
        assertEquals(1, client.sends)
        assertEquals(Problem.Send, store.state.value.sendProblem)
        assertNull(store.state.value.sentId)
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(second))
        assertEquals("", store.state.value.draft)
        store.dispatch(Action.Back)
        store.dispatch(Action.Open(first))
        assertEquals("draft", store.state.value.draft)
        client.fail = false
        store.dispatch(Action.Send)
        store.dispatch(Action.Edit("next draft"))
        advanceUntilIdle()
        assertEquals("next draft", store.state.value.draft)
        assertEquals(4L, store.state.value.sentId)
        store.dispatch(Action.Open(second))
        assertNull(store.state.value.sentId)
    }

    @Test fun `home opens once, respects user navigation and changes only on the next explicit visit`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        val inbox = Change.Preferences(mapOf(Preference.HomeView to Setting.Home.Inbox), featureLevel = 510)
        client.updates.emit(setOf(Change.Registered, inbox))
        advanceUntilIdle()
        assertEquals(Screen.Results(Search("is:unread in:home"), true), store.state.value.screen)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("draft"))
        val feed = inbox.copy(values = mapOf(Preference.HomeView to Setting.Home.Combined))
        client.updates.emit(setOf(feed))
        client.updates.emit(setOf(Change.Registered, feed))
        advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        store.goHome()
        advanceUntilIdle()
        assertEquals(Screen.Timeline(), store.state.value.screen)
        store.dispatch(Action.Back)
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        store.dispatch(Action.Open(first))
        assertEquals("draft", store.state.value.draft)
        job.cancel()
    }

    @Test fun `registration arriving after user interaction leaves recent and its search in place`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val job = store.startRefreshing()
        runCurrent()
        store.interaction()
        client.updates.emit(setOf(Change.Registered, Change.Preferences(mapOf(Preference.HomeView to Setting.Home.Inbox))))
        advanceUntilIdle()
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        assertEquals(Setting.Home.Inbox, store.preferences.state.value.home)
        job.cancel()
    }

    @Test fun `landing applies only on entry and explicit anchors, paging and latest take precedence`() = runTest {
        val client = Client()
        val positions = mutableListOf<Position>()
        fun message(id: Long) = Message(id, client.me, first, id, "sample", true)
        client.pageFor = { _, position ->
            positions.add(position)
            when (position) {
                Position.Latest -> Page(listOf(message(100)), false)
                is Position.After -> Page(listOf(message(70)), false, false)
                else -> Page(listOf(message(48), message(50), message(60)), false, false, 50)
            }
        }
        val store = WorkspaceStore(client, this)
        store.reading.landAt(Landing.Conversations)
        advanceUntilIdle()
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        assertEquals(Position.Latest, positions.last())
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        assertEquals(Position.FirstUnread, positions.last())
        assertEquals(50L, store.state.value.feedAnchor)
        store.dispatch(Action.Edit("preserved"))
        store.dispatch(Action.Newer)
        advanceUntilIdle()
        assertEquals(Position.After(60), positions.last())
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertTrue(positions.last() is Position.Around)
        store.dispatch(Action.Latest)
        advanceUntilIdle()
        assertEquals(Position.Latest, positions.last())
        assertNull(store.state.value.feedAnchor)
        assertEquals("preserved", store.state.value.draft)
        store.dispatch(Action.Open(first, 48))
        advanceUntilIdle()
        assertEquals(Position.Around(48), positions.last())
        store.reading.landAt(Landing.Unread)
        advanceUntilIdle()
        store.openView(NavigationView("feed", true))
        advanceUntilIdle()
        assertEquals(Position.FirstUnread, positions.last())
        store.dispatch(Action.Latest)
        advanceUntilIdle()
        assertEquals(100L, store.state.value.messages.single().id)
        assertFalse(store.state.value.newer)
    }

    @Test fun `search positions preserve conversation scope without broadening saved views or bulk flags`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("Unfinished reply"))
        advanceUntilIdle()
        val row = store.state.value.messages.first()
        val positions = mutableListOf<Position>()
        client.pageFor = { feed, position ->
            if (feed is Feed.Results) {
                positions.add(position)
                assertEquals(listOf(Term("channel", "10"), Term("topic", "Inbox"), Term("is", "starred")), feed.query.terms)
            }
            Page(listOf(row.copy(id = 10L), row.copy(id = 12L)), false, false)
        }
        store.dispatch(Action.Find("date:2026-03-08 is:starred", first))
        store.dispatch(Action.Find("channel:20 is:starred", first))
        advanceUntilIdle()
        assertEquals(Screen.Thread(first), store.state.value.screen)
        store.dispatch(Action.Find("near:11 is:starred", first))
        advanceUntilIdle()
        val query = (store.state.value.screen as Screen.Results).query
        assertNull(query.viewFragment(listOf(channel)))
        assertEquals(12L, store.state.value.feedAnchor)
        client.read.add(12L)
        store.dispatch(Action.MarkRange(false))
        store.dispatch(Action.Older)
        advanceUntilIdle()
        store.dispatch(Action.Newer)
        advanceUntilIdle()
        assertEquals(listOf(12L), client.read)
        assertEquals(listOf(Position.Around(11), Position.Before(10), Position.After(12)), positions)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertEquals("Unfinished reply", store.state.value.draft)
    }

    @Test fun `search distinguishes filters from position directives and validates calendar dates before submitting`() {
        val date = Search("date:2026-03-08 sender:me")
        assertEquals(SearchIssue.UnsupportedDate, date.issue(444))
        assertNull(date.issue(445))
        assertEquals(Position.Date(java.time.Instant.parse("2026-03-08T05:00:00Z").epochSecond),
            date.initialPosition(java.time.ZoneId.of("America/New_York")))
        assertEquals(listOf(Term("sender", "me")), date.terms)
        assertEquals(SearchIssue.InvalidDate, Search("date:2025-02-29").issue(445))
        assertEquals(SearchIssue.MultipleAnchors, Search("near:12 date:2026-01-02").issue(445))
        for (invalid in listOf("id:", "id:0", "near:abc", "-near:2", "id:999999999999999999999"))
            assertEquals(SearchIssue.InvalidId, Search(invalid).issue(445))
        assertEquals(listOf(Term("search", "\"near:42\"")), Search("\"near:42\"").terms)
        assertEquals("narrow/id/12", Search("id:12").viewFragment(emptyList()))
        assertFalse(NavigationView("narrow/id/bad", true).supported)
    }

    @Test fun `search capabilities apply to typed filters, completion and legacy saved fragments`() {
        for ((text, level) in listOf("channels:archived" to 489, "is:muted" to 366, "is:followed" to 265,
            "has:reaction" to 249, "dm-including:2" to 177, "topic:\"\"" to 334)) {
            val search = Search("-$text")
            assertEquals(SearchIssue.UnsupportedFilter, search.issue(level - 1))
            assertNull(search.issue(level))
            val view = NavigationView(search.viewFragment(emptyList())!!, true)
            assertFalse(view.available(level - 1))
            assertTrue(view.available(level))
        }
        assertEquals(Search("channel:10 -channels:public").terms, Search("stream:10 -streams:public").terms)
        assertEquals(Search("is:dm dm:2").terms, NavigationView("narrow/is/private/pm-with/2-Sam", true).query!!.terms)
        val text = "-streams:arc sender:me"
        fun completion(level: Int) = Selection(text, text.indexOf(' ')).searchCompletion(emptyList(), level)!!
        fun choices(level: Int) = completion(level).options(Workspace(), SearchData(), "", 1)
        assertTrue(choices(488).isEmpty())
        assertEquals("-streams:archived sender:me", completion(489).choose(choices(489).single()).text)
        assertEquals(SearchIssue.UnknownOperand, Search("-in:all").issue(525))
        assertEquals(SearchIssue.UnknownOperand, Search("has:file").issue(525))
        assertFalse(NavigationView("narrow/has/unknown", true).supported)
        assertEquals(SearchIssue.MixedDestinations, Search("is:dm", first).issue(525))
        assertNull(Search("-is:dm channel:design").issue(525))
    }

    @Test fun `search completion replaces only the active operand and preserves exact topics in saved views`() {
        val channels = listOf(channel, Channel(20, "123"), Channel(30, "Release notes"))
        val state = Workspace(subscriptions = channels.associate { it.id to Subscription(it) })
        fun completion(text: String, cursor: Int = text.length) = Selection(text, cursor).searchCompletion(channels, 525)
        val channelQuery = completion("star -channel:12 is:dm", "star -channel:12".length)!!
        val number = channelQuery.options(state, SearchData(), "general chat", 1).single()
        assertEquals("star -channel:20 is:dm", channelQuery.choose(number).text)
        val query = completion("channel:\"Release notes\" topic:\"")!!
        assertEquals(SearchSource.Topics(channels.last()), query.source)
        val label = "A \"quote\" + 20%22 -sender:me"
        val data = SearchData(query.source, topics = listOf(Topic(label, 60), Topic("", 50)))
        val choices = query.options(state, data, "general chat", 1)
        assertEquals(listOf(label, "general chat"), choices.map { it.label })
        for ((choice, expected) in choices.zip(listOf(label, ""))) {
            val search = Search(query.choose(choice).text)
            assertEquals(listOf(Term("channel", "Release notes"), Term("topic", expected)), search.terms)
            val saved = NavigationView(search.viewFragment(channels)!!, true)
            assertEquals(Term("topic", expected), saved.query!!.terms.last())
        }
        assertNull(completion("\"sender:Sam\""))
        assertNull(completion("https://example.org/topic:plan"))
        assertNull(completion("sender:2 keyword"))
        assertNull(completion("channel:unknown topic:"))
    }

    @Test fun `inclusive DM suggestions edit one participant and preserve other filters and negation`() {
        val data = SearchData(SearchSource.People, listOf(Person(1, "Me"), Person(2, "Sam"), Person(3, "Lee"), Person(4, "Robin")))
        val state = Workspace(mutesLoaded = true, mutedUsers = setOf(3L))
        val start = "-dm-including:Sa is:unread"
        val selection = Selection(start, start.indexOf(' '))
        assertNull(selection.searchCompletion(emptyList(), 176))
        val first = selection.searchCompletion(emptyList(), 177)!!
        val more = first.choose(first.options(state, data, "", 1).single(), another = true)
        assertEquals("-dm-including:2, is:unread", more.text)
        assertEquals(SearchIssue.ChoosePerson, Search(more.text).issue(177))
        val next = more.searchCompletion(emptyList(), 177)!!
        val robin = next.options(state, data, "", 1).single()
        assertEquals(4L, robin.id)
        val query = Search(next.choose(robin).text)
        assertEquals("-dm-including:2,4 is:unread", query.text)
        assertEquals(Search("-dm-including:2 -dm-including:4 is:unread").terms, query.terms)
        assertEquals(SearchIssue.UnsupportedFilter, query.issue(176))
        assertNull(query.issue(177))
        assertEquals(SearchIssue.MixedDestinations, Search("dm-including:2,4 channel:10").issue(530))
        assertEquals(SearchIssue.ChoosePerson, Search("dm-including:2,2").issue(530))
        assertEquals(SearchIssue.ChoosePerson, Search("sender:2,4").issue(530))
    }

    @Test fun `replacing a selected middle participant preserves both neighbors and the saved query`() {
        val data = SearchData(SearchSource.People, listOf(Person(1, "Me"), Person(2, "Sam"), Person(3, "Lee"), Person(4, "Robin")))
        val state = Workspace(mutesLoaded = true)
        for (operator in listOf("dm", "dm-including", "-dm", "-dm-including")) {
            val text = "is:dm $operator:2,57,4 -has:image"
            val start = text.indexOf("57")
            fun edit(length: Int) = Selection(text, start, start + length).searchCompletion(emptyList(), 530)
            assertNull(edit(1))
            assertNull(edit(4))
            val completion = edit(2)!!
            val option = completion.options(state, data, "", 1).single()
            assertEquals(3L, option.id)
            val selected = completion.choose(option)
            assertEquals(Selection(text.replace("57", "3"), start + 1), selected)
            val query = Search(selected.text)
            val saved = NavigationView(query.viewFragment(emptyList())!!, true)
            assertEquals(query, saved.query)
        }
    }

    @Test fun `search people use exact IDs and group DMs exclude muted and already selected people`() {
        val data = SearchData(SearchSource.People, listOf(Person(1, "Me"), Person(2, "Sam Lee"), Person(3, "Sam Lee"), Person(4, "Robin")))
        val state = Workspace(mutesLoaded = true, mutedUsers = setOf(3L))
        fun completion(text: String) = Selection(text, text.length).searchCompletion(emptyList(), 525)!!
        val name = completion("-sender:Sam Le")
        assertTrue(name.options(state.copy(mutesLoaded = false), data, "", 1).isEmpty())
        val sam = name.options(state, data, "", 1).single()
        assertEquals("-sender:2 ", name.choose(sam).text)
        val group = completion("dm:Sa").choose(sam, another = true)
        assertEquals(SearchIssue.ChoosePerson, Search(group.text).issue(525))
        val more = completion(group.text)
        val robin = more.options(state, data, "", 1).single()
        assertEquals("dm:2,4 ", more.choose(robin).text)
        assertEquals(SearchIssue.ChoosePerson, Search("sender:Sam Lee").issue(525))
        assertEquals(SearchIssue.UnsupportedMentions, Search("mentions:2").issue(445))
        assertNull(Search("mentions:2 dm:alex@example.org,sam@example.org").issue(446))
    }

    @Test fun `people suggestions favor later prefixes and stop after fifty eligible prefixes`() {
        val people = object : AbstractList<Person>() {
            override val size = 10000
            override fun get(index: Int): Person {
                check(index < 152)
                return Person(index.toLong(), if (index < 100) "Alex Sam $index" else "Sam $index")
            }
        }
        val data = SearchData(SearchSource.People, people)
        val state = Workspace(mutesLoaded = true, mutedUsers = setOf(100L))
        val text = "dm:102,Sam"
        val options = Selection(text, text.length).searchCompletion(emptyList(), 525)!!.options(state, data, "", 1)
        assertEquals((101L..151L).filterNot { it == 102L }, options.map { it.id })
    }

    @Test fun `topic suggestions stop at fifty distinct prefixes and preserve casing empty topics and recent order`() {
        val rows = object : AbstractList<Topic>() {
            override val size = 10000
            override fun get(index: Int): Topic {
                check(index < 151)
                val label = when (index) {
                    in 0..99 -> "Other plan $index"
                    100 -> ""
                    101 -> "Plan A"
                    102 -> "PLAN A"
                    else -> "Plan $index"
                }
                return Topic(label, 10000L - index)
            }
        }
        val text = "channel:design topic:plan"
        val completion = Selection(text, text.length).searchCompletion(listOf(channel), 525)!!
        val options = completion.options(Workspace(), SearchData(completion.source, topics = rows), "Planning", 1)
        assertEquals(listOf("Planning", "Plan A") + (103..150).map { "Plan $it" }, options.map { it.label })
        assertEquals("channel:design topic:\"\" ", completion.choose(options.first()).text)
        val local = Workspace(messages = listOf("Done plan", "PLAN", "Plan", "Next plan").mapIndexed { i, name ->
            Message(i.toLong(), Person(1, "Alex"), first.copy(topic = name), 0, "", false)
        })
        val recent = Selection("topic:plan", 10).searchCompletion(emptyList(), 525)!!
        assertEquals(listOf("Plan", "Next plan", "Done plan"), recent.options(local, SearchData(), "", 1).map { it.label })
    }

    @Test fun `search lookups are coalesced while typing and stale directories never replace topic suggestions`() = runTest {
        var loads = 0
        val client = object : ChatClient by Client() {
            override suspend fun people(): List<Person> {
                loads++
                withContext(NonCancellable) { delay(300) }
                return listOf(Person(7, "Stale"))
            }
            override suspend fun topics(channel: Channel) = listOf(Topic("Review", 11))
        }
        val suggestions = SearchSuggestions(client, this)
        suggestions.show(SearchSource.People)
        advanceTimeBy(150)
        suggestions.show(SearchSource.People)
        advanceTimeBy(150)
        suggestions.show(SearchSource.Topics(channel))
        advanceUntilIdle()
        assertEquals(1, loads)
        assertEquals(listOf(Topic("Review", 11)), suggestions.state.value.topics)
        assertTrue(suggestions.state.value.people.isEmpty())
        suggestions.show(SearchSource.People)
        suggestions.show(null)
        advanceUntilIdle()
        assertEquals(1, loads)
        assertEquals(SearchData(), suggestions.state.value)
    }

    @Test fun `with is a dynamic conversation filter independent of paging and explicit scopes`() {
        val query = Search("with:109 sender:me near:111")
        assertEquals(SearchIssue.UnsupportedWith, query.issue(270))
        assertNull(query.issue(271))
        assertEquals(Position.Around(111), query.initialPosition())
        assertEquals(listOf(Term("with", "109"), Term("sender", "me")), query.terms)
        assertEquals(SearchIssue.ConflictingScope, Search("with:109", first).issue(525))
        assertEquals(SearchIssue.MultipleWith, Search("with:109 with:110").issue(525))
        for (invalid in listOf("with:", "with:0", "-with:1", "with:2a"))
            assertEquals(SearchIssue.InvalidId, Search(invalid).issue(525))
        val saved = Search("channel:10 topic:Inbox with:109")
        assertFalse(saved.canMarkRange)
        assertEquals(saved, NavigationView(saved.viewFragment(emptyList())!!, true).query)

        val muted = Person(3, "Sam")
        val row = Message(109, muted, Conversation.Direct.of(listOf(muted), Person(1, "Me")), 1, "", false)
        val results = Workspace(Screen.Results(Search("dm:2 with:109")), listOf(row), mutedUsers = setOf(3))
        assertTrue(results.browsableMessages().isEmpty())
        assertEquals(listOf(row), results.copy(screen = Screen.Results(Search("dm:3"))).browsableMessages())
    }

    @Test fun `boundary jumps fetch missing ends of the same search and reuse loaded history`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.mutes.apply(emptySet())
        store.dispatch(Action.Open(first))
        store.dispatch(Action.Edit("keep"))
        advanceUntilIdle()
        val row = store.state.value.messages.first()
        val visits = mutableListOf<Position>()
        client.pageFor = { feed, position ->
            if (feed is Feed.Results) {
                assertEquals(Feed.Results(Search("hello", first)), feed)
                visits.add(position)
            }
            if (position == Position.Oldest) Page(listOf(row, row.copy(id = 3)), true, false, historyLimited = true)
            else Page(listOf(row.copy(id = 99)), false)
        }
        store.dispatch(Action.Find("hello", first))
        advanceUntilIdle()
        store.dispatch(Action.JumpBoundary(oldest = true))
        advanceUntilIdle()
        val head = store.state.value
        assertEquals(row.id, head.feedAnchor)
        assertTrue(head.newer && head.historyLimited && !head.more)
        store.dispatch(Action.JumpBoundary(oldest = true))
        assertEquals(head.jump + 1, store.state.value.jump)
        store.dispatch(Action.JumpBoundary(oldest = false))
        advanceUntilIdle()
        assertNull(store.state.value.feedAnchor)
        assertEquals(99L, store.state.value.messages.single().id)
        assertFalse(store.state.value.historyLimited)
        assertEquals(listOf(Position.Latest, Position.Oldest, Position.Latest), visits)
        store.dispatch(Action.Back)
        assertEquals("keep", store.state.value.draft)
        assertTrue(client.read.isEmpty())
    }

    @Test fun `oldest jump skips muted topic rows and ignores late responses after leaving the feed`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        val sync = store.startRefreshing()
        runCurrent()
        client.updates.emit(setOf(Change.Visibility(listOf(first.setting(TopicVisibility.Muted)))))
        advanceUntilIdle()
        val row = Message(10, client.me, first, 0, "hello", true)
        client.pageFor = { _, position ->
            if (position == Position.Oldest) {
                withContext(NonCancellable) { delay(100) }
                Page(listOf(row, row.copy(id = 11, conversation = second)), true, false)
            } else Page(listOf(row.copy(id = 90, conversation = second)), false)
        }
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        store.dispatch(Action.JumpBoundary(oldest = true))
        advanceUntilIdle()
        assertEquals(11L, store.state.value.feedAnchor)
        store.dispatch(Action.JumpBoundary(oldest = false))
        advanceUntilIdle()
        store.dispatch(Action.JumpBoundary(oldest = true))
        runCurrent()
        store.dispatch(Action.Back)
        advanceUntilIdle()
        store.dispatch(Action.JumpBoundary(oldest = true))
        advanceUntilIdle()
        assertEquals(Screen.Home(Tab.Recent), store.state.value.screen)
        assertNull(store.state.value.feedAnchor)
        assertEquals(90L, store.state.value.messages.single().id)
        sync.cancelAndJoin()
    }

    @Test fun `date jumps respect server support, retain the narrow and ignore cancelled responses`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Find("channel:10"))
        advanceUntilIdle()
        val query = store.state.value.feed
        val row = store.state.value.messages.last()
        var dates = 0
        client.pageFor = { feed, position ->
            if (position is Position.Date) {
                dates++
                assertEquals(query, feed)
                if (position.at == 40L) throw ChatFailure(Problem.Network)
                withContext(NonCancellable) { delay(100) }
                Page(listOf(row.copy(id = 9), row.copy(id = 10)), false, false, 9)
            } else Page(listOf(row), true)
        }
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 444), true)
        store.dispatch(Action.JumpToDate(10))
        advanceUntilIdle()
        assertEquals(0, dates)
        store.preferences.apply(Change.Preferences(emptyMap(), featureLevel = 445), true)
        store.dispatch(Action.JumpToDate(20))
        advanceUntilIdle()
        assertEquals(9L, store.state.value.feedAnchor)
        assertTrue(store.state.value.newer)
        store.dispatch(Action.JumpToDate(40))
        advanceUntilIdle()
        assertEquals(Problem.Network, store.state.value.problem)
        assertEquals(9L, store.state.value.feedAnchor)
        store.dispatch(Action.JumpToDate(30))
        runCurrent()
        store.dispatch(Action.Select(Tab.Direct))
        advanceUntilIdle()
        assertEquals(listOf(row), store.state.value.messages)
        assertNull(store.state.value.feedAnchor)
    }

    @Test fun `uploaded image autoplay is opt in and independent of web animation preferences`() = runTest {
        val disk = object : ReadPolicyStorage {
            var value = ReadingOptions(inAppBrowser = true)
            var fail = true
            override suspend fun load() = value
            override suspend fun save(options: ReadingOptions) {
                if (fail) error("unavailable")
                value = options
            }
        }
        val reading = DeviceReading(this, disk)
        val store = WorkspaceStore(Client(), this, reading)
        store.preferences.apply(Change.Preferences(mapOf(Preference.AnimatedPreviews to Setting.Playback.Always)), false)
        advanceUntilIdle()
        assertEquals(false, reading.state.value.options?.autoplayImages)
        reading.autoplayImages(true)
        assertEquals(true, reading.state.value.options?.autoplayImages)
        advanceUntilIdle()
        assertEquals(false, reading.state.value.options?.autoplayImages)
        assertEquals(Problem.Storage, reading.state.value.problem)
        disk.fail = false
        reading.autoplayImages(true)
        advanceUntilIdle()
        store.preferences.apply(Change.Preferences(mapOf(Preference.AnimatedPreviews to Setting.Playback.Never)), false)
        val restored = DeviceReading(this, disk)
        advanceUntilIdle()
        assertEquals(ReadingOptions(inAppBrowser = true, autoplayImages = true), restored.state.value.options)
        assertEquals(Setting.Playback.Never, store.preferences.state.value.values[Preference.AnimatedPreviews])
    }

    @Test fun `website tabs preview immediately, roll back on failure and survive unrelated reading changes`() = runTest {
        val disk = object : ReadPolicyStorage {
            var value = ReadingOptions(Setting.Read.Never, Landing.Conversations, Setting.Theme.Dark)
            var fail = true
            override suspend fun load() = value
            override suspend fun save(options: ReadingOptions) {
                delay(500)
                if (fail) error("unavailable")
                value = options
            }
        }
        val reading = DeviceReading(this, disk)
        advanceUntilIdle()
        val original = disk.value
        assertFalse(original.inAppBrowser)
        reading.inAppBrowser(true)
        assertEquals(original.copy(inAppBrowser = true), reading.state.value.options)
        advanceUntilIdle()
        assertEquals(original, reading.state.value.options)
        assertEquals(Problem.Storage, reading.state.value.problem)
        disk.fail = false
        reading.inAppBrowser(true)
        advanceUntilIdle()
        reading.theme(Setting.Theme.Light)
        advanceUntilIdle()
        val restored = DeviceReading(this, disk)
        advanceUntilIdle()
        assertEquals(original.copy(inAppBrowser = true, theme = Setting.Theme.Light), restored.state.value.options)
        restored.inAppBrowser(false)
        advanceUntilIdle()
        assertEquals(original.copy(theme = Setting.Theme.Light), disk.value)
    }

    @Test fun `device reading waits for restore, ignores web settings and allows explicit reads with retry`() = runTest {
        val disk = object : ReadPolicyStorage {
            var value = ReadingOptions(Setting.Read.Never)
            var failure = true
            override suspend fun load(): ReadingOptions {
                delay(500)
                if (failure) error("unavailable")
                return value
            }
            override suspend fun save(options: ReadingOptions) {
                if (failure) error("unavailable")
                value = options
            }
        }
        val client = Client()
        val reading = DeviceReading(this, disk)
        val store = WorkspaceStore(client, this, reading)
        store.dispatch(Action.Open(first))
        runCurrent()
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertEquals(Problem.Storage, reading.state.value.problem)
        store.dispatch(Action.Seen(listOf(3)))
        disk.failure = false
        reading.restore()
        advanceUntilIdle()
        store.preferences.apply(Change.Preferences(mapOf(Preference.WebRead to Setting.Read.Always)), true)
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        client.fail = true
        store.dispatch(Action.Read(3))
        advanceUntilIdle()
        assertEquals(Problem.Network, store.state.value.problem)
        assertTrue(store.state.value.messages.last().unread)
        client.fail = false
        store.dispatch(Action.Read(3))
        advanceUntilIdle()
        assertFalse(store.state.value.messages.last().unread)
        assertEquals(listOf(3L), client.read)
        disk.failure = true
        reading.set(Setting.Read.Always)
        assertEquals(Setting.Read.Never, reading.state.value.policy)
        advanceUntilIdle()
        assertEquals(Setting.Read.Never, reading.state.value.policy)
        assertEquals(Problem.Storage, reading.state.value.problem)
        reading.theme(Setting.Theme.Dark)
        assertEquals(Setting.Theme.Dark, reading.state.value.options?.theme)
        advanceUntilIdle()
        assertEquals(Setting.Theme.System, reading.state.value.options?.theme)
        disk.failure = false
        reading.set(Setting.Read.Conversations)
        advanceUntilIdle()
        assertNull(reading.state.value.problem)
        assertEquals(Setting.Read.Conversations, disk.value.policy)
        reading.landAt(Landing.Unread)
        assertEquals(Landing.Unread, reading.state.value.options?.landing)
        advanceUntilIdle()
        assertEquals(ReadingOptions(Setting.Read.Conversations, Landing.Unread), disk.value)
        reading.theme(Setting.Theme.Light)
        advanceUntilIdle()
        store.preferences.apply(Change.Preferences(mapOf(Preference.WebTheme to Setting.Theme.Dark)), false)
        val restored = DeviceReading(this, disk)
        advanceUntilIdle()
        assertEquals(ReadingOptions(Setting.Read.Conversations, Landing.Unread, Setting.Theme.Light), restored.state.value.options)
        assertEquals(Setting.Theme.Dark, store.preferences.state.value.values[Preference.WebTheme])
    }

    @Test fun `conversations only leaves channel and combined feeds unread and marks visible thread messages`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.reading.set(Setting.Read.Conversations)
        store.dispatch(Action.OpenFeed(channel))
        advanceUntilIdle()
        store.dispatch(Action.Seen(listOf(3)))
        store.openView(NavigationView("feed", true))
        advanceUntilIdle()
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertTrue(client.read.isEmpty())
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Seen(listOf(3)))
        advanceUntilIdle()
        assertEquals(listOf(3L), client.read)
    }

    @Test fun `plan boundary follows the oldest page through refresh but not a jump or another conversation`() = runTest {
        val client = Client()
        val row = Message(10, client.me, first, 0, "hello", false)
        client.pageFor = { _, position -> when (position) {
            is Position.Before -> Page(emptyList(), true, false, historyLimited = true)
            else -> Page(listOf(row), false)
        } }
        val store = WorkspaceStore(client, this)
        advanceUntilIdle()
        store.dispatch(Action.Older)
        advanceUntilIdle()
        assertTrue(store.state.value.historyLimited)
        assertFalse(store.state.value.more)
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        assertFalse(store.state.value.historyLimited)
        store.dispatch(Action.Back)
        advanceUntilIdle()
        assertTrue(store.state.value.historyLimited)
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Older)
        advanceUntilIdle()
        assertTrue(store.state.value.historyLimited)
        store.dispatch(Action.Latest)
        advanceUntilIdle()
        assertFalse(store.state.value.historyLimited)
    }

    @Test fun `refresh preserves overlapping history and only marks visible unread messages`() = runTest {
        val client = Client()
        val store = WorkspaceStore(client, this)
        store.dispatch(Action.Open(first))
        advanceUntilIdle()
        store.dispatch(Action.Older)
        advanceUntilIdle()
        client.newest = 4
        store.dispatch(Action.Refresh)
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L, 3L, 4L), store.state.value.messages.map { it.id })
        assertFalse(store.state.value.more)
        store.dispatch(Action.Seen(listOf(2, 3, 500)))
        advanceUntilIdle()
        assertEquals(listOf(3L), client.read)
    }
}
