package tether.ide.debugger

/** The most stack frames a tool lists. */
internal const val MAX_FRAMES = 50

/** The most characters of one value shown. */
internal const val MAX_VALUE_CHARS = 500

/** The most characters of one answer. */
internal const val MAX_OUTPUT_CHARS = 20_000

/** One level of nesting in the indented answers. */
private const val INDENT = "  "

/** How a debug session a control tool waited on ended up. */
internal sealed interface Stop {
    /** Paused at [where] (`file:line in function`) because of [reason]: `breakpoint`, `step` or `paused`. */
    data class Paused(val where: String, val reason: String) : Stop

    /** The program ended; [exitCode] when the process reported one. */
    data class Ended(val exitCode: Int?) : Stop

    /** Still running when the wait of [seconds] ran out. */
    data class StillRunning(val seconds: Long) : Stop
}

/** One stack frame as the debugger names it, and its `file:line` when it has one. */
internal data class FrameLine(val text: String, val location: String?)

/** The debugger tools' answers as short text for Claude, cut to [MAX_OUTPUT_CHARS]. */
internal object DebugReport {
    /** [listing] as one `name: type = value` line per variable, children indented below their parent. */
    fun variables(listing: Listing, maxChars: Int = MAX_OUTPUT_CHARS): String {
        val lines = mutableListOf<String>()
        addListing(lines, listing, 0)
        return if (lines.isEmpty()) "(no variables)" else fit(lines, maxChars)
    }

    /** [v] and its opened children, as [variables] shows them. */
    fun variable(v: Var, maxChars: Int = MAX_OUTPUT_CHARS): String {
        val lines = mutableListOf<String>()
        addVar(lines, v, 0)
        return fit(lines, maxChars)
    }

    /** One `#index text (file:line)` line per frame; [cut] adds a note that only the top [MAX_FRAMES] are listed. */
    fun frames(frames: List<FrameLine>, cut: Boolean): String {
        if (frames.isEmpty()) return "(no frames)"
        val lines = frames.mapIndexed { i, frame -> "#$i ${frame.text}" + (frame.location?.let { " ($it)" } ?: "") }
        return (if (cut) lines + "(only the top $MAX_FRAMES frames)" else lines).joinToString("\n")
    }

    /** What happened to [session], with the top frame's [variables] indented below a pause. */
    fun stop(session: String, stop: Stop, variables: String?): String = when (stop) {
        is Stop.Paused -> "Paused at ${stop.where} — ${stop.reason} (session '$session')" + (variables?.let { "\n" + it.prependIndent(INDENT) } ?: "")
        is Stop.Ended -> "Session '$session' ended" + (stop.exitCode?.let { " (exit code $it)" } ?: "") + "."
        is Stop.StillRunning ->
            "Session '$session' is still running after ${stop.seconds} s. Call debug_status to check on it, or pause to stop it where it is."
    }

    /** Appends [v] at [level] to [lines], then its opened children one level deeper. */
    private fun addVar(lines: MutableList<String>, v: Var, level: Int) {
        lines += INDENT.repeat(level) + buildString {
            append(v.name)
            v.type?.let { append(": ").append(it) }
            if (v.value.isNotEmpty()) append(" = ").append(v.value.take(MAX_VALUE_CHARS)).append(if (v.value.length > MAX_VALUE_CHARS) "…" else "")
        }
        v.children?.let { addListing(lines, it, level + 1) }
    }

    /** Appends the children of [listing] at [level], then a line for each left-out count and the error, if any. */
    private fun addListing(lines: MutableList<String>, listing: Listing, level: Int) {
        listing.vars.forEach { addVar(lines, it, level) }
        if (listing.more > 0) lines += INDENT.repeat(level) + "… ${listing.more} more"
        listing.error?.let { lines += INDENT.repeat(level) + "(error: $it)" }
    }

    /** Joins [lines] with newlines while they fit in [maxChars]; the first line that doesn't becomes a note counting the rest. */
    private fun fit(lines: List<String>, maxChars: Int): String {
        val out = StringBuilder()
        for ((i, line) in lines.withIndex()) {
            if (out.length + line.length + 1 > maxChars) {
                return out.append("(cut: ${lines.size - i} more lines; ask for a narrower path or less depth)").toString()
            }
            out.append(line).append('\n')
        }
        return out.toString().trimEnd('\n')
    }
}
