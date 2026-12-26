package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class ProfileFieldLinksTest {
    private val token = "%(username)s"
    private val links = ProfileFieldLinks(mapOf(
        "github" to "https://github.com/$token",
        "mastodon" to token,
        "medium" to "https://$token.medium.com",
    ), setOf(9L))
    private val site = ProfileField(1, "Portfolio", FieldKind.Link, "https://example.org/a?b=c#work")
    private val external = ProfileField(2, "Directory", FieldKind.External, "ana+ux", pattern = "https://example.org/?q=$token")

    @Test fun `account patterns encode a single component or accept a verified complete URL or DNS label`() {
        assertEquals(ProfileWebsite(site.value, "https://example.org"), links.website(1, site))
        assertEquals("https://example.org/?q=ana%2Bux", links.website(1, external)?.url)
        assertEquals("https://github.com/%C3%A9%2F%3Fa%3D%26%23%25",
            links.website(1, external.copy(provider = "github", value = "é/?a=&#%"))?.url)
        assertEquals(site.value, links.website(1, external.copy(provider = "mastodon", value = site.value))?.url)
        assertEquals("https://ana-2.medium.com", links.website(1, external.copy(provider = "medium", value = "ana-2"))?.url)
        for (invalid in listOf("a.b", "a@b", "a/", "a?", "a#", "-a", "a-", "a".repeat(64)))
            assertNull(links.website(1, external.copy(provider = "medium", value = invalid)))
    }

    @Test fun `missing ambiguous and unsafe destinations have no action`() {
        for (url in listOf("javascript:alert(1)", "intent://site", "file:///x", "http://example.org", "//example.org",
            "https://alice:pass@example.org/", "https://@example.org", "https://example.org:0", "https://example.org:65536",
            "https://example.org:", "https://example.org\\@another.org", "https://example.org/%zz", "https://example.org/\u202eabc")) {
            assertNull(links.website(1, site.copy(value = url)))
            assertNull(links.website(1, external.copy(provider = "mastodon", value = url)))
        }
        for (pattern in listOf("", site.value, "https://example.org/$token/$token", "https://example.org/$token/%(other)s",
            "https://$token/", "https://evil@$token.example.org/", "https://example.org:$token/", "file:///$token"))
            assertNull(links.website(1, external.copy(pattern = pattern)))
        assertNull(links.website(1, external.copy(provider = "missing")))
        assertNull(links.website(1, external.copy(value = "..")))
        assertNull(links.website(1, external.copy(value = "x".repeat(8192))))
        assertNull(links.website(1, site.copy(kind = FieldKind.ShortText)))
        assertNull(links.website(9, site))
    }
}
