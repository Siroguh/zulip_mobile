package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AlertPanel(
    val input: String = "",
    val loading: Boolean = false,
    val saving: Boolean = false,
    val problem: Problem? = null,
)

class AlertWords(private val client: ChatClient, private val scope: CoroutineScope) {
    private val current = MutableStateFlow(emptyList<String>())
    val words = current.asStateFlow()
    private val mutable = MutableStateFlow<AlertPanel?>(null)
    val panel = mutable.asStateFlow()
    private var request: Job? = null
    private var revision = 0L

    internal fun apply(snapshot: List<String>) {
        revision++
        current.value = snapshot.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }
        val panel = mutable.value ?: return
        if (panel.loading) {
            request?.cancel()
            mutable.value = panel.copy(loading = false, problem = null)
        }
    }

    fun open() {
        val panel = mutable.value ?: AlertPanel()
        if (panel.saving || panel.loading) return
        mutable.value = panel.copy(loading = true, problem = null)
        request = scope.launch {
            try {
                val snapshot = client.alertWords()
                ensureActive()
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
        val panel = mutable.value?.takeUnless { it.saving || it.loading } ?: return
        mutable.value = panel.copy(input = input, problem = null)
    }

    fun add() = change(mutable.value?.input.orEmpty().trim(), true)
    fun remove(word: String) = change(word, false)

    private fun change(word: String, add: Boolean) {
        val panel = mutable.value?.takeUnless { it.saving || it.loading } ?: return
        if (word.isBlank() || current.value.any { it.equals(word, true) } == add) return
        val start = revision
        mutable.value = panel.copy(saving = true, problem = null)
        scope.launch {
            try {
                val snapshot = client.changeAlertWord(word, add)
                ensureActive()
                mutable.value = panel.copy(input = if (add) "" else panel.input, problem = null)
                // A concurrent event can precede or follow the write on the server.
                if (revision == start) apply(snapshot)
                else if (snapshot.toSet() != current.value.toSet()) open()
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = panel.copy(problem = e.problem)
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
