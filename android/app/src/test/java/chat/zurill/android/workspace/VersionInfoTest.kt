package chat.zurill.android.workspace

import chat.zurill.android.R
import org.junit.Assert.*
import org.junit.Test

class VersionInfoTest {
    @Test fun `the installed release comes first and only later notes are marked as planned`() {
        val before = zurillReleases("0.1.7")
        assertEquals("0.1.7", before.first().version)
        assertEquals(R.string.zurill_installed, before.first().heading)
        assertTrue(R.string.release_017_sign_in in before.first().changes)
        val planned = before.single { it.version == "0.1.8" }
        assertEquals(R.string.zurill_planned, planned.heading)
        assertTrue(R.string.release_018_bots in planned.changes)

        val after = zurillReleases("0.1.8")
        assertEquals(planned.copy(heading = R.string.zurill_installed), after.first())
        assertEquals(before.first().copy(heading = R.string.zurill_version), after.single { it.version == "0.1.7" })
        val previous = zurillReleases("0.1.21")
        val latest = zurillReleases("0.1.22")
        assertEquals((22 downTo 7).map { "0.1.$it" }, latest.map { it.version })
        assertEquals(latest.first().copy(heading = R.string.zurill_planned), previous[1])
        assertEquals(latest[1].copy(heading = R.string.zurill_installed), previous.first())
        val changes = latest.associate { it.version to it.changes }
        assertEquals(listOf(R.string.release_0122_license, R.string.release_0122_companies,
            R.string.release_0122_sharing, R.string.release_0122_writer), latest.first().changes)
        assertEquals(listOf(R.string.release_0121_alerts, R.string.release_0121_channels), changes["0.1.21"])
        assertEquals(listOf(R.string.release_0120_reconnect, R.string.release_0120_checks, R.string.release_0120_retry,
            R.string.release_0120_view_pins), changes["0.1.20"])
        assertEquals(listOf(R.string.release_0119_direct, R.string.release_0119_stop, R.string.release_0119_battery), changes["0.1.19"])
        assertEquals(listOf(R.string.release_0118_zurill, R.string.release_0118_legal, R.string.release_0118_services), changes["0.1.18"])
        assertEquals(listOf(R.string.release_0117_diagrams, R.string.release_0117_tables), changes["0.1.17"])
        assertEquals(listOf(R.string.release_0116_clear), changes["0.1.16"])
        assertEquals(listOf(R.string.release_0115_lock_screen), changes["0.1.15"])
        assertEquals(listOf(R.string.release_0114_delete, R.string.release_0114_media), changes["0.1.14"])
        assertEquals(listOf(R.string.release_0113_video, R.string.release_0113_svg, R.string.release_0113_limits),
            changes["0.1.13"])
        assertEquals(listOf(R.string.release_0112_attachments, R.string.release_0112_files), changes["0.1.12"])
        assertEquals(listOf(R.string.release_0111_lists, R.string.release_0111_reviews,
            R.string.release_0111_writer, R.string.release_0111_offline), changes["0.1.11"])
        assertTrue(R.string.release_0110_math in changes.getValue("0.1.10"))
        assertEquals(R.string.zurill_installed, latest.first().heading)
        assertTrue(latest.drop(1).all { it.heading == R.string.zurill_version })
    }

    @Test fun `a missing or unlisted package version never picks a different release as installed`() {
        for (version in listOf(null, "", "0.1.8-preview", "0.1.80")) {
            val notes = zurillReleases(version)
            assertTrue(notes.isNotEmpty())
            assertTrue(notes.all { it.heading == R.string.zurill_version && it.changes.isNotEmpty() })
        }
    }
}
