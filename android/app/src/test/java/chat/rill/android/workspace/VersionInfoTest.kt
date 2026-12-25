package chat.rill.android.workspace

import chat.rill.android.R
import org.junit.Assert.*
import org.junit.Test

class VersionInfoTest {
    @Test fun `the installed release comes first and only later notes are marked as planned`() {
        val before = rillReleases("0.1.7")
        assertEquals("0.1.7", before.first().version)
        assertEquals(R.string.rill_installed, before.first().heading)
        assertTrue(R.string.release_017_sign_in in before.first().changes)
        val planned = before.single { it.version == "0.1.8" }
        assertEquals(R.string.rill_planned, planned.heading)
        assertTrue(R.string.release_018_bots in planned.changes)

        val after = rillReleases("0.1.8")
        assertEquals(planned.copy(heading = R.string.rill_installed), after.first())
        assertEquals(before.first().copy(heading = R.string.rill_version), after.single { it.version == "0.1.7" })
        val latest = rillReleases("0.1.14")
        assertEquals(listOf("0.1.14", "0.1.13", "0.1.12", "0.1.11", "0.1.10", "0.1.9", "0.1.8", "0.1.7"), latest.map { it.version })
        assertEquals(listOf(R.string.release_0114_delete, R.string.release_0114_media), latest.first().changes)
        assertEquals(listOf(R.string.release_0113_video, R.string.release_0113_svg, R.string.release_0113_limits),
            latest[1].changes)
        assertEquals(listOf(R.string.release_0112_attachments, R.string.release_0112_files), latest[2].changes)
        assertEquals(listOf(R.string.release_0111_lists, R.string.release_0111_reviews,
            R.string.release_0111_writer, R.string.release_0111_offline), latest[3].changes)
        assertTrue(R.string.release_0110_math in latest[4].changes)
        assertEquals(R.string.rill_installed, latest.first().heading)
        assertTrue(latest.drop(1).all { it.heading == R.string.rill_version })
    }

    @Test fun `a missing or unlisted package version never picks a different release as installed`() {
        for (version in listOf(null, "", "0.1.8-preview", "0.1.80")) {
            val notes = rillReleases(version)
            assertTrue(notes.isNotEmpty())
            assertTrue(notes.all { it.heading == R.string.rill_version && it.changes.isNotEmpty() })
        }
    }
}
