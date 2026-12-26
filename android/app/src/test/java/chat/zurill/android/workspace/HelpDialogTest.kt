package chat.zurill.android.workspace

import org.junit.Assert.*
import org.junit.Test

class HelpDialogTest {
    @Test fun `each web action opens just its public Zulip page`() {
        val pages = mapOf(
            HelpOption.Center to "https://zulip.com/help/",
            HelpOption.Support to "https://zulip.com/help/contact-support",
            HelpOption.Integrations to "https://zulip.com/integrations/",
            HelpOption.RequestIntegration to "https://zulip.com/help/request-an-integration",
            HelpOption.Feedback to "https://zulip.com/help/contact-support#product-feedback",
        )
        assertEquals(HelpOption.entries.toSet(), pages.keys + HelpOption.Email)
        for ((option, expected) in pages) {
            val opened = mutableListOf<String>()
            assertTrue(option.open({ opened.add(it) }, { fail("Unexpected email") }))
            assertEquals(listOf(expected), opened)
        }
    }

    @Test fun `private feedback only addresses a blank email`() {
        val drafts = mutableListOf<String>()
        assertTrue(HelpOption.Email.open({ fail("Unexpected browser") }, { drafts.add(it) }))
        assertEquals(listOf("mailto:feedback@zulip.com"), drafts)
    }

    @Test fun `unavailable handlers report failure without retrying or switching apps`() {
        var attempts = 0
        assertFalse(HelpOption.Support.open({ attempts++; error("No browser") }, { fail("Unexpected email") }))
        assertFalse(HelpOption.Email.open({ fail("Unexpected browser") }, { attempts++; throw SecurityException() }))
        assertEquals(2, attempts)
    }
}
