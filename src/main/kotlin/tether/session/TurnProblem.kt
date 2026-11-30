package tether.session

/** Something the user can do about a [TurnProblem] from its card; the page names it by [id] in a `problemAction` message. */
enum class ProblemAction(val id: String) {
    /** Sign Claude Code in again, in a terminal (see `tether.ide.ClaudeSignIn`). */
    SIGN_IN("signIn"),

    /** Send the turn's prompt again (see [AgentSession.retry]). */
    RETRY("retry"),
}

/**
 * A failed turn that Tether recognises by the CLI's error code, explained in plain words with what the user can do
 * about it. [advice] null means the CLI's own message says it best (it names the account or the reset time), so the
 * card shows that message as its body instead of under Details.
 */
enum class ProblemKind(
    val codes: Set<String>,
    val title: String,
    val advice: String?,
    val actions: List<ProblemAction>,
) {
    SIGNED_OUT(
        setOf("authentication_failed"),
        "You're signed out of Claude Code",
        "Your sign-in expired or was rejected. Sign in again in the terminal, then try again.",
        listOf(ProblemAction.SIGN_IN, ProblemAction.RETRY),
    ),
    ACCOUNT_BLOCKED(
        setOf("oauth_org_not_allowed", "account_on_hold", "verification_required"),
        "Claude Code can't use this account",
        null,
        listOf(ProblemAction.SIGN_IN),
    ),
    USAGE_LIMIT(setOf("billing_error"), "You've reached your usage limit", null, listOf(ProblemAction.RETRY)),
    RATE_LIMITED(
        setOf("rate_limit"),
        "Too many requests",
        "Claude Code sent more requests than allowed in a short time. Wait a moment, then try again.",
        listOf(ProblemAction.RETRY),
    ),
    OVERLOADED(
        setOf("overloaded"),
        "Claude is overloaded",
        "Anthropic's servers are busy right now. Try again in a moment.",
        listOf(ProblemAction.RETRY),
    ),
    SERVER_ERROR(
        setOf("server_error"),
        "Anthropic's API ran into a problem",
        "This is usually temporary. Try again in a moment.",
        listOf(ProblemAction.RETRY),
    );

    companion object {
        /** The kind the CLI's error [code] names, or null for one Tether shows as the CLI wrote it. */
        fun of(code: String): ProblemKind? = entries.firstOrNull { code in it.codes }
    }
}

/** A recognised failure of a turn: its [kind] and the CLI's own words for it, [cliText]. */
data class TurnProblem(val kind: ProblemKind, val cliText: String)
