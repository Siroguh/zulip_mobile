package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GifPickerTest {
    private val first = GifItem("Wave", "https://media.tenor.com/a/tiny.gif", "https://media.tenor.com/a/wave.gif")
    private val second = first.copy(title = "Hi", link = "https://media.tenor.com/b/hi.gif")
    private val target = SnippetTarget(7, null, Selection("👋 next", 2))

    private class Source(val fetch: suspend (String, String?) -> GifPage) : GifSource {
        override val provider = GifProvider.Tenor
        override suspend fun search(query: String, language: String, cursor: String?) = fetch(query, cursor)
        override suspend fun preview(item: GifItem) = error("Unexpected preview")
    }

    @Test fun `search waits for explicit submit and stale results cannot change another draft`() = runTest {
        val requests = mutableListOf<Pair<String, String?>>()
        val source = Source { query, cursor ->
            requests.add(query to cursor)
            if (query == "slow") awaitCancellation()
            if (cursor == null) GifPage(listOf(first), "two") else GifPage(listOf(first, second), "two")
        }
        var allowed = true
        val picker = GifPicker(this) { allowed }
        picker.apply(setOf(Change.Registered, Change.Gifs(source)))
        picker.open(target, "en")
        picker.query("slow"); advanceUntilIdle()
        assertTrue(requests.isEmpty())
        picker.search(); runCurrent()
        picker.query(" hi "); picker.search(); picker.search(); advanceUntilIdle()
        picker.search(more = true); advanceUntilIdle()
        assertEquals(listOf("slow" to null, "hi" to null, "hi" to "two"), requests)
        assertEquals(listOf(first, second), picker.panel.value!!.items)
        assertNull(picker.panel.value!!.next)
        assertNull(picker.choose(first.copy(), target))
        assertNull(picker.choose(first, target.copy(visit = 8)))
        allowed = false
        assertNull(picker.choose(first, target))
        allowed = true
        val inserted = picker.choose(second, target)!!
        assertEquals(Selection("👋\n[](${second.link})\n next", 4), inserted)
        assertNull(picker.panel.value)
        val html = localMarkdown(inserted.text)
        assertTrue(html.contains("data-original-src=\"${second.link}\""))
        assertTrue(html.contains("alt=\"Tenor GIF\""))
        assertTrue(localMarkdown("[Hello](${first.link})").contains("alt=\"Hello\""))
    }

    @Test fun `failed pagination keeps previous choices and policy changes revoke the open picker`() = runTest {
        val source = Source { _, cursor ->
            if (cursor != null) throw ChatFailure(Problem.RateLimit)
            GifPage(listOf(first), "two")
        }
        val picker = GifPicker(this) { true }
        picker.apply(setOf(Change.Registered, Change.Gifs(source)))
        picker.open(target, "en"); picker.search(); advanceUntilIdle()
        picker.search(true); advanceUntilIdle()
        assertEquals(Problem.RateLimit, picker.panel.value?.problem)
        assertEquals("two", picker.panel.value?.next)
        assertEquals(listOf(first), picker.panel.value?.items)
        picker.apply(setOf(Change.GifSettings, Change.Gifs(null)))
        assertNull(picker.choose(first, target))
        assertNull(picker.available.value)
        picker.apply(setOf(Change.Registered, Change.Gifs(source)))
        picker.open(target, "en"); picker.apply(setOf(Change.Disconnected))
        assertNull(picker.available.value)
        assertNull(picker.panel.value)
    }

    @Test fun `only known provider GIF URLs are eligible for insertion and on demand playback`() {
        assertEquals(GifProvider.Tenor, gifProvider(first.link))
        assertEquals(GifProvider.Klipy, gifProvider("https://static.klipy.com/ii/example/a.gif"))
        assertEquals(GifProvider.Giphy, gifProvider("https://media4.giphy.com/media/x/200.gif?cid=abc&rid=200.gif"))
        for (invalid in listOf("http://media.tenor.com/a.gif", "https://media.tenor.com.example.org/a.gif",
            "https://user@media.tenor.com/a.gif", "https://media.tenor.com:8443/a.gif", "https://api.giphy.com/a.gif",
            "https://media.tenor.com/../a.gif", "https://media.tenor.com/%2e%2e/a.gif", "https://media.tenor.com/a.gif#fragment",
            "https://media.tenor.com/a.gif)[](", "https://media.tenor.com/%5ca.gif", "https://media.tenor.com/%00a.gif",
            "https://media.tenor.com/a.gif?q=)@**all**", "https://media.tenor.com/a.svg")) assertNull(invalid, gifProvider(invalid))
    }

    @Test fun `Zulip image proxy links bind the original without bypassing a proxy or a suppressed preview`() {
        val path = "/external_content/" + "a".repeat(40) + "/" + first.link.encodeToByteArray().toHexString()
        fun image(src: String) = LinkedGif.from(InlineImage(first.link, src, null), "chat.example.org")
        assertTrue(image(path)!!.proxied)
        assertEquals(path, image("https://chat.example.org$path")!!.path)
        assertFalse(image(first.link)!!.proxied)
        for (src in listOf("", path + "00", second.link, "https://other.example.org$path", "/user_uploads/1/a.gif")) assertNull(image(src))
    }
}
