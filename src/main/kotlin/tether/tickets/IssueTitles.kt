package tether.tickets

import tether.cli.parseJsonObject
import tether.cli.str
import tether.git.GhRunner
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Fills in the titles of GitHub issues Tether holds without one, as those `track_ticket` was given only a url for,
 * by asking the GitHub CLI (`gh issue view`). Each issue is asked about once per IDE session, whatever the answer, so
 * a missing or signed-out `gh` costs one try per issue. [run] runs work off the EDT; [dir] is where `gh` runs.
 */
class IssueTitles(
    private val store: TicketStore,
    private val dir: () -> File,
    private val gh: GhRunner,
    private val run: (() -> Unit) -> Unit,
) {
    /** The issues already asked about, so none is asked twice. */
    private val asked = ConcurrentHashMap.newKeySet<TicketKey>()

    /** Asks `gh` for every untitled GitHub issue in the store not asked about yet, and fills in what it answers. Any thread. */
    fun fill() {
        val untitled = store.read { book -> book.untitled(GITHUB) }.filter { asked.add(it.key) }
        if (untitled.isEmpty()) return
        run {
            for (t in untitled) {
                val url = t.url ?: continue
                val answer = gh(dir(), listOf("issue", "view", url, "--json", "title,state"))?.let(::parse) ?: continue
                store.fillIn(t.key, answer.first, answer.second)
            }
        }
    }

    companion object {
        /** The tracker key of GitHub issues. */
        const val GITHUB = "github"

        /** `gh issue view --json title,state` output as its title and its state in lower case; null without a title. */
        internal fun parse(json: String): Pair<String, String?>? {
            val obj = parseJsonObject(json) ?: return null
            val title = obj.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return title to obj.str("state")?.lowercase()
        }
    }
}
