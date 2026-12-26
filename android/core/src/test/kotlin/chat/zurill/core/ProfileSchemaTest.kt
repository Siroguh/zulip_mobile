package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class ProfileSchemaTest {
    private val team = CustomField(8, FieldSpec(FieldKind.Choice, "Team", choices = listOf(FieldChoice("a", "Design"), FieldChoice("b", "Sales"))))
    private val github = CustomField(4, FieldSpec(FieldKind.External, "GitHub", provider = "github", summary = true))
    private val schema = ProfileSchema(listOf(team, github), mapOf("github" to ExternalProvider("GitHub", "")), 530, UserRole.Owner)

    @Test fun `reordering and renaming keep dropdown identities and deletion only affects removed keys`() {
        val rename = FieldChange.Write(team, team.spec.copy(choices = listOf(FieldChoice("b", "Business"), FieldChoice("a", "Design"))))
        assertTrue(schema.allows(rename))
        assertTrue(rename.removed.isEmpty())
        assertEquals(listOf(FieldChoice("a", "Design")), rename.copy(spec = team.spec.copy(choices = listOf(FieldChoice("b", "Design")))).removed)
        for (invalid in listOf(emptyList(), listOf(FieldChoice("a", "")), listOf(FieldChoice("a", "One"), FieldChoice("b", "One")),
            listOf(FieldChoice("a", "One"), FieldChoice("a", "Two")))) {
            assertEquals(FieldIssue.Choices, schema.issue(team, team.spec.copy(choices = invalid)))
        }
        for (order in listOf(listOf(8L), listOf(4L, 4L), listOf(8L, 4L), listOf(4L, 3L))) assertFalse(schema.allows(FieldChange.Reorder(order)))
        assertTrue(schema.allows(FieldChange.Reorder(listOf(4, 8))))
    }

    @Test fun `profile schema enforces version limits and protects built in accounts`() {
        assertFalse(schema.allows(FieldChange.Write(github, github.spec.copy(name = "Other"))))
        assertTrue(schema.allows(FieldChange.Write(github, github.spec.copy(editable = false))))
        assertFalse(schema.allows(FieldChange.Write(team, FieldSpec(FieldKind.Link, "Team"))))
        assertTrue(schema.availableProviders.isEmpty())
        val pattern = "https://example.org/%(username)s"
        val contact = FieldSpec(FieldKind.External, "Contact", pattern = pattern)
        assertNull(schema.issue(null, contact))
        assertEquals(FieldIssue.Pattern, schema.issue(null, contact.copy(pattern = pattern + pattern)))
        assertEquals(FieldIssue.Pattern, schema.issue(null, contact.copy(pattern = "missing")))
        assertEquals(FieldIssue.Duplicate, schema.issue(null, contact.copy(name = "Team")))
        val both = schema.copy(fields = schema.fields + CustomField(5, FieldSpec(FieldKind.Date, "Start", summary = true)))
        assertEquals(FieldIssue.Summary, both.issue(team, team.spec.copy(summary = true)))
        assertFalse(schema.supportsSummary(FieldKind.People))
        assertFalse(schema.copy(level = 475).supportsSummary(FieldKind.Paragraph))
        assertTrue(schema.copy(level = 476).supportsSummary(FieldKind.Paragraph))
        assertFalse(schema.copy(level = 454).supportsMatching(FieldKind.ShortText))
        assertFalse(schema.supportsMatching(FieldKind.Choice))
        assertFalse(FieldKind.Pronouns in schema.copy(level = 150).kinds)
        assertNull(schema.issue(null, contact.copy(name = "🌊".repeat(40))))
        assertEquals(FieldIssue.Name, schema.issue(null, contact.copy(name = "🌊".repeat(41))))
        assertEquals(FieldIssue.Hint, schema.issue(null, contact.copy(hint = "a".repeat(81))))
    }
}
