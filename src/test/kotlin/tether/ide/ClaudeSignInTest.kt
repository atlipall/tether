package tether.ide

import org.junit.Assert.assertEquals
import org.junit.Test

class ClaudeSignInTest {
    @Test fun signsInWithTheFoundBinary() =
        assertEquals("/Users/me/.local/bin/claude auth login", ClaudeSignIn.command("/Users/me/.local/bin/claude"))

    @Test fun fallsBackToTheClaudeOnPath() = assertEquals("claude auth login", ClaudeSignIn.command(null))
}
