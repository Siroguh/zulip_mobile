package chat.zurill.server

import org.junit.Assert.*
import org.junit.Test

class AccountPageTest {
    private val origin = "https://team.example.org:8443"
    private val key = "abcdefghijklmnopqrstuvwx"

    @Test fun `only invitation and signup confirmation paths can carry tokens to a browser`() {
        for (path in listOf("/join/$key/", "/accounts/do_confirm/$key")) {
            val invitation = requireNotNull(AccountPage.invitation(" $origin$path "))
            assertEquals(origin, invitation.origin)
            assertEquals(origin + path, invitation.launchUrl())
            assertFalse(invitation.toString().contains(key))
            assertNull(AccountPage.join(origin + path))
            for (host in listOf("http://team.example.org", "//team.example.org", "https://fake@team.example.org",
                "https://team.example.org:65536", "https://team.example.org\\elsewhere", "https://team.example.org/../other",
                "https://team.example.org%2F", "https://te\nam.example.org")) assertNull(AccountPage.invitation(host + path))
            for (suffix in listOf("?next=elsewhere", "#fragment", "extra", "/../", "%2F"))
                assertNull(AccountPage.invitation(origin + path + suffix))
        }
        assertNull(AccountPage.invitation("$origin/accounts/confirm_new_email/$key"))
        assertNull(AccountPage.invitation("$origin/join/../join/$key/"))
        assertNull(AccountPage.invitation("$origin/join//"))
    }

    @Test fun `public browser destinations use only an explicit HTTPS server root`() {
        assertEquals("https://zulip.com/accounts/find/", AccountPage.find(AccountPage.cloud)?.launchUrl())
        assertEquals("$origin/new/", AccountPage.create("team.example.org:8443/")?.launchUrl())
        assertEquals("$origin/register/", AccountPage.join(origin)?.launchUrl())
        for (input in listOf("", "http://team.example.org", "team.example.org:", "team.example.org/path/..", "$origin?next=host", "$origin#part",
            "https://user@team.example.org", "https:///team.example.org", "https://team.example.org\\login")) {
            assertNull(AccountPage.create(input))
            assertNull(AccountPage.find(input))
            assertNull(AccountPage.join(input))
        }
    }
}
