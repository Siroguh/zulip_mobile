package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class LinkifierPanel(
    val level: Int, val items: List<Linkifier> = emptyList(), val admin: Boolean = false,
    val edit: LinkifierChange.Write? = null, val order: List<Linkifier>? = null,
    val review: LinkifierChange? = null, val issue: RuleIssue? = null,
    val busy: Boolean = false, val changed: Boolean = false, val problem: Problem? = null,
) {
    val browsing get() = edit == null && order == null && review == null
    val canBegin get() = browsing && admin && !busy && level >= 176
    val canReview get() = !busy && admin && review == null && when {
        edit != null -> edit.rule.pattern.isNotBlank() && edit.rule.url.isNotBlank() &&
            edit.rule.normalized() != items.find { it.id == edit.id }?.rule
        order != null -> order != items
        else -> false
    }
}

class Linkifiers internal constructor(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<LinkifierPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    internal fun open(level: Int) {
        if (level < 176 || mutable.value != null) return
        mutable.value = LinkifierPanel(level)
        refresh()
    }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        if (Change.Registered !in changes && changes.none { it is Change.Linkifiers } && Change.AccountChanged !in changes) return
        if (panel.busy) stale = true else refresh()
    }

    private suspend fun snapshot(level: Int): LinkifierPanel {
        val items = client.linkifiers()
        val admin = client.currentRole() in setOf(UserRole.Owner, UserRole.Administrator)
        return LinkifierPanel(level, items, admin)
    }

    private fun LinkifierPanel.merge(latest: LinkifierPanel): LinkifierPanel {
        if (browsing) return latest.copy(changed = changed)
        if (!latest.admin) return latest.copy(changed = true)
        if (latest.items == items) return copy(problem = null)
        // An unrelated change can invalidate the order, but needn't discard a text draft.
        val keep = edit != null && (edit.id == null || items.find { it.id == edit.id } in latest.items)
        return latest.copy(edit = edit.takeIf { keep }, changed = true)
    }

    fun refresh() {
        val panel = mutable.value ?: return
        if (panel.busy) return
        start(panel) { panel.merge(snapshot(panel.level)) }
    }

    private fun start(panel: LinkifierPanel, action: suspend () -> LinkifierPanel) {
        stale = false
        mutable.value = panel.copy(busy = true, problem = null)
        request = scope.launch {
            val result = try { action() } catch (failure: ChatFailure) {
                panel.copy(problem = failure.problem, review = null)
            }
            ensureActive()
            mutable.value = result
            if (stale) refresh()
        }
    }

    fun begin(item: Linkifier? = null) {
        val panel = mutable.value ?: return
        if (!panel.canBegin || item != null && item !in panel.items) return
        mutable.value = panel.copy(edit = LinkifierChange.Write(item?.id, item?.rule ?: LinkRule()), changed = false, problem = null)
    }

    fun edit(rule: LinkRule) {
        val panel = mutable.value ?: return
        val draft = panel.edit ?: return
        if (panel.busy || panel.review != null) return
        mutable.value = panel.copy(edit = draft.copy(rule = rule), issue = null, problem = null, changed = false)
    }

    fun remove(item: Linkifier) {
        val panel = mutable.value ?: return
        if (panel.canBegin && item in panel.items) mutable.value = panel.copy(review = LinkifierChange.Remove(item.id), changed = false, problem = null)
    }

    fun reorder() {
        val panel = mutable.value ?: return
        if (panel.canBegin && panel.level >= 202 && panel.items.size > 1)
            mutable.value = panel.copy(order = panel.items, changed = false, problem = null)
    }

    fun move(item: Linkifier, by: Int) {
        val panel = mutable.value ?: return
        val order = panel.order ?: return
        val from = order.indexOf(item)
        if (panel.busy || panel.review != null || from < 0 || from + by !in order.indices) return
        mutable.value = panel.copy(order = order.toMutableList().apply { add(from + by, removeAt(from)) })
    }

    fun review() {
        val panel = mutable.value ?: return
        if (!panel.canReview) return
        panel.order?.let {
            mutable.value = panel.copy(review = LinkifierChange.Order(it.map(Linkifier::id)), problem = null)
            return
        }
        val edit = panel.edit ?: return
        val rule = edit.rule.normalized()
        if (!rule.supports(panel.level)) return
        start(panel) {
            val issue = if (panel.items.any { it.id != edit.id && it.rule.pattern == rule.pattern }) RuleIssue.Duplicate
                else withContext(Dispatchers.Default) { rule.validate() }
            panel.copy(review = edit.copy(rule = rule).takeIf { issue == null }, issue = issue, problem = null, changed = false)
        }
    }

    fun save() {
        val panel = mutable.value ?: return
        val change = panel.review ?: return
        if (!panel.admin || panel.busy) return
        start(panel) {
            val before = snapshot(panel.level)
            currentCoroutineContext().ensureActive()
            if (stale || !before.admin || panel.items != before.items) return@start panel.merge(before).copy(review = null, changed = true)
            var failure: Problem? = null
            val created = try { client.changeLinkifiers(change, panel.level) } catch (e: ChatFailure) { failure = e.problem; null }
            val latest = snapshot(panel.level)
            val applied = when (change) {
                is LinkifierChange.Write -> latest.items.any { it.rule == change.rule &&
                    ((change.id ?: created)?.let { expected -> it.id == expected } ?: (it !in before.items)) }
                is LinkifierChange.Remove -> latest.items.none { it.id == change.id }
                is LinkifierChange.Order -> latest.items.map(Linkifier::id) == change.ids
            }
            if (applied) latest else panel.merge(latest).copy(review = null, problem = failure ?: Problem.Server)
        }
    }

    fun back() {
        val panel = mutable.value ?: return
        when {
            panel.browsing -> close()
            panel.busy -> return
            panel.review != null -> mutable.value = panel.copy(review = null)
            else -> mutable.value = panel.copy(edit = null, order = null, issue = null, problem = null, changed = false)
        }
    }

    internal fun close() {
        request?.cancel()
        mutable.value = null
    }
}
