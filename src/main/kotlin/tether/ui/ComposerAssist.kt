package tether.ui

import com.intellij.navigation.ChooseByNameContributor
import com.intellij.navigation.ChooseByNameContributorEx
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.spellchecker.SpellCheckerManager
import com.intellij.util.concurrency.AppExecutorUtil
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import tether.cli.long
import tether.cli.str
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor

/**
 * Answers the chat box's requests for help with the message being typed: which words the IDE's spell checker flags,
 * what it suggests instead, adding a word to the project dictionary, and the project's names that start with a typed
 * word, for the box's grey completion hint.
 *
 * Every answer is posted with [post] on the EDT; a request that fails is answered with nothing, so the page never
 * waits on it. A newer request of the same kind cancels an older one still running. Spelling and name lookups run on
 * separate threads, so a slow lookup never holds up the underlines.
 */
class ComposerAssist(private val project: Project, private val post: (String) -> Unit) {
    /** The kinds of request; a newer one of a kind cancels the older. */
    private enum class Request { SPELLING, SUGGESTIONS, WORDS }

    /** The project's class and symbol names, sorted, as of a PSI modification count. */
    private class Names(val stamp: Long, val sorted: Array<String>)

    @Volatile private var names: Names? = null

    /** Handles [msg] when it is one of the box's requests and returns true, or returns false for any other message. */
    fun handle(msg: JsonObject): Boolean {
        val reqId = msg.long("reqId") ?: 0
        when (msg.str("type")) {
            "checkSpelling" -> checkSpelling(reqId, msg.str("text").orEmpty())
            "spellingSuggestions" -> suggest(reqId, msg.str("word").orEmpty().take(MAX_WORD))
            "acceptWord" -> msg.str("word")?.takeIf { it.isNotBlank() && it.length <= MAX_WORD }?.let(::acceptWord)
            "findWords" -> findWords(reqId, msg.str("prefix").orEmpty().take(MAX_WORD))
            else -> return false
        }
        return true
    }

    private fun checkSpelling(reqId: Long, text: String) {
        val answer = { typos: List<Pair<Int, Int>> -> typosMessage(reqId, typos) }
        if (text.length > MAX_CHECKED_TEXT) return post(answer(emptyList()))
        answerInBackground(Request.SPELLING, SPELLING_EXECUTOR, answer) {
            val manager = SpellCheckerManager.getInstance(project)
            MessageSpelling.typos(text) { word ->
                ProgressManager.checkCanceled()
                manager.hasProblem(word)
            }.map { it.startOffset to it.endOffset }
        }
    }

    private fun suggest(reqId: Long, word: String) =
        answerInBackground(Request.SUGGESTIONS, SPELLING_EXECUTOR, { wordsMessage("spellingSuggestions", reqId, it) }) {
            SpellCheckerManager.getInstance(project).getSuggestions(word).take(MAX_SUGGESTIONS)
        }

    private fun acceptWord(word: String) = SpellCheckerManager.getInstance(project).acceptWordAsCorrect(word, project)

    private fun findWords(reqId: Long, prefix: String) {
        val answer = { found: List<String> -> wordsMessage("words", reqId, found) }
        if (prefix.length < MIN_PREFIX) return post(answer(emptyList()))
        answerInBackground(Request.WORDS, WORDS_EXECUTOR, answer) { projectNamesStartingWith(prefix) }
    }

    /**
     * The class and symbol names in the project that start with [prefix], case and all, and are longer than it: the
     * shortest first, at most [MAX_WORDS].
     */
    private fun projectNamesStartingWith(prefix: String): List<String> {
        val sorted = sortedNames()
        val from = sorted.binarySearch(prefix).let { if (it < 0) -it - 1 else it }
        return (from until sorted.size).asSequence()
            .map { sorted[it] }
            .takeWhile { it.startsWith(prefix) }
            .filter { it.length > prefix.length }
            .sortedWith(compareBy({ it.length }, { it }))
            .take(MAX_WORDS)
            .toList()
    }

    /** The project's names, gathered again only after the PSI has changed since they were last gathered. */
    private fun sortedNames(): Array<String> {
        val stamp = PsiModificationTracker.getInstance(project).modificationCount
        names?.takeIf { it.stamp == stamp }?.let { return it.sorted }
        val found = HashSet<String>()
        val scope = GlobalSearchScope.projectScope(project)
        for (contributor in ChooseByNameContributor.CLASS_EP_NAME.extensionList + ChooseByNameContributor.SYMBOL_EP_NAME.extensionList) {
            if (contributor !is ChooseByNameContributorEx) continue
            contributor.processNames({ name ->
                ProgressManager.checkCanceled()
                found += name
                true
            }, scope, null)
        }
        return found.toTypedArray().apply { sort() }.also { names = Names(stamp, it) }
    }

    /**
     * Computes a result with [compute] as a cancellable read action on [executor] and posts [message] of it, or of
     * an empty list when the computation fails.
     */
    private fun <T> answerInBackground(kind: Request, executor: Executor, message: (List<T>) -> String, compute: () -> List<T>) {
        ReadAction.nonBlocking<String> { message(compute()) }
            .coalesceBy(this, kind)
            .expireWith(project)
            .finishOnUiThread(ModalityState.any(), post)
            .submit(executor)
            .onError { error ->
                if (error !is CancellationException) {
                    ApplicationManager.getApplication().invokeLater({ post(message(emptyList())) }, ModalityState.any(), project.disposed)
                }
            }
    }

    private fun typosMessage(reqId: Long, typos: List<Pair<Int, Int>>) = buildJsonObject {
        put("type", "typos")
        put("reqId", reqId)
        putJsonArray("typos") {
            for ((start, end) in typos) addJsonObject { put("start", start); put("end", end) }
        }
    }.toString()

    /** `{type, reqId, words}`: the answer to a request for suggestions or names. */
    private fun wordsMessage(type: String, reqId: Long, words: List<String>) = buildJsonObject {
        put("type", type)
        put("reqId", reqId)
        putJsonArray("words") { words.forEach(::add) }
    }.toString()

    internal companion object {
        /** Longest message checked; a longer one gets no underlines rather than a slow check on every pause. */
        const val MAX_CHECKED_TEXT = 20_000
        const val MAX_WORD = 100
        const val MAX_SUGGESTIONS = 5
        const val MAX_WORDS = 30
        /** Shortest typed word the project's names are searched for. */
        const val MIN_PREFIX = 3

        private val SPELLING_EXECUTOR = AppExecutorUtil.createBoundedApplicationPoolExecutor("Tether spelling", 1)
        private val WORDS_EXECUTOR = AppExecutorUtil.createBoundedApplicationPoolExecutor("Tether word hints", 1)
    }
}
