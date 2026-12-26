package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ViewPinsTest {
    private val channel = Channel(10, "design")
    private val thread = Conversation.Thread(channel, "Private layout")
    private val topic = ViewPin(channel.id, thread.topic)
    private val recent = Screen.Home(Tab.Recent).pinScope()
    private val channels = Screen.Home(Tab.Channels).pinScope()

    @Test fun `each list feed conversation and exact search has a stable independent scope`() {
        val renamed = channel.copy(name = "studio", private = true)
        val other = channel.copy(id = 11)
        val me = Person(1, "Alex")
        val sam = Person(2, "Sam")
        val maya = Person(3, "Maya")
        val direct = Conversation.Direct.of(listOf(maya, sam), me)
        val query = Search("private query")
        val scoped = query.copy(scope = thread)
        val shared = Screen.Results(query, sharedAudience = setOf(3, 1, 2))
        val screens = listOf(Screen.Home(Tab.Recent), Screen.Home(Tab.Channels), Screen.Home(Tab.Direct), Screen.Directory,
            Screen.Topics(channel), Screen.Topics(other), Screen.Timeline(channel), Screen.Timeline(other),
            Screen.Timeline(), Screen.Timeline(direct = true), Screen.Results(query, inbox = true),
            Screen.Results(query), Screen.Results(query.copy(text = query.text.uppercase())), Screen.Results(scoped),
            Screen.Results(scoped.copy(scope = thread.copy(channel = other))), Screen.Results(query.copy(scope = direct)),
            shared, Screen.Results(query, sharedAudience = emptySet()), shared.copy(sharedAudience = setOf(1, 2)),
            Screen.Thread(thread), Screen.Thread(thread.copy(topic = "")), Screen.Thread(thread.copy(channel = other)),
            Screen.Thread(direct), Screen.Thread(Conversation.Direct.of(listOf(sam), me)))
        val scopes = screens.map { it.pinScope() }
        assertEquals(screens.size, scopes.distinct().size)
        assertFalse(scopes.any { it.contains("private", ignoreCase = true) })
        assertEquals(Screen.Topics(channel).pinScope(), Screen.Topics(renamed).pinScope())
        assertEquals(Screen.Timeline(channel).pinScope(), Screen.Timeline(renamed).pinScope())
        val updated = thread.copy(channel = renamed, topic = thread.topic.uppercase())
        assertEquals(Screen.Thread(thread).pinScope(), Screen.Thread(updated, 42, true).pinScope())
        assertEquals(Screen.Results(scoped).pinScope(), Screen.Results(scoped.copy(scope = updated)).pinScope())
        assertEquals(shared.pinScope(), shared.copy(sharedAudience = setOf(1, 2, 3)).pinScope())
        val reordered = Conversation.Direct.of(listOf(sam, me, maya.copy(name = "New")), me)
        assertEquals(Screen.Thread(direct).pinScope(), Screen.Thread(reordered, 7).pinScope())
        assertNotEquals(Screen.Results(Search("b:c", thread)).pinScope(),
            Screen.Results(Search("c", thread.copy(topic = "${thread.topic}:b"))).pinScope())
    }

    @Test fun `newest first by view with distinct channel unnamed topic and case folded names`() = runTest {
        val otherCase = topic.copy(topic = thread.topic.uppercase())
        val pins = ViewPins(this, ViewPinStorage(mapOf(recent to listOf(topic, otherCase))) {})
        val before = pins.state.value
        assertEquals(listOf(topic), before.pins(recent))
        assertTrue(before.contains(recent, otherCase))
        assertFalse(before.contains(channels, topic))
        assertFalse(topic.toString().contains(thread.topic))
        val channelPin = ViewPin(channel.id)
        val unnamed = ViewPin(channel.id, "")
        pins.toggle(recent, channelPin)
        pins.toggle(recent, unnamed)
        pins.toggle(channels, topic)
        assertEquals(listOf(unnamed, channelPin, topic), pins.state.value.pins(recent))
        pins.toggle(recent, otherCase)
        assertFalse(pins.state.value.contains(recent, topic))
        pins.toggle(recent, otherCase)
        assertEquals(listOf(otherCase, unnamed, channelPin), pins.state.value.pins(recent))
        assertEquals(listOf(topic), pins.state.value.pins(channels))
        assertEquals(listOf(topic), before.pins(recent))
    }

    @Test fun `rapid edits publish immediately and only one snapshot is written at a time`() = runTest {
        val writes = mutableListOf<Map<String, List<ViewPin>>>()
        var saving = false
        val pins = ViewPins(this, ViewPinStorage(emptyMap()) { snapshot ->
            assertFalse(saving)
            saving = true
            writes.add(snapshot)
            delay(100)
            saving = false
        })
        val next = ViewPin(11)
        pins.toggle(recent, topic)
        runCurrent()
        pins.toggle(channels, next)
        pins.toggle(recent, topic)
        pins.toggle(channels, topic)
        runCurrent()
        assertEquals(listOf(mapOf(recent to listOf(topic))), writes)
        assertTrue(pins.state.value.pins(recent).isEmpty())
        assertEquals(listOf(topic, next), pins.state.value.pins(channels))
        pins.flush()
        assertFalse(saving)
        assertEquals(mapOf(channels to listOf(topic, next)), writes.last())
        assertNull(pins.state.value.problem)
    }

    @Test fun `a failed save rolls back only its own change and preserves later intent`() = runTest {
        var saved = mapOf(recent to listOf(topic))
        var fail = true
        val pins = ViewPins(this, ViewPinStorage(saved) {
            delay(100)
            if (fail) { fail = false; error("disk full") }
            saved = it
        })
        pins.toggle(recent, topic)
        runCurrent()
        assertTrue(pins.state.value.pins(recent).isEmpty())
        pins.toggle(channels, topic)
        pins.flush()
        assertEquals(Problem.Storage, pins.state.value.problem)
        assertEquals(mapOf(recent to listOf(topic), channels to listOf(topic)), saved)
        assertEquals(saved, pins.state.value.views)
        pins.dismissProblem()
        assertNull(pins.state.value.problem)
        fail = true
        val other = ViewPin(99)
        pins.toggle(recent, other)
        pins.toggle(recent, other)
        pins.flush()
        assertEquals(listOf(topic), pins.state.value.pins(recent))
        assertEquals(saved, pins.state.value.views)
    }

    @Test fun `unreadable pins never overwrite existing storage`() = runTest {
        val pins = ViewPins(this, ViewPinStorage(null) { fail() })
        assertEquals(Problem.Storage, pins.state.value.problem)
        pins.dismissProblem()
        pins.toggle(recent, topic)
        assertEquals(Problem.Storage, pins.state.value.problem)
        assertTrue(pins.state.value.pins(recent).isEmpty())
    }
}
