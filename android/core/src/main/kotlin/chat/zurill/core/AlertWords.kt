package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AlertPanel(
    val input: String = "",
    val loading: Boolean = false,
    val saving: Boolean = false,
    val problem: Problem? = null,
)

class AlertWords(private val client: ChatClient, private val scope: CoroutineScope, private val queue: () -> Any? = { null }) {
    private val current = MutableStateFlow(emptyList<String>())
    val words = current.asStateFlow()
    private val mutable = MutableStateFlow<AlertPanel?>(null)
    val panel = mutable.asStateFlow()
    private var request: Job? = null
    private var revision = 0L
    private var loadedOn: Any? = null

    internal fun apply(snapshot: List<String>) {
        revision++
        loadedOn = queue()
        current.value = snapshot.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
        val panel = mutable.value ?: return
        if (panel.loading) {
            request?.cancel()
            mutable.value = panel.copy(loading = false, problem = null)
        }
    }

    fun open() {
        if (mutable.value != null) return
        mutable.value = AlertPanel()
        if (loadedOn == null || loadedOn !== queue()) refresh()
    }

    fun refresh() {
        val panel = mutable.value ?: return
        if (panel.saving || panel.loading) return
        val start = queue()
        loadedOn = null
        mutable.value = panel.copy(loading = true, problem = null)
        request = scope.launch {
            try {
                val snapshot = client.alertWords()
                ensureActive()
                if (start !== queue()) {
                    mutable.value = panel.copy(problem = Problem.Network)
                    return@launch
                }
                mutable.value = panel.copy(problem = null)
                apply(snapshot)
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = panel.copy(problem = e.problem)
            }
        }
    }

    fun close() {
        if (mutable.value?.saving == true) return
        request?.cancel()
        mutable.value = null
    }

    fun edit(input: String) {
        val panel = mutable.value?.takeUnless { it.loading } ?: return
        mutable.value = panel.copy(input = input, problem = null)
    }

    fun add() = change(mutable.value?.input.orEmpty().trim(), true)
    fun remove(word: String) = change(word, false)

    private fun change(word: String, add: Boolean) {
        val panel = mutable.value?.takeUnless { it.saving || it.loading } ?: return
        if (word.isBlank() || current.value.any { it.equals(word, true) } == add) return
        val start = revision
        val session = queue()
        val before = current.value
        current.value = if (add) (before + word).sortedBy { it.lowercase() } else before.filterNot { it.equals(word, true) }
        mutable.value = panel.copy(saving = true, problem = null)
        scope.launch {
            try {
                val snapshot = client.changeAlertWord(word, add)
                ensureActive()
                val input = mutable.value?.input.orEmpty()
                mutable.value = panel.copy(input = if (add && input == panel.input) "" else input, problem = null)
                // A concurrent event can precede or follow the write on the server.
                if (revision == start && session === queue()) apply(snapshot)
                else if (revision == start || snapshot.toSet() != current.value.toSet()) refresh()
            } catch (e: ChatFailure) {
                ensureActive()
                if (revision == start) {
                    current.value = before
                    loadedOn = null
                }
                mutable.value = mutable.value?.copy(saving = false, problem = e.problem)
            }
        }
    }
}

/** Use visible text, never HTML attributes. Phrases and punctuation are literal. */
fun alertRanges(text: String, words: List<String>): List<IntRange> = buildList {
    for (word in words) {
        if (word.isBlank()) continue
        var index = text.indexOf(word, ignoreCase = true)
        while (index >= 0) {
            val end = index + word.length
            val before = text.getOrNull(index - 1)
            val after = text.getOrNull(end)
            if ((before == null || before.isWhitespace() || before in "(\".,';[") &&
                (after == null || after.isWhitespace() || after in ")\"?!:.,';]")) add(index until end)
            index = text.indexOf(word, index + 1, ignoreCase = true)
        }
    }
}
