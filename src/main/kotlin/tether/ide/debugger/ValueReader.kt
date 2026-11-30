package tether.ide.debugger

import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.ui.SimpleTextAttributes
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueContainer
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import tether.ide.tools.Deadline
import tether.ide.tools.ToolUnavailable
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Icon

/** The most levels of nested values a tool opens. */
internal const val MAX_DEPTH = 3

/** The most children read from one frame, value or group. */
internal const val MAX_CHILDREN = 50

/** Shown in place of a value or listing the debugger did not produce in time. */
internal const val NO_ANSWER = "(the debugger did not answer)"

private const val PER_VALUE_MS = 5_000L

/** A value as the debugger's Variables view shows it; [children] is null when it was not opened. */
internal data class Var(val name: String, val type: String?, val value: String, val hasChildren: Boolean, val children: Listing? = null)

/** The children of a frame, value or group that were read, how many were left out, and the debugger's error, if any. */
internal data class Listing(val vars: List<Var>, val more: Int = 0, val error: String? = null)

/** A child before it is read; a group such as "Closure" has no [value]. */
internal class Entry(val name: String, val container: XValueContainer, val value: XValue?)

private class Entries(val entries: List<Entry>, val more: Int, val error: String?)

private class Shown(val type: String?, val value: String, val hasChildren: Boolean)

/**
 * Reads frames' and values' trees from the debugger, which answers through callbacks on its own threads. Each answer
 * is waited for at most [perValueMs], and never past [deadline], so one slow value can't use up a call; a value with no
 * answer reads as [NO_ANSWER]. Blocks the calling thread: call it off the EDT.
 */
internal class ValueReader(private val deadline: Deadline, private val perValueMs: Long = PER_VALUE_MS) {
    /** [container]'s children, each opened [depth] more levels (0: none opened). */
    fun children(container: XValueContainer, depth: Int): Listing {
        val listed = entries(container)
        return Listing(listed.entries.map { read(it, depth) }, listed.more, listed.error)
    }

    /** [entry]'s type and value, with its children opened [depth] levels (0: not opened). */
    fun read(entry: Entry, depth: Int): Var {
        val shown = entry.value?.let(::present) ?: Shown(null, "", hasChildren = true)
        val opened = if (depth > 0 && shown.hasChildren) children(entry.container, depth - 1) else null
        return Var(entry.name, shown.type, shown.value, shown.hasChildren, opened)
    }

    /**
     * The child [path] names below [container]: names joined by dots, such as `user.address`.
     *
     * @throws ToolUnavailable naming the first part that isn't there.
     */
    fun find(container: XValueContainer, path: String): Entry {
        var within = container
        var found: Entry? = null
        for (part in path.split('.')) {
            found = entries(within).entries.firstOrNull { it.name == part }
                ?: throw ToolUnavailable("No `$part` in ${found?.name ?: "the frame"}.")
            within = found.container
        }
        return found ?: throw ToolUnavailable("Give a path such as user.address.")
    }

    private fun entries(container: XValueContainer): Entries {
        val found = Collections.synchronizedList(mutableListOf<Entry>())
        val more = AtomicInteger()
        val done = CompletableFuture<String>()
        container.computeChildren(object : XCompositeNode {
            override fun addChildren(children: XValueChildrenList, last: Boolean) {
                children.topGroups.forEach { found += Entry(it.name, it, null) }
                for (i in 0 until children.size()) found += Entry(children.getName(i), children.getValue(i), children.getValue(i))
                children.bottomGroups.forEach { found += Entry(it.name, it, null) }
                if (last) done.complete("")
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun tooManyChildren(remaining: Int) {
                more.set(remaining)
                done.complete("")
            }

            override fun setAlreadySorted(alreadySorted: Boolean) = Unit

            override fun setErrorMessage(errorMessage: String) {
                done.complete(errorMessage)
            }

            override fun setErrorMessage(errorMessage: String, link: XDebuggerTreeNodeHyperlink?) {
                done.complete(errorMessage)
            }

            override fun setMessage(message: String, icon: Icon?, attributes: SimpleTextAttributes, link: XDebuggerTreeNodeHyperlink?) = Unit
        })
        val error = answer(done, NO_ANSWER).ifEmpty { null }
        val listed = synchronized(found) { found.toList() }
        return Entries(listed.take(MAX_CHILDREN), more.get() + (listed.size - MAX_CHILDREN).coerceAtLeast(0), error)
    }

    private fun present(value: XValue): Shown {
        val shown = CompletableFuture<Shown>()
        value.computePresentation(object : XValueNode {
            override fun setPresentation(icon: Icon?, type: String?, value: String, hasChildren: Boolean) {
                shown.complete(Shown(type, value, hasChildren))
            }

            override fun setPresentation(icon: Icon?, presentation: XValuePresentation, hasChildren: Boolean) {
                shown.complete(Shown(presentation.type, render(presentation), hasChildren))
            }

            override fun setFullValueEvaluator(fullValueEvaluator: XFullValueEvaluator) = Unit
        }, XValuePlace.TREE)
        return answer(shown, Shown(null, NO_ANSWER, hasChildren = false))
    }

    private fun render(presentation: XValuePresentation): String = buildString {
        presentation.renderValue(object : XValuePresentation.XValueTextRenderer {
            override fun renderValue(value: String) { append(value) }
            override fun renderStringValue(value: String) { append('"').append(value).append('"') }
            override fun renderNumericValue(value: String) { append(value) }
            override fun renderKeywordValue(value: String) { append(value) }
            override fun renderValue(value: String, key: TextAttributesKey) { append(value) }
            override fun renderStringValue(value: String, additionalSpecialCharsToHighlight: String?, maxLength: Int) { append('"').append(value).append('"') }
            override fun renderComment(comment: String) { append(' ').append(comment) }
            override fun renderSpecialSymbol(symbol: String) { append(symbol) }
            override fun renderError(error: String) { append(error) }
        })
    }

    /** [future]'s value, or [otherwise] when it has none within [perValueMs] or by the deadline. */
    private fun <T> answer(future: CompletableFuture<T>, otherwise: T): T =
        try {
            future.get(minOf(perValueMs, deadline.remainingMs()), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            otherwise
        }
}
