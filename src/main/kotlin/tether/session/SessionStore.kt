package tether.session

import tether.context.AttachedFiles
import tether.cli.CliPrompts
import tether.cli.SlashCommands
import tether.cli.bool
import tether.cli.obj
import tether.cli.parseJsonObject
import tether.cli.str
import tether.tickets.TicketEvents
import tether.tickets.TrackTicketTool
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.time.Instant

/**
 * A past session; [folder] is the cwd it ran in (its transcript lives under that folder's project dir). [title] is its
 * first message; [customTitle] the name it was given (in Tether or with Claude Code's `/rename`), if any. An [archived]
 * session is hidden from the resume list.
 */
data class SessionSummary(
    val id: String,
    val title: String,
    val modifiedMillis: Long,
    val folder: String,
    val customTitle: String? = null,
    val archived: Boolean = false,
)

/** What a session's transcript holds for resuming it (see [SessionStore.read]); [summary] as the resume list shows it. */
data class Transcript(val items: List<ChatItem>, val lastAssistantUuid: String?, val startedAt: Long?, val summary: SessionSummary?)

/** Reads Claude Code's on-disk session transcripts (~/.claude/projects/<encoded cwd>/<id>.jsonl). */
class SessionStore(private val claudeHome: File) {
    private val projectsRoot = File(claudeHome, "projects")

    fun projectDir(cwd: String): File = File(projectsRoot, cwd.replace(NON_ALNUM, "-"))

    /**
     * Where [sessionId]'s transcript is: under [cwd]'s project dir, or under another folder's when the session moved
     * after it started (claude keeps writing it where it started, while [cwd] follows the chat into a worktree). The
     * file under [cwd]'s project dir when there is none yet.
     */
    private fun transcriptFile(cwd: String, sessionId: String): File {
        val name = "$sessionId.jsonl"
        val own = File(projectDir(cwd), name)
        if (own.isFile) return own
        return projectsRoot.listFiles { f -> f.isDirectory }.orEmpty()
            .map { File(it, name) }
            .firstOrNull { it.isFile }
            ?: own
    }

