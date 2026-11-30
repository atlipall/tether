package tether.ide.debugger

import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XValue
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueGroup
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tether.ide.tools.Deadline
import tether.ide.tools.ToolUnavailable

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
            current = current.children!!.vars.single()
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
}
