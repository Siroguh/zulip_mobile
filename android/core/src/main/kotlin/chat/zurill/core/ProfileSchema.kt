package chat.zurill.core

data class ExternalProvider(val name: String, val hint: String)
data class FieldChoice(val key: String, val text: String)

data class FieldSpec(
    val kind: FieldKind, val name: String = "", val hint: String = "",
    val required: Boolean = false, val editable: Boolean = true, val summary: Boolean = false, val matching: Boolean = false,
    val choices: List<FieldChoice> = emptyList(), val provider: String? = null, val pattern: String = "",
) {
    fun normalized() = copy(name = name.trim(), pattern = pattern.trim(), choices = choices.map { it.copy(text = it.text.trim()) })
}

data class CustomField(val id: Long, val spec: FieldSpec)

enum class FieldIssue { Name, Duplicate, Hint, Choices, Pattern, Summary, Unsupported }

sealed interface FieldChange {
    data class Write(val original: CustomField?, val spec: FieldSpec) : FieldChange {
        val removed get() = original?.spec?.choices.orEmpty().filter { old -> spec.choices.none { it.key == old.key } }
    }
    data class Delete(val field: CustomField) : FieldChange
    data class Reorder(val ids: List<Long>) : FieldChange
}

data class ProfileSchema(val fields: List<CustomField>, val providers: Map<String, ExternalProvider>, val level: Int, val role: UserRole) {
    val kinds get() = FieldKind.entries.filter { it != FieldKind.Unknown && (it != FieldKind.Pronouns || level >= 151) }
    val availableProviders get() = providers.filterKeys { key -> fields.none { it.spec.provider == key } }
    fun supportsSummary(kind: FieldKind) = level >= 146 && kind != FieldKind.People && (kind != FieldKind.Paragraph || level >= 476)
    fun supportsMatching(kind: FieldKind) = level >= 455 && (kind == FieldKind.ShortText || kind == FieldKind.External)

    fun issue(original: CustomField?, spec: FieldSpec): FieldIssue? = with(spec) {
        val others = fields.filter { it.id != original?.id }
        val before = original?.spec
        if (kind !in kinds || before != null && (before.kind != kind || before.provider != provider) ||
            required && level < 244 || !editable && level < 296 || matching && !supportsMatching(kind) ||
            summary && !supportsSummary(kind)) return FieldIssue.Unsupported
        if (name.isBlank() || name.codePointCount(0, name.length) > 40) return FieldIssue.Name
        if (others.any { it.spec.name == name }) return FieldIssue.Duplicate
        if (hint.codePointCount(0, hint.length) > 80) return FieldIssue.Hint
        if (summary && others.count { it.spec.summary } >= 2) return FieldIssue.Summary
        if (kind == FieldKind.Choice) {
            if (choices.isEmpty() || choices.any { it.key.isBlank() || it.text.isBlank() } ||
                choices.distinctBy { it.text }.size != choices.size || choices.distinctBy { it.key }.size != choices.size)
                return FieldIssue.Choices
        } else if (choices.isNotEmpty()) return FieldIssue.Unsupported
        if (kind != FieldKind.External && (provider != null || pattern.isNotEmpty())) return FieldIssue.Unsupported
        if (provider != null) {
            val fixed = if (before == null) availableProviders[provider] else ExternalProvider(before.name, before.hint)
            if (fixed != ExternalProvider(name, hint) || pattern.isNotEmpty()) return FieldIssue.Unsupported
        } else if (pattern.isNotEmpty() && pattern.split("%(username)s").size != 2) return FieldIssue.Pattern
        null
    }

    fun allows(change: FieldChange): Boolean {
        if (role != UserRole.Owner && role != UserRole.Administrator) return false
        return when (change) {
            is FieldChange.Write -> (change.original == null || change.original in fields) && change.spec != change.original?.spec &&
                change.spec == change.spec.normalized() && issue(change.original, change.spec) == null
            is FieldChange.Delete -> change.field in fields && change.field.spec.kind != FieldKind.Unknown
            is FieldChange.Reorder -> fields.map { it.id }.let { ids ->
                change.ids != ids && change.ids.size == ids.size && change.ids.toSet() == ids.toSet()
            }
        }
    }

    internal fun applied(change: FieldChange, before: ProfileSchema, created: Long?): Boolean = when (change) {
        is FieldChange.Write -> if (change.original != null) CustomField(change.original.id, change.spec) in fields
            else fields.singleOrNull { it.spec == change.spec && before.fields.none { old -> old.id == it.id } }
                ?.let { created == null || created == it.id } == true
        is FieldChange.Delete -> fields.none { it.id == change.field.id }
        is FieldChange.Reorder -> fields.map { it.id } == change.ids
    }
}
