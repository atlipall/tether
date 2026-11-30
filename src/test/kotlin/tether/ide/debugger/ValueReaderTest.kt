package tether.ide.debugger

import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueGroup
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XValuePresentation
import com.intellij.xdebugger.impl.ui.XDebuggerUIConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tether.ide.tools.Deadline
import tether.ide.tools.ToolUnavailable
import java.util.concurrent.atomic.AtomicBoolean

class ValueReaderTest {
    private class FakeValue(
        private val type: String?,
        private val text: String,
        private val answers: Boolean = true,
        private val kids: () -> List<Pair<String, XValue>> = { emptyList() },
    ) : XValue() {
        override fun computePresentation(node: XValueNode, place: XValuePlace) {
            if (answers) node.setPresentation(null, type, text, kids().isNotEmpty())
        }

        override fun computeChildren(node: XCompositeNode) = node.addChildren(childList(kids()), true)
    }

    /** Shows the debugger's "Collecting data…" placeholder at once, then [real], if any, from another thread. */
    private class CollectingValue(private val real: String?) : XValue() {
        override fun computePresentation(node: XValueNode, place: XValuePlace) {
            node.setPresentation(null, "Foo", XDebuggerUIConstants.getCollectingDataMessage(), false)
            if (real != null) Thread {
                Thread.sleep(100)
                node.setPresentation(null, "Foo", real, false)
            }.start()
        }
    }

    /** A string value rendered through the debugger's string renderer. */
    private class StringValue(private val text: String) : XValue() {
        override fun computePresentation(node: XValueNode, place: XValuePlace) = node.setPresentation(null, object : XValuePresentation() {
            override fun renderValue(renderer: XValueTextRenderer) = renderer.renderStringValue(text)
        }, false)
    }

    /** Never answers, and keeps the node it was handed so a test can ask whether the reader gave up on it. */
    private class SilentValue : XValue() {
        @Volatile var node: XValueNode? = null

        override fun computePresentation(node: XValueNode, place: XValuePlace) {
            this.node = node
        }
    }

    private class FakeFrame(private val list: () -> XValueChildrenList) : XStackFrame() {
        override fun computeChildren(node: XCompositeNode) = node.addChildren(list(), true)
    }

    private companion object {
        fun childList(kids: List<Pair<String, XValue>>) = XValueChildrenList().apply { kids.forEach { (name, value) -> add(name, value) } }
        fun frameOf(vararg kids: Pair<String, XValue>) = FakeFrame { childList(kids.toList()) }
    }

    private val user = FakeValue("Object", "{…}") { listOf("name" to FakeValue("string", "\"Ann\"")) }
    private val frame = frameOf("n" to FakeValue("number", "3"), "user" to user)

    private fun reader(perValueMs: Long = 1_000) = ValueReader(Deadline(5_000), perValueMs)

    @Test fun readsTheFramesVariablesWithoutOpeningThem() = assertEquals(
        Listing(listOf(Var("n", "number", "3", false), Var("user", "Object", "{…}", true))),
        reader().children(frame, 0))

    @Test fun opensChildrenToTheGivenDepth() = assertEquals(
        Listing(listOf(Var("name", "string", "\"Ann\"", false))),
        reader().children(frame, 1).vars[1].children)

    @Test fun aSelfReferencingValueStopsAtTheDepth() {
        lateinit var node: FakeValue
        node = FakeValue("Node", "{…}") { listOf("next" to node) }
        var levels = 0
        var current: Var? = reader().read(Entry("head", node, node), MAX_DEPTH)
        while (current?.children != null) {
            levels++
            current = current.children.vars.single()
        }
        assertEquals(MAX_DEPTH, levels)
    }

    @Test fun keepsAtMostMaxChildrenAndCountsTheRest() {
        val many = frameOf(*Array(MAX_CHILDREN + 10) { "v$it" to FakeValue("number", "$it") })
        val listing = reader().children(many, 0)
        assertEquals(MAX_CHILDREN, listing.vars.size)
        assertEquals(10, listing.more)
    }

    @Test fun aValueThatNeverAnswersIsMarkedWithoutHanging() {
        val started = System.nanoTime()
        val listing = reader(perValueMs = 100).children(frameOf("slow" to FakeValue("x", "x", answers = false)), 0)
        assertEquals(NO_ANSWER, listing.vars.single().value)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test fun groupsAreListedByNameBeforeValues() {
        val closure = object : XValueGroup("Closure") {
            override fun computeChildren(node: XCompositeNode) = node.addChildren(childList(listOf("y" to FakeValue("number", "2"))), true)
        }
        val withGroup = FakeFrame { childList(listOf("n" to FakeValue("number", "3"))).apply { addTopGroup(closure) } }
        assertEquals(
            listOf(Var("Closure", null, "", true, Listing(listOf(Var("y", "number", "2", false)))), Var("n", "number", "3", false)),
            reader().children(withGroup, 1).vars)
    }

    @Test fun findsANestedValueByPath() = assertEquals("name", reader().find(frame, "user.name").name)

    @Test fun aMissingPathPartIsNamed() {
        try {
            reader().find(frame, "user.age")
            fail("expected ToolUnavailable")
        } catch (e: ToolUnavailable) {
            assertEquals("No `age` in user.", e.message)
        }
    }

    @Test fun waitsPastTheCollectingDataPlaceholderForTheRealValue() {
        val value = CollectingValue("Foo@1 Ann")
        assertEquals(Var("user", "Foo", "Foo@1 Ann", false), reader().read(Entry("user", value, value), 0))
    }

    @Test fun aValueThatOnlyEverCollectsReadsAsThePlaceholderWithoutHanging() {
        val value = CollectingValue(null)
        val started = System.nanoTime()
        val read = reader(perValueMs = 200).read(Entry("user", value, value), 0)
        assertEquals(XDebuggerUIConstants.getCollectingDataMessage(), read.value)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test fun stopsWaitingOnceTheReadIsNoLongerValid() {
        val valid = AtomicBoolean(true)
        val silent = frameOf(*Array(10) { "v$it" to FakeValue("x", "x", answers = false) })
        Thread {
            Thread.sleep(150)
            valid.set(false)
        }.start()
        val started = System.nanoTime()
        ValueReader(Deadline(30_000), perValueMs = 1_000, stillValid = valid::get).children(silent, 0)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000)
    }

    @Test fun aNodeTheReaderGaveUpOnIsObsolete() {
        val value = SilentValue()
        reader(perValueMs = 100).read(Entry("slow", value, value), 0)
        assertTrue(value.node!!.isObsolete)
    }

    @Test fun aNodeIsObsoleteOnceTheReadIsNoLongerValid() {
        val valid = AtomicBoolean(true)
        val value = SilentValue()
        val thread = Thread { ValueReader(Deadline(30_000), perValueMs = 10_000, stillValid = valid::get).read(Entry("slow", value, value), 0) }
        thread.start()
        while (value.node == null) Thread.sleep(10)
        assertFalse(value.node!!.isObsolete)
        valid.set(false)
        assertTrue(value.node!!.isObsolete)
        thread.join(2_000)
        assertFalse(thread.isAlive)
    }

    @Test fun stringsAreQuotedAndEscapedOntoOneLine() {
        val value = StringValue("a\\b \"c\"\nd\re")
        assertEquals("\"a\\\\b \\\"c\\\"\\nd\\re\"", reader().read(Entry("s", value, value), 0).value)
    }
}
