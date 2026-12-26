package chat.zurill.core

import java.lang.reflect.Proxy
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DirectDeletionTest {
    private val actor = Person(1, "Alex")
    private val member = Person(2, "Sam")
    private val bot = Person(3, "Reports")
    private val group = Conversation.Direct.of(listOf(bot, member), actor)
    private val pair = Conversation.Direct.of(listOf(bot), actor)
    private val self = Conversation.Direct.of(listOf(actor), actor)
    private val grant = GroupPermission(setOf(actor.id), emptySet())
    private val any = MessagePolicy(530, delete = DeleteGroups(any = grant))
    private val own = MessagePolicy(530, delete = DeleteGroups(own = grant), deleteLimit = 600)

    private fun row(id: Long, sender: Person = actor, chat: Conversation = group) =
        Message(id, sender, chat, any.now(), "", false)

    private val unused = Proxy.newProxyInstance(ChatClient::class.java.classLoader, arrayOf(ChatClient::class.java)) { _, method, _ ->
        error("Unexpected call: ${method.name}")
    } as ChatClient

    private inner class Client(val chat: Conversation.Direct = group) : ChatClient by unused {
        override val me = actor
        var role = UserRole.Administrator
        var owner = actor.id
        var current = true
        var destination: Conversation = chat
        var rows = listOf(row(1, chat = chat), row(2, chat = chat))
        val requests = mutableListOf<Position>()
        val events = mutableListOf<String>()
        var groupChecks = 0
        var botChecks = 0
        var read: ((Position) -> Page)? = null
        var write: suspend (Long) -> Unit = {}

        override suspend fun currentRole() = role
        override suspend fun messageConversation(id: Long): Conversation {
            assertTrue(rows.any { it.id == id })
            return destination
        }
        override suspend fun groups(): List<UserGroup> {
            groupChecks++
            return listOf(UserGroup(10, "Team", "", emptySet(), setOf(11)), UserGroup(11, "Admins", "", setOf(me.id), emptySet()))
        }
        override suspend fun subscriptionUsers(id: Long): List<OrganizationUser> {
            botChecks++
            return listOf(OrganizationUser(bot, UserRole.Bot, true, owner), OrganizationUser(member, UserRole.Member, true))
        }
        override suspend fun directDeletionPage(chat: Conversation.Direct, position: Position, limit: Int): Page {
            assertSame(this.chat, chat)
            assertEquals(if (position is Position.Around) 1 else historyPageSize, limit)
            requests.add(position)
            read?.let { return it(position) }
            val earlier = when (position) {
                Position.Latest -> rows
                is Position.Before -> rows.filter { it.id < position.id }
                is Position.Around -> rows.filter { it.id == position.id }
                else -> error("Unexpected position")
            }
            return Page(earlier.takeLast(limit), earlier.size <= limit, position == Position.Latest)
        }
        override suspend fun change(id: Long, change: MessageChange) {
            assertEquals(MessageChange.Delete, change)
            events.add("write $id")
            write(id)
        }

        suspend fun clear(anchor: Long = 1, policy: MessagePolicy = any) = clearDirect(chat, anchor, policy,
            { current }, { events.add("start $it") }, { events.add("done $it") })

        suspend fun blocked(anchor: Long = 1, policy: MessagePolicy = any) {
            assertTrue(runCatching { clear(anchor, policy) }.exceptionOrNull() is ChatFailure)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun `owner preflights every group page and freezes IDs even when review was far from newest`() = runTest {
        val client = Client()
        client.role = UserRole.Owner
        client.owner = member.id
        val renamed = Conversation.Direct.of(listOf(member.copy(name = "New name"), bot), actor)
        client.rows = (1L..153).map { row(it, listOf(actor, member, bot)[(it % 3).toInt()], renamed).copy(timestamp = 1) }
        val positions = listOf(Position.Latest, Position.Before(79), Position.Before(4))
        client.write = { id ->
            assertEquals(positions, client.requests)
            if (id == 153L) client.rows += row(154, member)
            client.rows = client.rows.filterNot { it.id == id }
        }
        val nested = GroupPermission(emptySet(), setOf(10))
        client.clear(2, own.copy(delete = DeleteGroups(any = nested)))
        assertEquals(1, client.groupChecks)
        assertEquals(0, client.botChecks)
        assertEquals(listOf(154L), client.rows.map { it.id })
        assertEquals((153L downTo 1).flatMap { listOf("start $it", "write $it", "done $it") }, client.events)
    }

    @Test fun `only administrators and owners can clear even with explicit permission for every row`() = runTest {
        for (role in UserRole.entries - setOf(UserRole.Administrator, UserRole.Owner)) {
            val client = Client(self)
            client.role = role
            client.blocked()
            assertTrue(client.requests.isEmpty())
        }
        Client(self).blocked(policy = MessagePolicy(530))
        Client(self).blocked(policy = MessagePolicy())
        val notes = Client(self)
        notes.clear(policy = own)
        assertEquals(2, notes.events.count { it.startsWith("done") })
    }

    @Test fun `demotion during the history scan blocks the first delete despite an explicit grant`() = runTest {
        val client = Client()
        client.read = { position ->
            if (position == Position.Latest) Page(listOf(row(2)), oldest = false)
            else {
                client.role = UserRole.Member
                Page(listOf(row(1)), oldest = true, newest = false)
            }
        }
        val failure = runCatching { client.clear() }.exceptionOrNull() as ChatFailure
        assertEquals(Problem.Forbidden, failure.problem)
        assertEquals(listOf(Position.Latest, Position.Before(2)), client.requests)
        assertTrue(client.events.isEmpty())
    }

    @Test fun `own grant checks each deadline and actual bot ownership before any write`() = runTest {
        val client = Client(pair)
        client.rows = listOf(row(1, bot, pair), row(2, bot, pair), row(3, actor, pair))
        client.owner = member.id
        client.blocked(policy = own)
        client.owner = actor.id
        val recent = client.rows
        client.rows = listOf(recent.first().copy(timestamp = own.now() - 600)) + recent.drop(1)
        client.blocked(policy = own)
        client.rows = recent
        client.botChecks = 0
        client.clear(policy = own)
        assertEquals(1, client.botChecks)
        assertEquals(3, client.events.count { it.startsWith("done") })

        val mixed = Client()
        mixed.rows = listOf(row(1, member)) + (2L..76).map { row(it) }
        mixed.blocked(76, own)
        assertEquals(2, mixed.requests.size)
    }

    @Test fun `anchor must exist in the exact DM and still match after preflight`() = runTest {
        Client().blocked(0)
        Client().blocked(3)
        Client().apply { destination = pair }.blocked()
        Client().apply { destination = Conversation.Thread(Channel(2, "Sam"), "Reports") }.blocked()
        Client().apply { rows = listOf(row(1, bot, pair), row(2)) }.blocked()
        Client().apply { rows = listOf(row(1, Person(4, "Sam")), row(2)) }.blocked()
    }

    @Test fun `limited malformed stalled or overlapping pages abort the whole operation`() = runTest {
        for (older in listOf(Page(emptyList(), false), Page(emptyList(), true, historyLimited = true),
            Page(listOf(row(1)), true, anchor = 2),
            Page(listOf(row(1)), true, historyLimited = true), Page(listOf(row(0)), true),
            Page(listOf(row(1), row(1)), true), Page(listOf(row(2), row(1)), true),
            Page(listOf(row(3)), true), Page(listOf(row(4)), true), Page(listOf(row(1, bot, pair)), true))) {
            val client = Client()
            client.read = { if (it == Position.Latest) Page(listOf(row(3)), false) else older }
            client.blocked(3)
        }
        Client().apply { read = { Page(rows, true, newest = false) } }.blocked()
        Client().apply { read = { throw ChatFailure(Problem.Network) } }.blocked()
    }

    @Test fun `a full final page can require an empty oldest page to establish the boundary`() = runTest {
        val client = Client()
        client.read = { if (it == Position.Latest) Page((1L..75).map { id -> row(id) }, false)
            else Page(emptyList(), true, newest = false, anchor = 1) }
        client.clear()
        assertEquals(listOf(Position.Latest, Position.Before(1)), client.requests)
        assertEquals(75, client.events.count { it.startsWith("done") })
    }

    @Test fun `an oversized conversation is rejected before deleting a partial snapshot`() = runTest {
        val client = Client()
        val last = 131_073L
        client.read = { position ->
            val end = (position as? Position.Before)?.id?.minus(1) ?: last
            val start = maxOf(1L, end - historyPageSize + 1)
            Page((start..end).map { row(it) }, oldest = start == 1L, newest = end == last)
        }
        client.blocked(last)
    }

    @Test fun `uncertain write stops immediately without retry or a false acknowledgement`() = runTest {
        val client = Client()
        client.rows += row(3)
        client.write = { if (it == 2L) throw ChatFailure(Problem.Network) }
        val error = runCatching { client.clear() }.exceptionOrNull() as ChatFailure
        assertEquals(Problem.Network, error.problem)
        assertEquals(listOf("start 3", "write 3", "done 3", "start 2", "write 2"), client.events)
    }

    @Test fun `rate limited reads and writes resume after the server delay without including arrivals`() = runTest {
        val client = Client()
        client.read = {
            client.read = null
            throw ChatFailure(Problem.RateLimit, 2_500)
        }
        client.write = { id ->
            if (id == 1L) {
                client.rows += row(3)
                client.write = {}
                throw ChatFailure(Problem.RateLimit, 1_234)
            }
        }
        client.clear()
        assertEquals(3_734L, testScheduler.currentTime)
        assertEquals(listOf(Position.Latest, Position.Latest, Position.Around(1)), client.requests)
        assertEquals(listOf("start 2", "write 2", "done 2", "start 1", "write 1", "start 1", "write 1", "done 1"), client.events)
    }

    @Test fun `retry requires current admin role verified destination and current bot ownership`() = runTest {
        for (invalidate in listOf<Client.() -> Unit>({ current = false }, { role = UserRole.Member }, { owner = member.id },
            { rows = emptyList() }, { rows = listOf(row(1, bot, group)) })) {
            val client = Client(pair)
            client.rows = listOf(row(1, bot, pair))
            client.write = { throw ChatFailure(Problem.RateLimit) }
            val operation = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.clear(policy = own) } }
            client.invalidate()
            assertEquals(Problem.Forbidden, (operation.await().exceptionOrNull() as ChatFailure).problem)
            assertEquals(listOf("start 1", "write 1"), client.events)
        }
    }

    @Test fun `rate limits have bounded retries and waits that can be cancelled`() = runTest {
        val client = Client()
        client.write = { throw ChatFailure(Problem.RateLimit) }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.clear() }
        job.cancelAndJoin()
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(listOf("start 2", "write 2"), client.events)

        client.events.clear()
        assertEquals(Problem.RateLimit, (runCatching { client.clear() }.exceptionOrNull() as ChatFailure).problem)
        assertEquals(180_000L, testScheduler.currentTime)
        assertEquals(4, client.events.count { it == "write 2" })
        client.events.clear()
        client.write = { throw ChatFailure(Problem.RateLimit, 120_001) }
        assertEquals(Problem.RateLimit, (runCatching { client.clear() }.exceptionOrNull() as ChatFailure).problem)
        assertEquals(listOf("start 2", "write 2"), client.events)
        assertEquals(180_000L, testScheduler.currentTime)
    }

    @Test fun `stale reviews stop during preflight and between writes`() = runTest {
        Client().apply { current = false }.blocked()
        Client().apply { read = { current = false; Page(rows, true) } }.blocked()
        val client = Client()
        client.write = { client.current = false }
        assertTrue(runCatching { client.clear() }.exceptionOrNull() is ChatFailure)
        assertEquals(listOf("start 2", "write 2", "done 2"), client.events)
    }

    @Test fun `cancellation stops even if the transport returns late`() = runTest {
        val client = Client()
        val gate = CompletableDeferred<Unit>()
        client.write = { withContext(NonCancellable) { gate.await() } }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { client.clear() }
        job.cancel()
        gate.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf("write 2"), client.events.filter { it.startsWith("write") })
    }
}
