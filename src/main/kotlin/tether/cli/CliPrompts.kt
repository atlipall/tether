package tether.cli

/**
 * Recognises user messages that are CLI markup rather than plain text a person typed: a background task's
 * `<task-notification>`, a slash command or `!` shell command and its output, a local command's output, hook and
 * reminder text, the editor context an IDE extension attaches, the note the CLI adds when a summary held others'
 * artifact content, and a message from another Claude session or a subagent's hand-back (`<agent-message>`, after the
 * [PEER_MESSAGE_INTRO] line the CLI puts above it). Shared by the live stream ([CliEvent.UserText.fromCli]) and
 * transcripts read back ([tether.session.SessionStore]), so a chat shows the same messages before and after a restart.
 */
object CliPrompts {
    /** The line the CLI writes above an `<agent-message>` it delivers from another session or a subagent. */
    private const val PEER_MESSAGE_INTRO = "Another Claude session sent a message:"

    /**
     * The tags such a message opens with, at the very start once leading whitespace and any [PEER_MESSAGE_INTRO] are
     * skipped.
     */
    private val OPENING_TAG = Regex(
        "^(${Regex.escape(PEER_MESSAGE_INTRO)}\\s*)?<(agent-message|task-notification|command-name|command-message" +
            "|command-args|bash-input|bash-stdout|bash-stderr|local-command[a-z-]*|system-reminder" +
            "|user-prompt-submit-hook|user-memory-input|ide_[a-z_]+" +
            "|artifact-content-authored-by-others)[\\s/>]"
    )

    /** The tags of a local command's output, which the CLI writes without asking the model. */
    private val LOCAL_COMMAND_OUTPUT = Regex("^<local-command-(stdout|stderr)>")

    /** Whether [text] opens with a tag the CLI writes; a message that only starts with some other tag was typed. */
    fun isFromCli(text: String): Boolean = OPENING_TAG.containsMatchIn(text.trimStart())

    /**
     * Whether [text] is a local command's output, such as the `Set model to …` notice a `set_model` request is answered
     * with. The CLI replays it without starting a turn, so no result follows it.
     */
    fun isLocalCommandOutput(text: String): Boolean = LOCAL_COMMAND_OUTPUT.containsMatchIn(text.trimStart())
}
