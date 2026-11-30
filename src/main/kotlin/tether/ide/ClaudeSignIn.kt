package tether.ide

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.execution.CommandLineUtil
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.util.EnvironmentUtil
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import tether.cli.ClaudeBinary
import tether.settings.TetherSettings
import tether.ui.background
import java.awt.datatransfer.StringSelection

/**
 * Signs Claude Code in again by running `claude auth login` where the user can follow it: in a new tab of the IDE's
 * terminal, or, without the terminal plugin, by copying the command for the user to run. The running chat picks up
 * the new sign-in, so its message can then be sent again.
 */
object ClaudeSignIn {
    private const val TERMINAL_PLUGIN = "org.jetbrains.plugins.terminal"
    private const val TAB_NAME = "Claude Sign-In"
    private const val ARGS = "auth login"

    /**
     * Starts the sign-in in [cwd]. The claude binary is looked up off the EDT, as the shell environment can take a
     * moment to load; [notice] tells the chat when the command was copied instead.
     */
    fun start(project: Project, cwd: String, notice: (String) -> Unit) {
        background(project, {
            command(ClaudeBinary.find(TetherSettings.getInstance().state.claudePath.orEmpty(), EnvironmentUtil.getEnvironmentMap()))
        }, failed = "Couldn't start the Claude sign-in") { command ->
            if (!hasTerminal() || !TerminalTab.run(project, cwd, TAB_NAME, command)) copy(command, notice)
        }
    }

    /** The shell line that signs in with [binary], or with the `claude` on the shell's PATH when it wasn't found. */
    internal fun command(binary: String?): String = "${binary?.let(CommandLineUtil::posixQuote) ?: "claude"} $ARGS"

    private fun hasTerminal(): Boolean =
        PluginManagerCore.getPlugin(PluginId.getId(TERMINAL_PLUGIN))?.let { !PluginManagerCore.isDisabled(it.pluginId) } == true

    private fun copy(command: String, notice: (String) -> Unit) {
        CopyPasteManager.getInstance().setContents(StringSelection(command))
        notice("Copied “$command”. Run it in a terminal to sign in, then try again.")
    }
}

/**
 * The only code that touches the terminal plugin, so that nothing loads its classes when it is missing. It uses
 * [TerminalToolWindowManager.createShellWidget] although that is deprecated: its replacement lives in the terminal's
 * `intellij.terminal.frontend` content module, which a plugin that depends on the terminal the classic way can't load.
 * Should a later version drop it, [run] reports failure and the command is copied instead.
 */
@Suppress("DEPRECATION")
private object TerminalTab {
    private val log = logger<TerminalTab>()

    /** Opens a terminal tab named [name] in [cwd], brings it to the front and runs [command] in its shell; false if it couldn't. */
    fun run(project: Project, cwd: String, name: String, command: String): Boolean = try {
        TerminalToolWindowManager.getInstance(project).createShellWidget(cwd, name, true, true).sendCommandToExecute(command)
        true
    } catch (e: LinkageError) {
        log.warn("The terminal no longer offers createShellWidget; copying the sign-in command instead", e)
        false
    }
}
