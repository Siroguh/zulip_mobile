package chat.zurill.android.workspace

import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test

class ViewPinUiTest {
    private val channel = Channel(7, "design", private = true)
    private val joined = mapOf(channel.id to Subscription(channel))

    @Test fun `channel shortcuts respect the landing preference and unnamed topics open the exact conversation`() {
        assertEquals(Action.SelectChannel(channel), ViewPin(7).destination(joined))
        assertEquals(Action.Open(Conversation.Thread(channel, "")), ViewPin(7, "").destination(joined))
    }

    @Test fun `a renamed channel uses the current subscription and keeps the original topic spelling`() {
        val renamed = channel.copy(name = "research")
        val pin = ViewPin(7, "Q2: User study")
        assertEquals(Action.Open(Conversation.Thread(renamed, "Q2: User study")), pin.destination(mapOf(7L to Subscription(renamed))))
    }

    @Test fun `unverified and mismatched subscriptions provide neither a label source nor navigation`() {
        val wrong = mapOf(7L to Subscription(channel.copy(id = 8)))
        for (pin in listOf(ViewPin(7), ViewPin(7, "Private discussion"))) {
            for (subscriptions in listOf<Map<Long, Subscription>?>(null, emptyMap(), wrong)) {
                assertNull(pin.channelIn(subscriptions))
                assertNull(pin.destination(subscriptions))
            }
        }
    }

    @Test fun `a DM hides stale pins and restores labels and navigation with the fresh subscription`() {
        val dm = Conversation.Direct.of(listOf(Person(2, "Sam")), Person(1, "Alex"))
        val state = Workspace(Screen.Thread(dm), subscriptions = joined, mutesLoaded = true)
        val pin = ViewPin(channel.id)
        assertEquals(Action.SelectChannel(channel), pin.destination(state.pinSubscriptions(false)))
        val stale = state.copy(subscriptionsStale = true)
        assertNull(pin.channelIn(stale.pinSubscriptions(false)))
        assertNull(pin.destination(stale.pinSubscriptions(false)))
        val renamed = channel.copy(name = "studio")
        val fresh = stale.copy(subscriptionsStale = false, subscriptions = mapOf(channel.id to Subscription(renamed)))
        assertEquals(renamed, pin.channelIn(fresh.pinSubscriptions(false)))
        assertEquals(Action.SelectChannel(renamed), pin.destination(fresh.pinSubscriptions(false)))
    }

    @Test fun `hide shortcuts before registration and after disconnect or loss of access`() {
        val state = Workspace(subscriptions = joined, mutesLoaded = true)
        assertEquals(joined, state.pinSubscriptions(false))
        assertNull(state.copy(mutesLoaded = false).pinSubscriptions(false))
        assertNull(state.pinSubscriptions(true))
        assertNull(state.copy(problem = Problem.Forbidden).pinSubscriptions(false))
        assertNull(state.copy(problem = Problem.Unsubscribed).pinSubscriptions(false))
    }
}
