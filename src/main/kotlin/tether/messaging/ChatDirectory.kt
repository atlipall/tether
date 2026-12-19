package tether.messaging

import tether.session.ChatItem

/** What another chat is doing, as `list_chats` and `read_chat` report it. */
enum class ChatStatus(val label: String) {
    WORKING("working"),
    IDLE("idle"),
    WAITING("waiting on the user"),
    NOT_STARTED("not started"),
}

/**
 * One open chat as other chats see it: its [ref], the [agent] running it, its [status], the [folder] it works in, the
 * [branch] and current [ticket] when known, and whether it [canReply] (false for an ACP agent without HTTP MCP).
 */
data class ChatSummary(
    val ref: ChatRef,
    val agent: String,
    val status: ChatStatus,
    val folder: String,
    val branch: String?,
    val ticket: String?,
    val canReply: Boolean,
)

/** The outcome of naming a chat for `read_chat`: the chat with its items, or why none was found. */
sealed interface Lookup {
    data class Found(val summary: ChatSummary, val items: List<ChatItem>) : Lookup
    data class Missing(val reason: String) : Lookup
}

/** The outcome of `send_message`, with the [text] the sending agent is told. */
sealed interface Delivery {
    val text: String

    data class Sent(val to: ChatRef) : Delivery {
        override val text: String get() = "Sent to \"${to.name}\"; it's starting on it."
    }

    data class Queued(val to: ChatRef) : Delivery {
        override val text: String get() = "Queued for \"${to.name}\"; it'll run after its current turn."
    }

    data class Held(val to: ChatRef) : Delivery {
        override val text: String get() =
            "Held: this would be message ${ChatMessages.MAX_HOPS + 1} in a row between chats without the user. " +
                "The user decides whether it goes to \"${to.name}\"."
    }

    data class Missing(val reason: String) : Delivery {
        override val text: String get() = reason
    }
}

/** The open chats as seen from chat [caller][Int] (a `Chat.id`): what the chat tools call. Any thread; may block briefly. */
interface ChatDirectory {
    /** Every open chat except [caller], in tab order. */
    fun others(caller: Int): List<ChatSummary>

    /** The chat [query] names (see [ChatLookup]) with its items, oldest first. */
    fun find(caller: Int, query: String): Lookup

    /** Sends [text] from [caller] to the chat [query] names, or holds it past [ChatMessages.MAX_HOPS]. */
    fun send(caller: Int, query: String, text: String): Delivery
}

/** Which chat a `chat` argument names. */
sealed interface Resolution {
    data class One(val ref: ChatRef) : Resolution
    data class None(val reason: String) : Resolution
}

/** Resolves a `chat` argument: an id first, then an exact tab title; never the calling chat. */
object ChatLookup {
    /** The chat in [open] that [query] names, as seen by [self]; [open] may include [self]. */
    fun resolve(query: String, self: ChatRef, open: List<ChatRef>): Resolution {
        val wanted = query.trim()
        val matches = open.filter { it.id.equals(wanted, ignoreCase = true) }.ifEmpty { open.filter { it.name == wanted } }
        val others = matches.filter { it.id != self.id }
        return when {
            matches.isNotEmpty() && others.isEmpty() -> Resolution.None("That's this chat. Name another one.")
            others.size == 1 -> Resolution.One(others.single())
            others.size > 1 -> Resolution.None("Several chats are called \"$wanted\": ${others.joinToString { it.id }}. Name one by its id.")
            else -> Resolution.None("No open chat is called \"$wanted\". Open chats: ${describe(open.filter { it.id != self.id })}.")
        }
    }

    private fun describe(refs: List<ChatRef>) = if (refs.isEmpty()) "none" else refs.joinToString { "\"${it.name}\" (${it.id})" }
}
