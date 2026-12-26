package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class PlaygroundTest {
    private val lab = Playground(1, "Lab", "Bash", "https://lab.example.org/run{?code}")
    private val block = Block.Code("Bash", "if x\n    echo 'a&b 🚀'\nfi")

    @Test fun `Mermaid fence completion does not change the custom playground language`() = kotlinx.coroutines.runBlocking {
        val sites = listOf(lab.copy(language = "mermaid"))
        val choice = CodeLanguages.fences("MerM", sites).single()
        assertEquals(Selection("```mermaid\n\n```\n", 11), Selection("```MerM", 7).codeQuery()!!.complete(choice))
        assertEquals(1, CodeLanguages.fences("", sites).count { it.tag == "mermaid" })
        assertEquals("mermaid", CodeLanguages.name(choice.tag))
        assertFalse(CodeLanguages.knownTag(choice.tag))
    }

    @Test fun `fence completion preserves custom language case and deduplicates multiple sites`() = kotlinx.coroutines.runBlocking {
        val custom = lab.copy(language = "queryDSL")
        val choices = listOf(lab, custom, custom.copy(id = 3), lab.copy(language = "quote"))
        assertEquals(listOf(CodeLanguage("queryDSL", "queryDSL")), CodeLanguages.search("QUERYdsl", choices))
        assertEquals(listOf("bash", "queryDSL"), CodeLanguages.search("", choices).take(2).map { it.tag })
        assertFalse(CodeLanguages.search("quote", choices).any { it.tag == "quote" })
    }

    @Test fun `expand exact source with fixed HTTPS authority or reject the entire link`() {
        assertEquals("https://lab.example.org", lab.origin)
        assertEquals("https://lab.example.org/run?code=if%20x%0A%20%20%20%20echo%20%27a%26b%20%F0%9F%9A%80%27%0Afi", lab.url(block))
        assertNull(lab.url(block.copy(language = "Python")))
        assertNull(lab.url(block.copy(text = "λ".repeat(2000))))
        for (invalid in listOf("http://lab.example.org/{code}", "javascript:alert({code})", "https://{code}.example.org/",
            "https://lab.example.org:70000/{code}", "https://user@lab.example.org/{code}", "https://lab.example.org/#no-code",
            "https://lab.example.org/{code:5}", "https://lab.example.org/{?code,other}")) assertNull(invalid, lab.copy(template = invalid).origin)
        val unsafe = lab.copy(template = "https://lab.example.org{+code}")
        assertNull(unsafe.url(block.copy(text = "@elsewhere.example.org")))
    }

    @Test fun `changing an integration or losing the queue invalidates old open actions`() {
        val catalog = Playgrounds()
        catalog.apply(setOf(Change.Playgrounds(listOf(lab))))
        assertNotNull(catalog.url(lab, block))
        val replacement = lab.copy(template = "https://example.org/#{code}")
        catalog.apply(setOf(Change.Playgrounds(listOf(replacement))))
        assertNull(catalog.url(lab, block))
        assertNotNull(catalog.url(replacement, block))
        catalog.apply(setOf(Change.Disconnected))
        assertNull(catalog.url(replacement, block))
        catalog.apply(setOf(Change.Playgrounds(listOf(lab))))
        catalog.apply(setOf(Change.Registered))
        assertTrue(catalog.items.value.isEmpty())
    }
}
