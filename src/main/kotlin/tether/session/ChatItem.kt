package tether.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import tether.messaging.ChatMessages
import tether.messaging.ChatRef

enum class ToolStatus { RUNNING, AWAITING_PERMISSION, DONE, ERROR, DENIED }

/** Where a subagent stands, as the CLI's task events tell it. */
enum class AgentState {
    RUNNING, DONE, FAILED;

    /** How the page spells it. */
    val id: String get() = name.lowercase()
}

/** What the CLI's task events told about the subagent an Agent call started. */
data class AgentInfo(
    val subagentType: String?,
    val background: Boolean,
    val prompt: String?,
    val state: AgentState,
    val toolUses: Int? = null,
    val durationMs: Long? = null,
    /** The tool the subagent used last, while it runs. */
    val lastTool: String? = null,
    val report: String? = null,
    /** The CLI's id for the subagent's task, which a stop request names; null until its task_started event. */
    val taskId: String? = null,
)

/**
 * Work the agent runs in the background apart from subagents (which show as their Agent call): a shell command, a
 * monitor or a workflow. [id] is the CLI's task id; [kind] is what the row is labelled, e.g. "Bash"; [startedAt] is
 * when Tether first heard of it, in epoch milliseconds.
 */
data class BackgroundProcess(val id: String, val kind: String, val description: String, val startedAt: Long)

/** An option an agent offers: a permission answer or a mode. */
data class Choice(val id: String, val label: String)

/** A file a turn edited, by absolute path: lines added and removed since the turn began; [isNew] when the turn created it. */
data class TurnFile(val path: String, val added: Int, val removed: Int, val isNew: Boolean)

/** One entry in the chat log. Items are upserted by [id]. A `parentId` is the Agent call whose subagent produced the item. */
sealed interface ChatItem {
    val id: String

    /**
     * [images]: thumbnails of the attached images as `data:` URLs ("" for one that has no thumbnail); a click opens
     * the image itself ([AgentSession.imageFile]) in the editor. [attached]: absolute paths of the files and folders
     * attached by reference (see [tether.context.AttachedFiles]); a click opens one. [revertable]:
     * the IDE marked the files' state when this message went out, so they can be reverted to it.
     * A message another chat sent carries its header in [text]; [from] names that chat.
     */
    data class UserText(
        override val id: String,
        val text: String,
        val images: List<String> = emptyList(),
        val revertable: Boolean = false,
        val attached: List<String> = emptyList(),
    ) : ChatItem {
        /** The chat that sent this message (see [ChatMessages]); null for one the user typed. */
        val from: ChatRef? get() = ChatMessages.parse(text)?.from
    }
    /** [commandOutput]: a local command's plain-text output (see [tether.cli.CliEvent.AssistantText]), shown as written. */
    data class AssistantText(override val id: String, val text: String, val streaming: Boolean, val parentId: String? = null, val commandOutput: Boolean = false) : ChatItem
    data class ToolCall(
        override val id: String,
        val name: String,
        val input: JsonObject,
        val filePath: String?,
        val status: ToolStatus,
        val permissionRequestId: String?,
        val resultPreview: String?,
        val hasDiff: Boolean,
        /** Images in the tool's result as `data:` URLs of display copies ("" for one that can't be shown). */
        val images: List<String> = emptyList(),
        /** Set for an AskUserQuestion call that is waiting for (or has received) the user's answers. */
        val question: QuestionCard? = null,
        val parentId: String? = null,
        /** Set for an Agent/Task call once the CLI reports on its subagent. */
        val agent: AgentInfo? = null,
        /** The answers an ACP agent offers for its permission request; empty shows Claude's Allow / Deny buttons. */
        val choices: List<Choice> = emptyList(),
    ) : ChatItem
    /**
     * The end of a turn; [files] are those its edit tools and Bash calls changed, in the order it first changed them.
     * [problem] is set when the turn failed on an error Tether recognises, and is then shown in place of [text].
     */
    data class TurnResult(
        override val id: String, val isError: Boolean, val text: String?, val durationMs: Long?, val costUsd: Double?,
        val files: List<TurnFile> = emptyList(),
        val problem: TurnProblem? = null,
    ) : ChatItem
    data class Notice(override val id: String, val text: String, val isError: Boolean) : ChatItem

