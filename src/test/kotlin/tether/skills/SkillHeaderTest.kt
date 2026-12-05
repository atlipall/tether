package tether.skills

import org.junit.Assert.assertEquals
import org.junit.Test

class SkillHeaderTest {
    @Test fun plainValues() {
        assertEquals(SkillHeader("pdf", "Fill in PDF forms"), SkillHeader.parse("---\nname: pdf\ndescription: Fill in PDF forms\n---\n# PDF"))
    }

    @Test fun quotedValues() {
        assertEquals(
            SkillHeader("a", "Use when: \"quoted\" text"),
            SkillHeader.parse("---\nname: 'a'\ndescription: \"Use when: \\\"quoted\\\" text\"\n---\n"),
        )
        assertEquals("it's", SkillHeader.parse("---\ndescription: 'it''s'\n---\n").description)
    }

    @Test fun doubleQuotedEscapesAreUndoneInOnePass() {
        assertEquals("a\\n", SkillHeader.parse("---\ndescription: \"a\\\\n\"\n---\n").description)
        assertEquals("tab\there é", SkillHeader.parse("---\ndescription: \"tab\\there \\u00e9\"\n---\n").description)
        assertEquals("x", SkillHeader.parse("---\ndescription: \"x\" # a comment\n---\n").description)
    }

    @Test fun blocksKeepNestedIndentationAndParagraphs() {
        val literal = "---\ndescription: |\n  Steps:\n    - one\n---\n"
        assertEquals("Steps:\n  - one", SkillHeader.parse(literal).description)
        val folded = "---\ndescription: >\n  First\n  para\n\n  Second\n---\n"
        assertEquals("First para\nSecond", SkillHeader.parse(folded).description)
    }

    @Test fun foldedAndLiteralBlocks() {
        val folded = "---\ndescription: >\n  First line\n  second line\nname: x\n---\n"
        assertEquals(SkillHeader("x", "First line second line"), SkillHeader.parse(folded))
        val literal = "---\ndescription: |\n  One\n  Two\n---\n"
        assertEquals("One\nTwo", SkillHeader.parse(literal).description)
    }

    @Test fun aPlainValueContinuedOnIndentedLines() {
        assertEquals("Starts here and goes on", SkillHeader.parse("---\ndescription: Starts here\n  and goes on\n---\n").description)
    }

    @Test fun nestedKeysAreNotTopLevel() {
        val text = "---\nname: x\nmetadata:\n  description: nested\n---\n"
        assertEquals(SkillHeader("x", null), SkillHeader.parse(text))
    }

    @Test fun noFrontmatterOrAnUnclosedOneHasNothing() {
        assertEquals(SkillHeader(null, null), SkillHeader.parse("# Just markdown\nname: x"))
        assertEquals(SkillHeader(null, null), SkillHeader.parse("---\nname: x\n"))
        assertEquals(SkillHeader(null, null), SkillHeader.parse(""))
    }

    @Test fun blankValuesAreMissing() {
        assertEquals(SkillHeader(null, null), SkillHeader.parse("---\nname:\ndescription:   \n---\n"))
    }
}
