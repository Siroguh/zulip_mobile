package chat.zurill.android.workspace

import org.junit.Assert.*
import org.junit.Test

class LegalReaderTest {
    @Test fun `four localized documents and both downloadable source archives have stable names`() {
        assertEquals(listOf("terms.txt", "privacy.txt", "services.txt", "sources.txt"), LegalSection.entries.mapNotNull { it.file })
        assertNull(LegalSection.Licenses.file)
        assertEquals(listOf("LazySodium-5.2.0.zip", "PublicSuffixList-5.5.1.zip"), legalSources)
    }

    @Test fun `only the Zurill license comes before the alphabetical notices`() {
        val names = listOf("Zurill-extra.txt", "Components.txt", "Zurill.txt", "alpha.txt")
        val index = licenseIndex(names, "Componentes")
        assertEquals(listOf("Zurill.txt", "alpha.txt", "Components.txt", "Zurill-extra.txt"), index)
        assertEquals("Zurill", licenseLabel(index.first(), "Componentes"))
    }

    @Test fun `index sorts by displayed name and opens the original filenames including additions`() {
        val names = listOf("new_library.txt", "Components.txt", "A-Z.txt", "a.txt", "LICENSE", "ignore.zip", "beta.txt")
        val index = licenseIndex(names, "Componentes")
        assertEquals(listOf("a.txt", "A-Z.txt", "beta.txt", "Components.txt", "new_library.txt"), index)
        assertEquals(listOf("a", "A Z", "beta", "Componentes", "new library"), index.map { licenseLabel(it, "Componentes") })
        val additions = List(80) { "Library-$it.txt" }
        assertEquals(additions.toSet(), licenseIndex(additions.reversed(), "Components").toSet())
    }

    @Test fun `large licenses stay selectable in bounded blocks with lossless copy across boundaries`() {
        val text = "Título\n\n" + "a".repeat(1023) + "📄" + "b".repeat(256 * 1024) + "\n" +
            "  reserved\r\n".repeat(150) + "\n\nFin  \n"
        val blocks = legalBlocks(text)
        assertEquals("Título\n\n", blocks.first())
        assertTrue(blocks.all { it.length in 1..1024 && it.count { c -> c == '\n' } <= 32 })
        assertTrue(blocks.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
        assertEquals(text, blocks.joinToString(""))
    }
}
