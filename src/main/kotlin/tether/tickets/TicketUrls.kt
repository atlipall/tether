package tether.tickets

import java.net.URI

/** Turns a ticket url into a bare [Ticket], for `track_ticket` given a url Tether hasn't seen in a tool result. */
object TicketUrls {
    /** A bare ticket for [url]: tracker from the host, id from the path; null when [url] isn't an http(s) url with a path. */
    fun bare(url: String): Ticket? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("http", "https")) return null
        val host = uri.host?.lowercase() ?: return null
        val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
        if (segments.isEmpty()) return null
        val (key, display) = when {
            host.endsWith("clickup.com") -> TicketKey("clickup", segments.last()).let { it to it.id }
            host == "linear.app" -> segments.indexOf("issue").takeIf { it >= 0 }?.let { segments.getOrNull(it + 1) }?.let { TicketKey("linear", it) to it } ?: return null
            host.endsWith("atlassian.net") -> TicketKey("jira", segments.last()).let { it to it.id }
            host == "github.com" && segments.size >= 4 -> TicketKey("github", "${segments[0]}/${segments[1]}#${segments[3]}") to "#${segments[3]}"
            else -> TicketKey(host, segments.last()).let { it to it.id }
        }
        return Ticket(key, title = null, url = url.trim(), displayId = display)
    }
}
