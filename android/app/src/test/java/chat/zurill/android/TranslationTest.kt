package chat.zurill.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class TranslationTest {
    private val res = File("src/main/res")
    private val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    private val argument = Regex("""%(?:\d+\$)?(?:\.\d+)?[dsf%]|%\(username\)s|\{(?:code|id)\}""")

    private fun catalog(folder: String) = buildMap {
        for (file in res.resolve(folder).listFiles().orEmpty().filter { it.extension == "xml" }) {
            val nodes = parser.parse(file).documentElement.childNodes
            for (i in 0 until nodes.length) {
                val node = nodes.item(i) as? Element ?: continue
                val name = node.getAttribute("name")
                if (node.getAttribute("translatable") == "false") continue
                fun entry(key: String, value: String) {
                    assertTrue("$folder/$key is empty", value.isNotBlank())
                    assertNull("Duplicate $folder/$key", put(key, argument.findAll(value).map { it.value }.sorted().toList()))
                }
                when (node.tagName) {
                    "string" -> entry(name, node.textContent)
                    "plurals" -> {
                        val items = node.getElementsByTagName("item")
                        for (j in 0 until items.length) {
                            val item = items.item(j) as Element
                            entry("$name/${item.getAttribute("quantity")}", item.textContent)
                        }
                    }
                }
            }
        }
    }

    @Test fun `Spanish covers every string and plural and preserves formatting arguments`() {
        val source = catalog("values").toMutableMap()
        // Spanish also has a separate plural category for exact multiples of a million.
        for (key in source.keys.filter { it.endsWith("/other") }) {
            source[key.removeSuffix("other") + "many"] = source.getValue(key)
        }
        val spanish = catalog("values-es")
        assertTrue(source.isNotEmpty())
        assertEquals(emptySet<String>(), source.keys - spanish.keys)
        assertEquals(emptySet<String>(), spanish.keys - source.keys)
        for ((key, arguments) in source) assertEquals(key, arguments, spanish[key])
    }
}
