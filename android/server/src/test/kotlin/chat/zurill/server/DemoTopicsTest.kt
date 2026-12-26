package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class DemoTopicsTest {
    private var now = 100L
    private val demo = DemoClient({ javaClass.getResource("/$it")!!.readText() }) { now }
    private val inbox = Conversation.Thread(Channel(20, "design"), "Inbox layout")
    private val reaction = MessageChange.React(Emoji("tada", "1f389"), true)
    private suspend fun settings() = demo.changes().first().filterIsInstance<Change.Visibility>().single().topics

    @Test fun `demo summary uses a local example and respects the privacy switch`() = runBlocking {
        val rules = demo.changes().first().filterIsInstance<Change.Topics>().single().rules
        assertNotNull(rules.summarize)
        assertTrue(demo.summarize(inbox).previewRuns.any { it.bold && it.text == "dark mode" })
        demo.setPreference(Preference.HideAI, Setting.Toggle(true))
        assertTrue(runCatching { demo.summarize(inbox) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `a foreground demo send delivers its exact topic spelling and ID to the live list`() = runBlocking {
        val live = async(start = CoroutineStart.UNDISPATCHED) {
            demo.changes().first { Change.NewMessage in it }
        }
        val target = inbox.copy(topic = "Inbox LAYOUT")
        val attempt = SendAttempt(java.util.UUID.randomUUID(), target.topic, queue = requireNotNull(demo.echoQueue))
        val id = demo.send(target, "Latest", attempt)
        val updates = withTimeout(2000) { live.await() }.filterIsInstance<Change.MessageUpdates>().single()
        val arrival = updates.items.single() as MessageUpdate.New
        assertEquals(attempt.id.toString(), arrival.localId)
        assertEquals(target, arrival.message.conversation)
        assertEquals(id, arrival.message.id)
        assertEquals(Topic(target.topic, id), demo.topics(inbox.channel).first())
        assertNull(demo.echoQueue)
    }

    @Test fun `demo edits and topic deletion deliver the same revision types as the queue`() = runBlocking {
        val target = inbox.copy(topic = "Review")
        val id = demo.send(target, "before")
        suspend fun revision(write: suspend () -> Unit): MessageUpdate {
            val live = async(start = CoroutineStart.UNDISPATCHED) {
                demo.changes().first { changes -> changes.any { it is Change.MessageUpdates } }
            }
            write()
            return withTimeout(2000) { live.await() }.filterIsInstance<Change.MessageUpdates>().single().items.single()
        }
        val edit = revision { demo.change(id, MessageChange.Edit("before", "after")) } as MessageUpdate.Edit
        assertEquals(id, edit.id)
        assertEquals(demo.messages(Feed.Chat(target)).messages.single().html, edit.html)
        val next = demo.send(target, "second")
        assertEquals(MessageUpdate.Delete(setOf(id, next)), revision { demo.deleteTopic(target) })
    }

    @Test fun `starting a topic requires no prior history or explicit setting and takes priority over unmuting`() = runBlocking {
        val design = demo.subscriptions().single { it.channel == inbox.channel }
        demo.updateOptions(design, design.options.copy(muted = true))
        demo.setPreference(Preference.AutoFollow, Setting.Policy.Start)
        val new = inbox.copy(topic = "Review")
        val muted = inbox.copy(topic = "Reserved")
        demo.visibility(muted, TopicVisibility.Muted)
        demo.send(muted, "first")
        demo.send(inbox.copy(topic = "INBOX layout"), "reply")
        demo.send(new, "first")
        now++
        demo.send(new, "second")
        demo.change(113, reaction)
        val entries = settings().associateBy { it.key }
        assertEquals(TopicVisibility.Unmuted, entries[muted.key]?.visibility)
        assertEquals(TopicVisibility.Unmuted, entries[inbox.key]?.visibility)
        assertEquals(new.setting(TopicVisibility.Followed, 100), entries[new.key])
    }

    @Test fun `participation emits live changes for new reactions and valid poll votes only`() = runBlocking {
        demo.setPreference(Preference.AutoFollow, Setting.Policy.Never)
        val poll = demo.send(inbox, "/poll Lunch\nNow\nLater")
        demo.change(113, reaction)
        demo.setPreference(Preference.AutoFollow, Setting.Policy.Participate)
        demo.change(113, reaction)
        demo.change(113, reaction.copy(add = false))
        assertTrue(runCatching { demo.change(poll, MessageChange.Interact(WidgetAction.Vote("missing", true))) }.isFailure)
        assertTrue(settings().isEmpty())
        val live = async(start = CoroutineStart.UNDISPATCHED) {
            demo.changes().first { batch -> Change.Registered !in batch && batch.any { it is Change.Visibility } }
        }
        demo.change(113, reaction)
        val followed = listOf(inbox.setting(TopicVisibility.Followed, now))
        assertEquals(setOf(Change.Visibility(followed)), withTimeout(2000) { live.await() })
        demo.visibility(inbox, TopicVisibility.Default)
        demo.change(poll, MessageChange.Interact(WidgetAction.Vote("canned,0", true)))
        assertEquals(followed, settings())
        demo.visibility(inbox, TopicVisibility.Default)
        demo.subscribe(inbox.channel, false, null)
        demo.change(111, reaction)
        assertTrue(settings().isEmpty())
    }

    @Test fun `only active personal mentions follow and explicit mutes win`() = runBlocking {
        demo.setPreference(Preference.AutoFollow, Setting.Policy.Never)
        val mention = demo.me.mention().markdown()
        demo.send(inbox, "@*Mobile* @**topic** @**all** ${demo.me.mention().markdown(true)} `$mention` \\$mention\n> $mention")
        demo.send(Conversation.Direct.of(listOf(demo.me), demo.me), mention)
        assertTrue(settings().isEmpty())
        demo.visibility(inbox, TopicVisibility.Muted)
        demo.send(inbox, mention)
        assertEquals(TopicVisibility.Muted, settings().single().visibility)
        demo.visibility(inbox, TopicVisibility.Default)
        demo.setPreference(Preference.FollowMentions, Setting.Toggle(false))
        demo.send(inbox, mention)
        assertTrue(settings().isEmpty())
        demo.setPreference(Preference.FollowMentions, Setting.Toggle(true))
        demo.send(inbox, mention)
        assertEquals(TopicVisibility.Followed, settings().single().visibility)
    }

    @Test fun `scheduled messages follow at delivery using the current policy`() = runBlocking {
        demo.schedule(Delivery(DeliveryTarget.Message(inbox), "later", 101))
        assertTrue(settings().isEmpty())
        demo.setPreference(Preference.AutoFollow, Setting.Policy.Never)
        now++
        demo.messages(Feed.Chat(inbox))
        assertTrue(settings().isEmpty())
        demo.schedule(Delivery(DeliveryTarget.Message(inbox), "next", 102))
        demo.setPreference(Preference.AutoFollow, Setting.Policy.Send)
        now++
        demo.messages(Feed.Chat(inbox))
        assertEquals(listOf(inbox.setting(TopicVisibility.Followed, now)), settings())
    }
}
