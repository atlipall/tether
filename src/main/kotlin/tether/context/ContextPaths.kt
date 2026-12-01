package tether.context

import tether.follow.CheckoutMapper
import tether.follow.Placement
import tether.git.canonicalPath

object ContextPaths {
    /**
     * [file] as the chat working in [cwd] names it, comparing canonical paths. When the chat's folder is a checkout of
     * the project at [projectDir] and [file] lies in another checkout, the answer is the file's counterpart in the
     * chat's checkout, if [exists] says it is there. Otherwise it is [file] relative to the chat's folder. A chat whose
     * folder is a subfolder of a checkout (a subproject in a monorepo) names the checkout's files outside that subfolder
     * by their absolute path. Null when none of this applies, including a worktree file with no counterpart seen from
     * main (main does not own `.claude/worktrees`, as in v1's edit notes).
     *
     * A new worktree chat works in a predicted folder that git creates on the first message, from HEAD: until then a
     * main file's path relative to the chat folder's counterpart in main is the path it will have there, and a main
     * file outside that counterpart has no name yet (its absolute path would point the chat at main).
     */
    fun forChat(file: String, cwd: String, projectDir: String, exists: (String) -> Boolean): String? {
        val mapper = CheckoutMapper(projectDir)
        val path = canonicalPath(file)
        val dir = canonicalPath(cwd)
        val chat = (mapper.place(dir) as? Placement.Followable)?.checkout
            ?: return relativeTo(path, dir)
        val home = mapper.checkoutOf(path) ?: return relativeTo(path, dir)
        if (home == chat) return relativeTo(path, dir) ?: path
        if (home.isMain && !exists(chat.dir)) return relativeTo(path, mapper.counterpart(dir, chat, home) ?: home.dir)
        return mapper.counterpart(path, home, chat)?.takeIf(exists)?.let { relativeTo(it, dir) ?: it }
    }

    /**
     * [file] as the editor-context note names it: as [forChat] does, else by its absolute path when it lies outside
     * every checkout of the project at [projectDir] (a scratch file, a log, another repository), since Claude can read
     * it there. Null for a file in the project that the chat has no name for (one in another checkout with no
     * counterpart in the chat's, or any project file seen from a chat outside the project), so Claude is never
     * pointed at a checkout it doesn't work in.
     */
    fun forNote(file: String, cwd: String, projectDir: String, exists: (String) -> Boolean): String? =
        forChat(file, cwd, projectDir, exists)
            ?: canonicalPath(file).takeIf { CheckoutMapper(projectDir).checkoutOf(it) == null }

    private fun relativeTo(path: String, dir: String): String? =
        path.removePrefix(dir.trimEnd('/') + "/").takeIf { it != path && it.isNotEmpty() }
}