    /** The folder's sessions, newest first: the archived ones when [archived], otherwise the rest. */
    fun list(cwd: String, limit: Int = 30, archived: Boolean = false): List<SessionSummary> =
        projectDir(cwd).listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }.orEmpty()
            .sortedByDescending { it.lastModified() }
            .asSequence()
            .mapNotNull { f -> cachedSummary(f, cwd) }
            .filter { it.archived == archived }
            .take(limit)
            .toList()

    /** Sessions of every folder, newest first. Folders that map to the same project dir are read once. */
    fun listAll(folders: List<String>, limit: Int = LIST_LIMIT, archived: Boolean = false): List<SessionSummary> =
        folders.distinctBy { projectDir(it) }
            .flatMap { list(it, limit, archived) }
            .sortedByDescending { it.modifiedMillis }
            .take(limit)

    /**
     * Everything resuming [sessionId] needs from its transcript, from one pass over it: the messages shown, the uuid of
     * the newest main-conversation assistant message (subagents' are skipped), the first timestamp (epoch millis) and
     * its summary, with [cwd] as its folder even when the transcript lives under the folder the session started in. The
     * resume list reuses that summary only when the transcript is under [cwd]'s own project dir, so the list of the
     * folder it started in keeps naming that folder. Empty when the transcript is missing.
     */
    fun read(cwd: String, sessionId: String): Transcript {
        val file = transcriptFile(cwd, sessionId)
        if (!file.isFile) return Transcript(emptyList(), null, null, null)
        val modified = file.lastModified()
        val length = file.length()
        val items = mutableListOf<ChatItem>()
        val trackCalls = HashSet<String>()
        var lastAssistant: String? = null
        var startedAt: Long? = null
        val title = TitleScan()
        file.useLines { lines ->
            for (line in lines) {
                if (startedAt != null && !mayShow(line)) continue
                val obj = parseJsonObject(line) ?: continue
                if (startedAt == null) startedAt = obj.str("timestamp")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
                when (obj.str("type")) {
                    "user" if isCompactSummary(obj) -> items += ChatItem.Notice("h-${items.size}", COMPACTED_NOTICE, isError = false)
                    "user" -> {
                        trackReplies(obj, trackCalls).forEach { items += TicketEvents.fromReply("h-${items.size}", it) ?: return@forEach }
                        items += noteRows(obj, "h-${items.size}n")
                        userMessage(obj)?.let {
                            if (title.first == null) title.first = it.text.ifBlank { null }
                            items += ChatItem.UserText("h-${items.size}", it.text, attached = it.attached)
                        }
                    }
                    "assistant" -> {
                        trackCallIds(obj).forEach(trackCalls::add)
                        assistantText(obj)?.let { items += ChatItem.AssistantText("h-${items.size}", it, false) }
                        if (obj.bool("isSidechain") != true) obj.str("uuid")?.let { lastAssistant = it }
                    }
                    CUSTOM_TITLE -> title.add(obj)
                    "system" -> localCommandItem(obj, "h-${items.size}")?.let { items += it }
                }
            }
        }
        val summary = title.summary(file, cwd, modified)
        if (file.parentFile == projectDir(cwd)) scanned[file.path] = Scanned(modified, length, summary)
        return Transcript(items, lastAssistant, startedAt, summary)
    }

    /**
     * False for lines [read] has no use for, without parsing them: only user, assistant, title and local command lines
     * matter, and a user line of tool results alone shows nothing unless one of them is a `track_ticket` reply, which
     * becomes a ticket row. JSON escapes quotes inside strings, so these patterns only match the line's own structure;
     * a line that matches by chance is merely parsed.
     */
    private fun mayShow(line: String): Boolean = when {
        line.contains(TITLE_TYPE) || line.contains(ASSISTANT_TYPE) || line.contains(LOCAL_COMMAND_SUBTYPE) -> true
        !line.contains(USER_TYPE) -> false
        else -> !line.contains(TOOL_RESULT_TYPE) || line.contains(TEXT_TYPE) || line.contains(IMAGE_TYPE) || line.contains(TicketEvents.REPLY_MARK)
    }

    /**
     * Names the session [title] the way Claude Code's `/rename` does: a `custom-title` line appended to its transcript
     * (the last one wins; blank means none). [archived] prefixes it with `[archived]`, as other Claude apps do.
     * Safe while claude appends to the same file: the line is written in one append-mode write, so the kernel places
     * it at the end even if claude appended in between. A session that moved to another folder is named in the
     * transcript it started (see [transcriptFile]). The parent folder is created because claude may not have written
     * the transcript yet; it appends to this one.
     */
    fun saveTitle(cwd: String, sessionId: String, title: String, archived: Boolean = false) {
        val file = transcriptFile(cwd, sessionId)
        file.parentFile.mkdirs()
        val line = buildJsonObject {
            put("type", CUSTOM_TITLE)
            put("customTitle", if (archived) "${ChatNames.ARCHIVED} $title".trimEnd() else title)
            put("sessionId", sessionId)
        }.toString()
        val midLine = try {
            RandomAccessFile(file, "r").use { f ->
                val end = f.length()
                end > 0 && f.run { seek(end - 1); read() != '\n'.code }
            }
        } catch (_: FileNotFoundException) {
            false
        }
        FileOutputStream(file, true).use { it.write(((if (midLine) "\n" else "") + line + "\n").toByteArray()) }
    }

    private class Scanned(val modified: Long, val length: Long, val summary: SessionSummary?)

    /** Summaries by transcript path, read again only when the file changes: finding the title means reading it all. */
    private val scanned = ConcurrentHashMap<String, Scanned>()

    private fun cachedSummary(file: File, cwd: String): SessionSummary? {
        val modified = file.lastModified()
        val length = file.length()
        scanned[file.path]?.takeIf { it.modified == modified && it.length == length }?.let { return it.summary }
        return summary(file, cwd, modified).also { scanned[file.path] = Scanned(modified, length, it) }
    }

    /**
     * The first message and the last custom title; null when the session has neither. A title alone is kept: an archived
     * chat's claude can be stopped before it writes the first message. Once the first message is found only title lines
     * are parsed.
     */
    private fun summary(file: File, cwd: String, modified: Long): SessionSummary? {
        val title = TitleScan()
        file.useLines { lines ->
            for (line in lines) {
                val titled = line.contains(TITLE_TYPE)
                if (title.first != null && !titled) continue
                val obj = parseJsonObject(line) ?: continue
                when (obj.str("type")) {
                    "user" -> if (title.first == null) title.first = userMessage(obj)?.text?.ifBlank { null }
                    CUSTOM_TITLE -> title.add(obj)
                }
            }
        }
        return title.summary(file, cwd, modified)
    }

    /** What a summary is made of, gathered line by line: the first message and the last custom title. */
    private class TitleScan {
        var first: String? = null
        private var custom: String? = null
        private var archived = false

        fun add(titleLine: JsonObject) {
            val raw = titleLine.str("customTitle").orEmpty().trim()
            archived = raw.startsWith(ChatNames.ARCHIVED)
            custom = ChatNames.clean(raw)
        }

        /** [modified] is the stamp taken before reading, so the summary and the cache entry agree. */
        fun summary(file: File, cwd: String, modified: Long): SessionSummary? {
            val title = first?.let { ChatNames.clean(it)?.take(80) } ?: custom ?: return null
            return SessionSummary(file.nameWithoutExtension, title, modified, cwd, custom, archived)
        }
    }

    /** What the user sent: the [text] they typed ("" when none) and the paths of the files they [attached]. */
    private class UserMessage(val text: String, val attached: List<String>)

    /**
     * The message the user sent: its text under one `[image]` per image they attached (the plugin keeps no image data),
     * and the files its [AttachedFiles] note names. Null for CLI markup, for a compaction summary and for a line with nothing the user sent.
     */
    private fun userMessage(obj: JsonObject): UserMessage? {
        if (obj.bool("isMeta") == true || obj.bool("isSidechain") == true || isCompactSummary(obj)) return null
        val content = obj.obj("message")?.get("content")
        val text = textOf(content)
        if (text != null && (CliPrompts.isFromCli(text) || text.startsWith("[Request interrupted"))) return null
        val attached = ArrayList<String>()
        val typed = text?.let { stripIdeNotes(it, attached) }
        val images = (content as? JsonArray).orEmpty().count { (it as? JsonObject)?.str("type") == "image" }
        val marks = List(images) { IMAGE_MARK }.joinToString(" ").ifEmpty { null }
        val shown = listOfNotNull(marks, typed).joinToString("\n")
        return if (shown.isEmpty() && attached.isEmpty()) null else UserMessage(shown, attached)
    }

    /**
     * True for the user line Claude Code writes after compacting: the summary of the conversation so far, which it
     * feeds the model as a user message although the user never typed it.
     */
    private fun isCompactSummary(obj: JsonObject): Boolean = obj.bool("isCompactSummary") == true

    /** The ids of the `track_ticket` calls in an assistant line of the main conversation. */
    private fun trackCallIds(obj: JsonObject): List<String> {
        if (obj.bool("isSidechain") == true) return emptyList()
        return (obj.obj("message")?.get("content") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { it.str("type") == "tool_use" && it.str("name") == TrackTicketTool.FULL_NAME }
            .mapNotNull { it.str("id") }
    }

    /** The texts of the results of [calls] in a user line. */
    private fun trackReplies(obj: JsonObject, calls: Set<String>): List<String> {
        if (calls.isEmpty()) return emptyList()
        return (obj.obj("message")?.get("content") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .filter { it.str("type") == "tool_result" && it.str("tool_use_id") in calls }
            .mapNotNull { textOf(it["content"]) }
    }

    /** The rows the `[IDE] Tickets` note in a user line stands for. */
    private fun noteRows(obj: JsonObject, idPrefix: String): List<ChatItem> {
        if (obj.bool("isMeta") == true || obj.bool("isSidechain") == true) return emptyList()
        val text = textOf(obj.obj("message")?.get("content")) ?: return emptyList()
        return TicketEvents.fromNote(idPrefix, text)
    }

    private fun assistantText(obj: JsonObject): String? {
        if (obj.bool("isSidechain") == true) return null
        return textOf(obj.obj("message")?.get("content"))
    }

    private fun textOf(content: Any?): String? = when (content) {
        is JsonPrimitive -> content.content
        is JsonArray -> content.filterIsInstance<JsonObject>()
            .filter { it.str("type") == "text" }
            .mapNotNull { it.str("text") }
            .joinToString("\n")
        else -> null
    }?.takeIf { it.isNotBlank() }

    /**
     * A local command such as `/usage` from its `system` line: the line naming the command becomes the message the user
     * typed, and the line holding its output a [ChatItem.AssistantText] marked as command output. Claude writes no user
     * line for such a command. Null for any other system line, and for a command that printed nothing.
     */
    private fun localCommandItem(obj: JsonObject, id: String): ChatItem? {
        if (obj.str("subtype") != LOCAL_COMMAND || obj.bool("isSidechain") == true) return null
        val content = obj.str("content")?.trim().orEmpty()
        LOCAL_COMMAND_OUTPUT.find(content)?.let { output ->
            val text = output.groupValues[2].trimEnd().takeIf { it.isNotBlank() } ?: return null
            return ChatItem.AssistantText(id, text, false, commandOutput = true)
        }
        return SlashCommands.typed(content)?.let { ChatItem.UserText(id, it) }
    }

    /**
     * Drops every leading "[IDE] " note (a message can carry an edit, a context and an attached-files note), adding the
     * paths an [AttachedFiles] note names to [attached]; null when only notes remain.
     */
    private fun stripIdeNotes(text: String, attached: MutableList<String>): String? {
        var rest = text
        while (rest.startsWith("[IDE] ")) {
            AttachedFiles.paths(rest)?.let(attached::addAll)
            rest = rest.substringAfter("\n\n", "")
        }
        return rest.takeIf { it.isNotBlank() }
    }


    companion object {
        /** How many sessions a listing returns unless asked for more: enough for a popup to scroll through. */
        const val LIST_LIMIT = 50

        private val NON_ALNUM = Regex("[^A-Za-z0-9]")
        const val IMAGE_MARK = "[image]"
        /** Shown where Claude Code compacted the conversation, in place of the summary it wrote. */
        internal const val COMPACTED_NOTICE = "Conversation compacted"
        private const val CUSTOM_TITLE = "custom-title"
        private const val LOCAL_COMMAND = "local_command"
        /** How a local command's system line spells its subtype. */
        private const val LOCAL_COMMAND_SUBTYPE = "\"subtype\":\"$LOCAL_COMMAND\""
        /** A local command's output, which claude wraps in a stdout or stderr tag. */
        private val LOCAL_COMMAND_OUTPUT = Regex("^<local-command-(stdout|stderr)>(.*)</local-command-\\1>$", RegexOption.DOT_MATCHES_ALL)
        /** How a title line spells its type: cheaper to find than parsing every line, and rarer than the bare word. */
        private const val TITLE_TYPE = "\"$CUSTOM_TITLE\""
        /** How a user line spells its type. Claude writes compact JSON, so this and the types below match without spaces. */
        private const val USER_TYPE = "\"type\":\"user\""
        private const val ASSISTANT_TYPE = "\"type\":\"assistant\""
        private const val TOOL_RESULT_TYPE = "\"type\":\"tool_result\""
        private const val TEXT_TYPE = "\"type\":\"text\""
        private const val IMAGE_TYPE = "\"type\":\"image\""

        fun default(): SessionStore = SessionStore(claudeConfigDir())

        /** Claude Code's own folder, which holds sessions, settings, skills and plugins: `CLAUDE_CONFIG_DIR`, else `~/.claude`. */
        fun claudeConfigDir(): File =
            System.getenv("CLAUDE_CONFIG_DIR")?.let(::File) ?: File(System.getProperty("user.home"), ".claude")
    }
}
