package tether.cli

/**
 * What Tether appends to Claude's system prompt in every Claude chat. Holds only what Claude must know before it has
 * read any tool's description, since Claude Code may hold MCP tool descriptions back until Claude searches for the
 * tool. Keep it short and unchanging: it is sent with every chat and is part of the cached prompt.
 */
object TetherPrompt {
    const val TEXT = "When you start, finish, get blocked on, or open a PR for a ticket from a tracker (ClickUp, Linear, " +
        "Jira, GitHub Issues), call mcp__tether__track_ticket. For a ticket's subtickets, track them all as Queued in " +
        "one call and not the parent. When you list tracker tickets for the user, show them with " +
        "mcp__tether__show_tickets instead of a markdown list."
}