    /**
     * A ticket change shown as a row in the log: [tickets] (display ids) set to [status] (a label). [source] says
     * who made it: this chat's Claude, the user in a popover, or another chat named [chat]. [parent] is the display id
     * of the parent when the tickets are its subtickets.
     */
    data class TicketEvent(
        override val id: String,
        val tickets: List<String>,
        val status: String,
        val pr: String? = null,
        val parent: String? = null,
        val source: Source,
        val chat: String? = null,
    ) : ChatItem {
        /** Who made the change a [TicketEvent] shows. */
        enum class Source { OWN, USER, OTHER }
    }
}

fun ChatItem.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    when (val item = this@toJson) {
        is ChatItem.UserText -> {
            put("kind", "user")
            val received = ChatMessages.parse(item.text)
            put("text", received?.body ?: item.text)
            received?.let { r -> putJsonObject("from") { put("id", r.from.id); put("name", r.from.name) } }
            if (item.images.isNotEmpty()) put("images", JsonArray(item.images.map(::JsonPrimitive)))
            if (item.attached.isNotEmpty()) put("attached", JsonArray(item.attached.map(::JsonPrimitive)))
            if (item.revertable) put("revertable", true)
        }
        is ChatItem.AssistantText -> {
            put("kind", "assistant")
            put("text", item.text)
            put("streaming", item.streaming)
            item.parentId?.let { put("parentId", it) }
            if (item.commandOutput) put("commandOutput", true)
        }
        is ChatItem.ToolCall -> {
            put("kind", "tool")
            put("name", item.name)
            put("input", item.input)
            put("filePath", item.filePath)
            put("status", item.status.name.lowercase())
            put("permissionRequestId", item.permissionRequestId)
            put("resultPreview", item.resultPreview)
            put("hasDiff", item.hasDiff)
            if (item.images.isNotEmpty()) put("images", JsonArray(item.images.map(::JsonPrimitive)))
            item.question?.let { put("question", it.toJson()) }
            item.parentId?.let { put("parentId", it) }
            item.agent?.let { a ->
                put("agent", buildJsonObject {
                    put("subagentType", a.subagentType)
                    put("background", a.background)
                    put("prompt", a.prompt)
                    put("state", a.state.id)
                    put("toolUses", a.toolUses)
                    put("durationMs", a.durationMs)
                    put("lastTool", a.lastTool)
                    put("report", a.report)
                    put("taskId", a.taskId)
                })
            }
            if (item.choices.isNotEmpty()) put("choices", JsonArray(item.choices.map { it.toJson() }))
        }
        is ChatItem.TurnResult -> {
            put("kind", "result")
            put("isError", item.isError)
            put("text", item.text)
            put("durationMs", item.durationMs)
            put("costUsd", item.costUsd)
            item.problem?.let { put("problem", it.toJson()) }
            if (item.files.isNotEmpty()) put("files", buildJsonArray {
                for (f in item.files) add(buildJsonObject {
                    put("path", f.path); put("added", f.added); put("removed", f.removed); put("isNew", f.isNew)
                })
            })
        }
        is ChatItem.Notice -> { put("kind", "notice"); put("text", item.text); put("isError", item.isError) }
        is ChatItem.TicketEvent -> {
            put("kind", "ticket")
            put("tickets", JsonArray(item.tickets.map(::JsonPrimitive)))
            put("status", item.status)
            item.pr?.let { put("pr", it) }
            item.parent?.let { put("parent", it) }
            put("source", item.source.name.lowercase())
            item.chat?.let { put("chat", it) }
        }
    }
}

fun Choice.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("label", label)
}

/**
 * The card's content: its [ProblemKind.title], a body of the advice or else the CLI's own message, the CLI's message
 * under `details` when the advice took its place, and the ids of its [ProblemAction]s.
 */
private fun TurnProblem.toJson(): JsonObject = buildJsonObject {
    put("title", kind.title)
    put("body", kind.advice ?: cliText)
    if (kind.advice != null && cliText.isNotBlank()) put("details", cliText)
    put("actions", buildJsonArray { kind.actions.forEach { add(JsonPrimitive(it.id)) } })
}
