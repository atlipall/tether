package tether.ui

import tether.cli.ContextUsage
import java.util.concurrent.CancellationException
import tether.cli.ModelChoice
import tether.cli.SlashCommand
import tether.cli.arr
import tether.cli.bool
import tether.cli.long
import tether.cli.obj
import tether.cli.optionalString
import tether.cli.parseJsonObject
import tether.cli.str
import tether.git.PullRequest
import tether.ide.BranchGuard
import tether.ide.ClaudeSignIn
import tether.ide.CheckoutDiff
import tether.ide.FileFinder
import tether.ide.FileLinker
import tether.ide.Mention
import tether.ide.ResolvedPath
import tether.ide.TetherTarget
import tether.context.AttachedFiles
import tether.image.Attachment
import tether.image.FileAttachment
import tether.image.ImageAttachment
import tether.image.Image
import tether.image.Images
import tether.image.PendingAttachments
import tether.image.Prepared
import tether.image.Uploads
import tether.context.ContextNotes
import tether.settings.TetherSettings
import tether.session.Activity
import tether.session.BackgroundProcess
import tether.session.Agent
import tether.session.BranchBar
import tether.session.Chat
import tether.session.Chats
import tether.session.ChatItem
import tether.session.Choice
import tether.session.FileDiff
import tether.session.HeldMessage
import tether.session.PermissionDecision
import tether.session.ProblemAction
import tether.session.QuestionAnswer
import tether.session.QueuedMessage
import tether.session.RemoteControl
import tether.session.SessionState
import tether.session.SessionView
import tether.session.toJson
import tether.skills.Skill
import tether.skills.SkillAction
import tether.skills.SkillActions
import tether.skills.SkillCatalog
import tether.tickets.ShowTicketsTool
import tether.tickets.ShownTicket
import tether.tickets.TicketHub
import tether.tickets.TicketKey
import tether.tickets.TicketMessages
import tether.tickets.TicketStatus
import tether.tickets.TicketStore
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.TextTransferable
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.io.File
import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Connects one chat page to one [Chat]: web-view messages in, chat updates out. */
class ChatBridge(
    private val project: Project,
    private val chat: Chat,
    private val post: (String) -> Unit,
) : SessionView {
    private val linker get() = FileLinker.getInstance(project)
    private val session get() = chat.session
    private val branches get() = BranchGuard.getInstance(project)

    /** Spell checking and word hints for the message being typed. */
    private val composerAssist = ComposerAssist(project, post)
    @Volatile private var unsubscribe: (() -> Unit)? = null

    /** Stops the ticket-store subscription that keeps the page's ticket strip current. */
    @Volatile private var ticketWatch: (() -> Unit)? = null

    /** The session id whose tickets the page was last sent, so [state] can send them again once a new chat gets one. */
    @Volatile private var ticketsSession: String? = null

    /** Runs image work (decoding, scaling, reading files) off the EDT. Tests make it synchronous. */
    internal var offEdt: (() -> Unit) -> Unit = { task -> IMAGE_EXECUTOR.execute { task() } }

    /** Resolves the paths a reply mentions off the EDT, apart from image work so neither waits behind the other. Tests make it synchronous. */
    internal var pathsOffEdt: (() -> Unit) -> Unit = { task -> PATH_EXECUTOR.execute { task() } }

    /** Validates and downscales image bytes. Tests replace it. */
    internal var preparer: (ByteArray) -> Prepared = { Images.prepare(it) }

    /** Display copy of a local image for the page (see [FileLinker.localImage]). Tests replace it. */
    internal var localImage: (String, String?) -> String? = { path, cwd -> linker.localImage(path, cwd) }

    /** Brings results back to the EDT. Tests make it synchronous. */
    internal var onEdt: (() -> Unit) -> Unit = { task -> ApplicationManager.getApplication().invokeLater({ task() }, project.disposed) }

    /** Puts what a Copy button copies on the system clipboard. Tests replace it. */
    internal var copyToClipboard: (Transferable) -> Unit = { CopyPasteManager.getInstance().setContents(it) }

    /** Opens a file in the editor, as a file link does. Tests replace it. */
    internal var openInEditor: (VirtualFile) -> Unit = { OpenFileDescriptor(project, it).navigate(true) }

    /** Signs Claude Code in again from the chat's folder (see [ClaudeSignIn]). Tests replace it. */
    internal var signIn: (Chat) -> Unit = { chat ->
        ClaudeSignIn.start(project, chat.session.cwd) { chat.session.notice(it, isError = false) }
    }

    /** Opens the checkout's changes (see [CheckoutDiff]). Tests replace it. */
    internal var showChanges: (Chat) -> Unit = { CheckoutDiff.show(project, it) }

    /** Opens a turn's file diffs at the [Int]th (see [FileLinker.showTurnDiffs]). Tests replace it. */
    internal var showTurnDiffs: (List<FileDiff>, Int) -> Unit = { diffs, index -> linker.showTurnDiffs(diffs, index) }

    /** Opens all of a turn's files in the changes browser (see [FileLinker.showTurnChanges]). Tests replace it. */
    internal var showTurnChanges: (List<FileDiff>) -> Unit = { linker.showTurnChanges(it) }

    /** Shows the IDE file chooser for files and folders and calls back with the chosen ones (EDT). Tests replace it. */
    internal var chooseFiles: ((List<VirtualFile>) -> Unit) -> Unit = { done ->
        val descriptor = FileChooserDescriptorFactory.createAllButJarContentsDescriptor().withTitle("Attach Files")
        FileChooser.chooseFiles(descriptor, project, null) { files -> done(files) }
    }

    /** The skills the chat's checkout sees (see [SkillCatalog.list]); read off the EDT. Tests replace it. */
    internal var readSkills: (Path) -> List<Skill> = { SkillCatalog.forUser().list(it) }

    /** What the Skills popover's buttons do. Tests replace it. */
    internal var skillActions = SkillActions(project)

    /** The skills last sent to the page, by id: a page's request names one of these, never a path of its own. EDT only. */
    private var listedSkills: Map<String, Skill> = emptyMap()

    private val uploads = Uploads()
    /** Ids whose bytes are being prepared off the EDT; a `detach` (or a page reload) removes one so its result is dropped. EDT only. */
    private val preparing = HashSet<String>()
    private var pickSeq = 0

    /** EDT only. */
    fun handle(json: String) {
        val msg = parseJsonObject(json) ?: return
        if (composerAssist.handle(msg)) return
        when (msg.str("type")) {
            "ready" -> {
                post(Theme.message())
                post(historyMessage(chat.promptHistory.entries()))
                if (unsubscribe == null) unsubscribe = chat.promptHistory.subscribe { post(historyMessage(it)) }
                postTickets()
                if (ticketWatch == null) ticketWatch = TicketStore.getInstance(project).subscribe { postTickets() }
                dropUnfinishedUploads()
                chat.attach(this)
                restoreComposer()
            }
            "send" -> {
                val text = msg.str("text").orEmpty()
                val attachments = chat.attachments.take(strings(msg["attachments"]))
                if (text.isBlank() && attachments.isEmpty()) return
                chat.unsentText = ""
                remember(text)
                chat.send(text, attachments)
                branches.refresh()
            }
            "attachStart" -> {
                val id = msg.str("id")?.takeIf(ID::matches) ?: return
                val name = displayName(msg.str("name"))
                val size = msg.long("size") ?: 0
                when {
                    slotsUsed() >= Images.MAX_PER_MESSAGE -> refuse(id, tooManyImages(name))
                    size > Images.MAX_INPUT_BYTES -> refuse(id, "Couldn't attach $name: it is larger than 20 MB.")
                    else -> uploads.start(id, name)
                }
            }
            "attachChunk" -> {
                val id = msg.str("id") ?: return
                if (uploads.has(id) && !uploads.chunk(id, msg.str("data").orEmpty())) {
                    refuse(id, "Couldn't attach the image: it is larger than 20 MB or could not be read.")
                }
            }
            "attachEnd" -> {
                val id = msg.str("id") ?: return
                val (name, bytes) = uploads.finish(id) ?: return
                prepare(id, name) { bytes }
            }
            "unsentText" -> msg.str("text")?.let { chat.unsentText = it.takeIf { text -> text.length <= MAX_UNSENT_CHARS }.orEmpty() }
            "detach" -> msg.str("id")?.let { id ->
                uploads.cancel(id)
                preparing.remove(id)
                chat.attachments.remove(id)
            }
            "pickFiles" -> chooseFiles { files -> files.forEach(::attachPicked) }
            "permission" -> {
                val requestId = msg.str("requestId") ?: return
                val decision = msg.str("optionId")?.let(PermissionDecision::Option) ?: when (msg.str("decision")) {
                    "allow" -> PermissionDecision.Allow
                    "allowSession" -> PermissionDecision.AllowForSession
                    else -> PermissionDecision.Deny(msg.str("message") ?: "The user denied this action.")
                }
                session.respond(requestId, decision)
            }
            "answer" -> {
                val requestId = msg.str("requestId") ?: return
                val answers = questionAnswers(msg["answers"]) ?: return session.answerFailed(requestId)
                session.answer(requestId, answers)
            }
            "skipQuestion" -> {
                val requestId = msg.str("requestId") ?: return
                if (session.pendingQuestions(requestId) != null) session.respond(requestId, PermissionDecision.Deny("The user skipped the question."))
            }
            "setMode" -> msg.str("mode")?.let(session::setMode)
            "setAgent" -> msg.str("agent")?.let(chat::selectAgent)
            "setModel" -> msg.str("model")?.takeIf { it.isNotBlank() }?.let(chat::setModel)
            "setEffort" -> msg.str("effort")?.takeIf { it.isNotBlank() }?.let(chat::setEffort)
            "interrupt" -> chat.interrupt()
            "pause" -> chat.pause()
            "resume" -> chat.resume()
            "remoteControl" -> msg.bool("on")?.let(chat::setRemoteControl)
            "stopTask" -> msg.str("id")?.takeIf(TASK_ID::matches)?.let(session::stopTask)
            "queueSendNow" -> msg.str("id")?.let(session::sendNow)
            "queueEdit" -> msg.str("id")?.let(chat::editQueued)
            "queueRemove" -> msg.str("id")?.let(session::unqueue)
            "heldSend" -> msg.str("id")?.let { Chats.getInstance(project).sendHeld(chat, it) }
            "heldDiscard" -> msg.str("id")?.let(chat::discardHeld)
            "showChat" -> msg.str("id")?.let { id -> Chats.getInstance(project).byRef(id)?.let { ChatTabs.find(project)?.select(it) } }
            "restart" -> session.restart()
            "problemAction" -> when (ProblemAction.entries.firstOrNull { it.id == msg.str("action") }) {
                ProblemAction.RETRY -> session.retry()
                ProblemAction.SIGN_IN -> signIn(chat)
                null -> Unit
            }
            "openFile" -> msg.str("target")?.let { linker.open(it, msg.long("line")?.toInt()) }
            "showChanges" -> showChanges(chat)
            "switchBranch" -> branches.switch(chat)
            "dismissBranchBar" -> branches.dismiss(chat)
            "revertTo" -> msg.str("id")?.let(chat::revertTo)
            "openDiff" -> msg.str("toolUseId")?.let { id -> session.diffFor(id)?.let(linker::showDiff) }
            "openTurnDiff" -> turnDiffs(msg)?.let { diffs ->
                val index = msg.long("index")?.toInt() ?: 0
                if (index in diffs.indices) showTurnDiffs(diffs, index) else session.notice(TURN_TOO_OLD, isError = false)
            }
            "openTurnChanges" -> turnDiffs(msg)?.let(showTurnChanges)
            "copy" -> post(copiedMessage(msg.long("reqId") ?: 0, copy(msg)))
            "ticketAdd", "ticketRemove", "ticketStatus" -> ticketRequest(msg)
            "ticketView" -> showTicketCards(msg.bool("cards") == true)
            "ticketAddShown" -> addShownTicket(msg)
            "switchChat" -> msg.str("name")?.let { name -> chats().firstOrNull { it.title == name } }?.let { ChatTabs.find(project)?.select(it) }
            "openUrl" -> msg.str("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let(BrowserUtil::browse)
            "findFiles" -> findFiles(msg.long("reqId") ?: 0, msg.str("query").orEmpty().take(MAX_FILE_QUERY))
            "resolvePaths" -> resolvePaths(msg.long("reqId") ?: 0, msg.arr("candidates").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.distinct().take(MAX_PATH_CANDIDATES))
            "openImage" -> openImage(msg)
            "listSkills" -> listSkills(msg.long("reqId") ?: 0)
            "openSkill" -> listedSkill(msg)?.let { localFile(it.file)?.let(openInEditor) }
            "skillAction" -> listedSkill(msg)?.let { skillAction(it, SkillAction.of(msg.str("action"))) }
            "newSkill" -> skillActions.create(Path.of(chat.cwd))
            "resolveImages" -> resolveImages(msg.long("reqId") ?: 0, strings(msg["paths"]).distinct().take(MAX_IMAGE_PATHS))
        }
    }

    /**
     * Opens the image the page's `openImage` names in the editor: image `index` of user message `item` (the file
     * written when it was attached), image `index` of tool call `tool` (see [toolImageFile]), or the markdown image at
     * `path` (found as [FileLinker.imageFileAt] finds it). Files are found, written and refreshed off the EDT; nothing
     * opens when the image has no file or its path is refused.
     */
    private fun openImage(msg: JsonObject) {
        val index = msg.long("index")?.toInt() ?: 0
        val cwd = chat.cwd
        val item = msg.str("item")
        val tool = msg.str("tool")
        val path = msg.str("path")
        val find: () -> VirtualFile? = when {
            item != null -> session.imageFile(item, index)?.let { file -> { localFile(Path.of(file)) } } ?: return
            tool != null -> session.toolCall(tool)?.let { call -> { toolImageFile(call, index, cwd) } } ?: return
            path != null -> { { linker.imageFileAt(path, cwd) } }
            else -> return
        }
        pathsOffEdt {
            val file = find()
            if (file != null) onEdt { openInEditor(file) }
        }
    }

    /**
     * Image [index] of tool call [call] as a file: the file the tool read when its path passes [FileLinker.imageFileAt]
     * (the path comes from the agent, so it is held to the same rules as a reply's image), else a copy of the image
     * written once to the chat's [Chat.imageFiles]. Off the EDT.
     */
    private fun toolImageFile(call: ChatItem.ToolCall, index: Int, cwd: String?): VirtualFile? {
        val src = call.images.getOrNull(index) ?: return null
        call.filePath?.let { linker.imageFileAt(it, cwd) }?.let { return it }
        val image = Image.fromDataUrl(src) ?: return null
        return chat.imageFiles.write("image", image.type, image.bytes, key = "tool:${call.id}:$index")?.let(::localFile)
    }

    /** The local file at [path], refreshed into the VFS. Off the EDT. */
    private fun localFile(path: Path): VirtualFile? = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)

    /** Forgets uploads and preparations a previous page started: a (re)loaded page has no tiles waiting for them. */
    private fun dropUnfinishedUploads() {
        uploads.clear()
        preparing.clear()
    }

    /** Gives a (re)loaded page the chat's waiting attachments and unsent text, so a reload loses neither. */
    private fun restoreComposer() {
        chat.attachments.all().forEach { post(attachmentMessage(it)) }
        chat.unsentText.takeIf { it.isNotEmpty() }?.let { text ->
            post(buildJsonObject {
                put("type", "unsentText")
                put("text", text)
            }.toString())
        }
    }

    /** Adds [text] to the input history, unless it is blank (history keeps text only) or the chat is dead ([Chat.send] ignores it). */
    private fun remember(text: String) {
        if (session.state != SessionState.DEAD && text.isNotBlank()) chat.promptHistory.add(text)
    }

    /**
     * Answers request [reqId] with the local images at [paths], read off the EDT. A path that can't be read is left
     * out, so the page shows its alt text while the others are still answered; the answer goes out even when a
     * cancellation is being rethrown.
     */
    private fun resolveImages(reqId: Long, paths: List<String>) {
        val cwd = chat.cwd
        offEdt {
            val found = ArrayList<Pair<String, String>>()
            try {
                for (path in paths) {
                    try {
                        localImage(path, cwd)?.let { found += path to it }
                    } catch (e: Throwable) {
                        if (e is ControlFlowException) throw e
                    }
                }
            } finally {
                onEdt { post(imagesMessage(reqId, found)) }
            }
        }
    }

    /** Image slots taken: images waiting, and those still being uploaded or prepared. */
    private fun slotsUsed() = chat.attachments.imageCount + uploads.count + preparing.size

    /** Attaches a file or folder from the 📎 picker (see [attachFileOrPath]). */
    private fun attachPicked(file: VirtualFile) = attachFileOrPath(file.name, file.path, !file.isDirectory) {
        if (file.length > Images.MAX_INPUT_BYTES) null else VfsUtilCore.loadBytes(file)
    }

    /**
     * Attaches the file or folder [fileName] at [path]: a file ([isFile]) with an image's name as a picture, its bytes
     * read by [read] off the EDT (null when over 20 MB); anything else by its path.
     */
    private fun attachFileOrPath(fileName: String, path: String, isFile: Boolean, read: () -> ByteArray?) {
        if (isFile && Images.isImageName(fileName)) attachLocal(fileName, read) else attachReference(fileName, path)
    }

    /**
     * Attaches the file or folder at [path] by reference (see [FileAttachment]): its tile shows at once, as nothing is
     * read. One already waiting is not added twice; one the message has no room for, or whose path can't be passed on
     * exactly, is refused with a notice.
     */
    private fun attachReference(fileName: String, path: String) {
        if (chat.attachments.hasFile(path)) return
        val name = displayName(fileName)
        if (!AttachedFiles.canQuote(path)) return chat.notice("Couldn't attach $name: its path has characters that can't be passed on.")
        val attachment = FileAttachment("k${++pickSeq}", name, path)
        if (chat.attachments.add(attachment)) post(attachmentMessage(attachment))
        else chat.notice("Couldn't attach $name: at most ${PendingAttachments.MAX_FILES} files per message.")
    }

    /** Whether files dropped on the panel are taken: not once the chat is dead, as the page's message box is then disabled. */
    fun acceptsDrops(): Boolean = session.state != SessionState.DEAD

    /**
     * Attaches files and folders dropped on the panel from outside the page (Finder, the Project view), as the 📎
     * picker does. One that no longer exists is refused with a notice and no tile. Ignored when [acceptsDrops] is
     * false. EDT only.
     */
    fun attachDropped(files: List<File>) {
        if (!acceptsDrops()) return
        for (file in files) {
            if (file.exists()) attachFileOrPath(file.name, file.absolutePath, file.isFile) { readCapped(file) }
            else chat.notice("Couldn't attach ${displayName(file.name)}: it no longer exists.")
        }
    }

    /** Tells the page whether files are being dragged over the panel, so it can show where they will land. */
    fun dropHover(active: Boolean) = post(buildJsonObject {
        put("type", "dropTarget")
        put("active", active)
    }.toString())

    /**
     * The file's bytes, or null when it holds more than [Images.MAX_INPUT_BYTES]. Reads at most one byte past the cap,
     * so a file that grows after it was dropped can't be read in full.
     */
    private fun readCapped(file: File): ByteArray? =
        file.inputStream().use { it.readNBytes(Images.MAX_INPUT_BYTES + 1) }.takeIf { it.size <= Images.MAX_INPUT_BYTES }

    /**
     * Shows a loading tile for a local file and prepares its bytes ([read], off the EDT; null when over 20 MB), or
     * refuses it with a notice when the message already has its fill of images.
     */
    private fun attachLocal(fileName: String, read: () -> ByteArray?) {
        val id = "k${++pickSeq}"
        val name = displayName(fileName)
        if (slotsUsed() >= Images.MAX_PER_MESSAGE) {
            chat.notice(tooManyImages(name))
            return
        }
        post(buildJsonObject {
            put("type", "attachment")
            put("id", id)
            put("name", name)
            put("loading", true)
        }.toString())
        prepare(id, name, read)
    }

    /**
     * Validates and (if needed) downscales the bytes off the EDT, makes its thumbnail (from a display copy) and writes
     * the image to the chat's [Chat.imageFiles]; then adds the attachment and shows its thumbnail, or refuses it with a
     * notice. [read] runs off the EDT; null
     * means the file is larger than 20 MB.
     */
    private fun prepare(id: String, name: String, read: () -> ByteArray?) {
        preparing += id
        offEdt {
            var thumb = ""
            var file = ""
            val outcome = try {
                val bytes = read()
                if (bytes == null) {
                    Prepared.Rejected("it is larger than 20 MB")
                } else {
                    val prepared = preparer(bytes)
                    if (prepared is Prepared.Ok) {
                        val display = Images.preview(prepared.image.bytes)
                        thumb = Images.preview((display ?: prepared.image).bytes, Images.THUMB_EDGE, Images.THUMB_BYTES)?.dataUrl().orEmpty()
                        file = chat.imageFiles.write(name, prepared.image.type, prepared.image.bytes)?.toString().orEmpty()
                    }
                    prepared
                }
            } catch (e: Throwable) {
                if (e is ControlFlowException) {
                    onEdt { if (preparing.remove(id)) refuse(id, "Couldn't attach $name: cancelled.") }
                    throw e
                }
                Prepared.Rejected(if (e is OutOfMemoryError) "the image is too large to process" else Images.UNREADABLE)
            }
            onEdt {
                if (!preparing.remove(id)) return@onEdt
                when (outcome) {
                    is Prepared.Rejected -> refuse(id, "Couldn't attach $name: ${outcome.reason}.")
                    is Prepared.Ok -> ImageAttachment(id, name, outcome.image, thumb, file).let { attachment ->
                        if (chat.attachments.add(attachment)) post(attachmentMessage(attachment))
                        else refuse(id, tooManyImages(name))
                    }
                }
            }
        }
    }

    private fun tooManyImages(name: String) = "Couldn't attach $name: at most ${Images.MAX_PER_MESSAGE} images per message."

    /** Tells the page the attachment is gone and the chat why. */
    private fun refuse(id: String, notice: String) {
        uploads.cancel(id)
        chat.notice(notice)
        post(buildJsonObject {
            put("type", "attachment")
            put("id", id)
            put("failed", true)
        }.toString())
    }

    /** Shows [attachment] in the page's tray: an image by its thumbnail, a file reference by its name and path. */
    private fun attachmentMessage(attachment: Attachment) = buildJsonObject {
        put("type", "attachment")
        put("id", attachment.id)
        put("name", attachment.name)
        when (attachment) {
            is ImageAttachment -> put("thumb", attachment.thumb)
            is FileAttachment -> put("path", attachment.path)
        }
    }.toString()

    /** Stops history updates and drops abandoned uploads and in-flight preparations, which go with the page. Called when the page goes away. */
    fun dispose() {
        unsubscribe?.invoke()
        unsubscribe = null
        ticketWatch?.invoke()
        ticketWatch = null
        uploads.clear()
        preparing.clear()
    }

    /** One `reset` message, then `items` messages, each at most [BATCH_CHARS] long (images make items large). */
    override fun reset(items: List<ChatItem>) {
        val batches = batches(items.map { it.toJson() }, BATCH_CHARS)
        post(buildJsonObject {
            put("type", "reset")
            put("items", JsonArray(batches.firstOrNull().orEmpty()))
        }.toString())
        for (batch in batches.drop(1)) post(buildJsonObject {
            put("type", "items")
            put("items", JsonArray(batch))
        }.toString())
    }

    override fun item(item: ChatItem) = post(buildJsonObject {
        put("type", "item")
        put("item", item.toJson())
    }.toString())

    override fun state(state: SessionState, mode: String?) {
        post(buildJsonObject {
            put("type", "state")
            put("state", state.name)

            put("mode", mode)
        }.toString())
        if (chat.session.sessionId != ticketsSession) postTickets()
    }

    /** The user added, removed or set the status of a ticket in this chat's strip. */
    private fun ticketRequest(msg: JsonObject) {
        val session = chat.session.sessionId ?: return
        val key = msg.str("key")?.let(TicketKey::parse) ?: return
        val store = TicketStore.getInstance(project)
        when (msg.str("type")) {
            "ticketAdd" -> store.add(session, key)
            "ticketRemove" -> store.remove(session, key)
            "ticketStatus" -> msg.str("status")?.let(TicketStatus::parse)?.let { store.setStatus(session, key, it) }
        }
    }

    /**
     * The user pressed Add to List on a card `show_tickets` drew: tracks the ticket as Queued in this chat and asks Claude to
     * assign it to the user, queued behind any turn in progress. Ignored while tickets are off or before the chat has a
     * session.
     */
    private fun addShownTicket(msg: JsonObject) {
        if (!TicketHub.enabled()) return
        val session = chat.session.sessionId ?: return
        val tracker = msg.optionalString("tracker") ?: return
        val ticket = msg.obj("ticket")?.let { ShownTicket.from(it, tracker) } ?: return
        if (TicketStore.getInstance(project).addShown(session, ticket)) chat.send(ShowTicketsTool.assignRequest(ticket))
    }

    /** Remembers whether ticket strips show cards and, when that changed, redraws every open project's chats to match. */
    private fun showTicketCards(cards: Boolean) {
        val settings = TetherSettings.getInstance().state
        if (settings.ticketCards == cards) return
        settings.ticketCards = cards
        ProjectManager.getInstance().openProjects.forEach { TicketStore.getInstance(it).refresh() }
    }

    /**
     * Sends the page this chat's tickets and remembers the session they were for, or [TicketMessages.off] while tickets
     * are off in the settings. A chat without a session yet has none; the page keeps the strip hidden until the first
     * snapshot. Any thread.
     */
    private fun postTickets() {
        val session = chat.session.sessionId ?: return
        ticketsSession = session
        if (!TicketHub.enabled()) return post(TicketMessages.off().toString())
        val hub = TicketHub.getInstance(project)
        val store = TicketStore.getInstance(project)
        val shown = store.read { book -> book.view(session).let { it.tracked + it.seen } }
        val agents = shown.associate { it.key to hub.agents(it, session) }
        val json = store.read { book ->
            TicketMessages.snapshot(
                book.view(session),
                parentOf = book::ticket,
                others = { key ->
                    book.holders(key).filter { it != session }.mapNotNull { other ->
                        hub.chatFor(other)?.let { TicketMessages.Other(it.title, File(it.cwd).name, book.current(other)?.key == key, hub.activity(it)) }
                    }
                },
                lastBy = hub::chatName,
                self = session,
                cards = TetherSettings.getInstance().state.ticketCards,
                agentsOf = { t -> agents[t.key].orEmpty() },
            )
        }
        post(json.toString())
    }

    /** Every chat open in the project. */
    private fun chats() = Chats.getInstance(project).all()

    override fun modes(modes: List<Choice>) = post(buildJsonObject {
        put("type", "modes")
        put("modes", JsonArray(modes.map { it.toJson() }))
    }.toString())

    override fun agent(agents: List<Agent>, selected: Agent, locked: Boolean, canMessage: Boolean) = post(buildJsonObject {
        put("type", "agent")
        put("agents", JsonArray(agents.map { Choice(it.id, it.name).toJson() }))
        put("selected", selected.id)
        put("locked", locked)
        put("canMessage", canMessage)
    }.toString())

    override fun activity(activity: Activity?) = post(activityMessage(activity))

    override fun context(usage: ContextUsage) = post(usageMessage(usage))

    override fun model(choice: ModelChoice) = post(modelMessage(choice))

    override fun suggestion(text: String) = post(buildJsonObject {
        put("type", "suggestion")
        put("text", text)
    }.toString())

    override fun processes(processes: List<BackgroundProcess>) = post(processesMessage(processes))

    override fun remoteControl(state: RemoteControl) = post(remoteControlMessage(state))

    /** `{type:"pause", pausable, paused}`: whether the activity strip offers Pause, and whether the chat shows Resume. */
    override fun pause(pausable: Boolean, paused: Boolean) = post(buildJsonObject {
        put("type", "pause")
        put("pausable", pausable)
        put("paused", paused)
    }.toString())

    override fun queue(messages: List<QueuedMessage>) = post(buildJsonObject {
        put("type", "queue")
        put("items", JsonArray(messages.map { ChatItem.UserText(it.id, it.text, it.images, attached = it.attached).toJson() }))
    }.toString())

    override fun held(messages: List<HeldMessage>) = post(buildJsonObject {
        put("type", "held")
        putJsonArray("items") {
            for (m in messages) addJsonObject {
                put("id", m.id)
                putJsonObject("to") { put("id", m.to.id); put("name", m.to.name) }
                put("text", m.text)
            }
        }
    }.toString())

    override fun insert(text: String) = post(buildJsonObject {
        put("type", "insert")
        put("text", text)
    }.toString())

    override fun commands(commands: List<SlashCommand>) = post(commandsMessage(commands))

    override fun checkout(text: String) = post(buildJsonObject {
        put("type", "checkout")
        put("text", text)
    }.toString())

    override fun branchBar(bar: BranchBar?) = post(buildJsonObject {
        put("type", "branchBar")
        bar?.let {
            put("home", it.home)
            put("current", it.current)
            it.blocked?.let { reason -> put("blocked", reason) }
            put("switching", it.switching)
            it.error?.let { error -> put("error", error) }
        }
    }.toString())

    override fun branch(name: String?) = post(buildJsonObject {
        put("type", "branch")
        name?.let { put("name", it) }
    }.toString())

    override fun pullRequest(pr: PullRequest?) = post(buildJsonObject {
        put("type", "pullRequest")
        pr?.let {
            put("number", it.number)
            put("url", it.url)
            put("title", it.title)
            put("status", it.status.name.lowercase())
        }
    }.toString())

    /** `{ "<question>": { "labels": [..], "other": ".." } }`, or null if the shape is wrong anywhere (the session checks the content). */
    private fun questionAnswers(element: JsonElement?): Map<String, QuestionAnswer>? {
        val map = element as? JsonObject ?: return null
        val out = LinkedHashMap<String, QuestionAnswer>()
        for ((question, value) in map) {
            val a = value as? JsonObject ?: return null
            val labelsRaw = a["labels"] as? JsonArray ?: return null
            val labels = strings(labelsRaw)
            if (labels.size != labelsRaw.size) return null
            val otherRaw = a["other"]
            if (otherRaw != null && otherRaw !is JsonNull && a.str("other") == null) return null
            out[question] = QuestionAnswer(labels, a.str("other"))
        }
        return out
    }

    private fun strings(element: JsonElement?): List<String> =
        (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    private fun imagesMessage(reqId: Long, found: List<Pair<String, String>>) = buildJsonObject {
        put("type", "images")
        put("reqId", reqId)
        putJsonObject("images") { for ((path, url) in found) put(path, url) }
    }.toString()

    private fun historyMessage(entries: List<String>) = buildJsonObject {
        put("type", "history")
        put("entries", JsonArray(entries.map(::JsonPrimitive)))
    }.toString()

    /**
     * Answers the page with the skills the chat's checkout sees, read [pathsOffEdt], and keeps them so the page's
     * requests can name one. The page is always answered, with no skills when reading them fails.
     */
    private fun listSkills(reqId: Long) {
        val checkout = Path.of(chat.cwd)
        pathsOffEdt {
            val skills = try {
                readSkills(checkout)
            } catch (e: Exception) {
                if (e is ControlFlowException) throw e
                emptyList()
            }
            onEdt {
                listedSkills = skills.associateBy { it.file.toString() }
                post(skillsMessage(reqId, skills, SkillActions.revealLabel))
            }
        }
    }

    /** The listed skill the page's message names by its `id`; null for one it never got. */
    private fun listedSkill(msg: JsonObject): Skill? = msg.str("id")?.let(listedSkills::get)

    /** Runs the Skills popover's [action] on [skill]; an action the page shouldn't have sent does nothing. */
    private fun skillAction(skill: Skill, action: SkillAction?) {
        when (action) {
            SkillAction.REVEAL -> skillActions.reveal(skill)
            SkillAction.COPY_PATH -> copyToClipboard(StringSelection(skill.file.toString()))
            SkillAction.COPY_TO_OTHER -> skillActions.copyToOther(skill, Path.of(chat.cwd))
            SkillAction.DELETE -> skillActions.delete(skill)
            null -> Unit
        }
    }

    /**
     * Answers the page with the [candidates] that are files, resolved [pathsOffEdt] because a lookup that misses refreshes
     * the file system. The page is always answered, with what was found, even when the lookup fails.
     */
    private fun resolvePaths(reqId: Long, candidates: List<String>) {
        val cwd = chat.cwd
        pathsOffEdt {
            val found = LinkedHashMap<String, ResolvedPath>()
            try {
                for (candidate in candidates) linker.resolve(candidate, cwd)?.let { found[candidate] = it }
            } finally {
                onEdt { post(resolvedMessage(reqId, found)) }
            }
        }
    }

    /**
     * Answers request [reqId] with the project files matching [query] (see [FileFinder]), as this chat would mention
     * them. The search is a non-blocking read action on its own thread: a newer query from this page cancels it, and
     * a write action pauses it. A search that fails answers with no files, so the page never waits on it.
     */
    private fun findFiles(reqId: Long, query: String) {
        ReadAction.nonBlocking<List<Pair<String, String>>> {
            FileFinder.find(project, query, MAX_FOUND_FILES).map { TetherTarget.pathFor(project, chat, it) to it.name }
        }
            .coalesceBy(this, FIND_FILES)
            .expireWith(project)
            .finishOnUiThread(ModalityState.any()) { found -> post(filesMessage(reqId, found)) }
            .submit(FILE_SEARCH_EXECUTOR)
            .onError { error -> if (error !is CancellationException) onEdt { post(filesMessage(reqId, emptyList())) } }
    }

    /** `{type:"files", reqId, items:[{mention, name, folder}]}` for [found] (path to name), in order. */
    private fun filesMessage(reqId: Long, found: List<Pair<String, String>>) = buildJsonObject {
        put("type", "files")
        put("reqId", reqId)
        putJsonArray("items") {
            for ((path, name) in found) addJsonObject {
                put("mention", Mention.format(path, null, null))
                put("name", name)
                put("folder", path.substringBeforeLast('/', ""))
            }
        }
    }.toString()

    private fun resolvedMessage(reqId: Long, found: Map<String, ResolvedPath>) = buildJsonObject {
        put("type", "resolved")
        put("reqId", reqId)
        putJsonObject("paths") {
            for ((candidate, resolved) in found) put(candidate, buildJsonObject { put("target", resolved.target); put("line", resolved.line) })
        }
    }.toString()

    /**
     * Puts the `text` of a page's `copy` message on the clipboard, with its `html` form when that fits too; returns
     * whether it did, which it doesn't for text longer than [MAX_COPY_CHARS] or a clipboard that fails, so every
     * request gets an answer.
     */
    private fun copy(msg: JsonObject): Boolean {
        val text = msg.str("text")?.takeIf { it.length <= MAX_COPY_CHARS } ?: return false
        return try {
            val html = msg.str("html")?.takeIf { it.length <= MAX_COPY_CHARS }
            copyToClipboard(if (html != null) TextTransferable(html, text) else StringSelection(text))
            true
        } catch (e: Exception) {
            if (e is ControlFlowException) throw e
            false
        }
    }

    /** Tells the page whether the copy it asked for as [reqId] reached the clipboard. */
    private fun copiedMessage(reqId: Long, ok: Boolean) = buildJsonObject {
        put("type", "copied")
        put("reqId", reqId)
        put("ok", ok)
    }.toString()

    /** The diffs of the turn [msg] names, or null after saying the turn is too old to have them. */
    private fun turnDiffs(msg: JsonObject): List<FileDiff>? =
        msg.str("id")?.let(session::turnDiffs).orEmpty().ifEmpty { session.notice(TURN_TOO_OLD, isError = false); null }

    internal companion object {
        const val BATCH_CHARS = 2_000_000

        /** Longest unsent text kept; longer text keeps nothing, so what comes back is never a fragment or an older version. */
        const val MAX_UNSENT_CHARS = 100_000

        /** Longest text, or HTML, a Copy button may put on the clipboard; a longer copy is refused, a longer HTML form is left off. */
        const val MAX_COPY_CHARS = 2_000_000

        /** Most files offered for one `@` query. */
        const val MAX_FOUND_FILES = 30

        /** Longest `@` query searched for; a longer one is cut. */
        const val MAX_FILE_QUERY = 200

        /** Longest command description or hint sent to the page; the list shows one line of each. */
        const val MAX_COMMAND_TEXT = 200

        /** Characters of a skill's description the Skills popover gets; the row shows one line of it. */
        const val MAX_SKILL_DESCRIPTION = 300

        /**
         * `{type:"skills", reqId, revealLabel, items:[{id, name, description, scope, shadowed, editable, other}]}`: each
         * skill's `id` is what the page names it by, `editable` whether it may be deleted, `other` the scope Copy to…
         * copies it to (absent for a plugin's), and each description is one line, capped.
         */
        fun skillsMessage(reqId: Long, skills: List<Skill>, revealLabel: String): String = buildJsonObject {
            put("type", "skills")
            put("reqId", reqId)
            put("revealLabel", revealLabel)
            putJsonArray("items") {
                for (skill in skills) addJsonObject {
                    put("id", skill.file.toString())
                    put("name", skill.name)
                    put("description", skill.description.lines().joinToString(" ").take(MAX_SKILL_DESCRIPTION))
                    put("scope", skill.scope.id)
                    put("shadowed", skill.shadowed)
                    put("editable", skill.scope.editable)
                    skill.scope.other?.let { put("other", it.label) }
                }
            }
        }.toString()

        /** `{type:"commands", items:[{name, description, hint}]}`, each description on one line and capped. */
        fun commandsMessage(commands: List<SlashCommand>): String = buildJsonObject {
            put("type", "commands")
            putJsonArray("items") {
                for (command in commands) addJsonObject {
                    put("name", command.name)
                    put("description", ContextNotes.clean(command.description, MAX_COMMAND_TEXT))
                    put("hint", ContextNotes.clean(command.hint, MAX_COMMAND_TEXT))
                }
            }
        }.toString()

        /** Longest tool name shown in the strip. */
        const val MAX_TOOL_NAME = 40

        const val TURN_TOO_OLD = "That turn is too old: its changes are no longer kept."

        /**
         * `{type:"activity", phase, tool?}`; a null phase hides the strip. Background work alone shows no strip: it has
         * rows of its own above it. The tool name is cleaned like the editor-context names.
         */
        fun activityMessage(activity: Activity?): String = buildJsonObject {
            put("type", "activity")
            put("phase", when (activity) {
                null, is Activity.Agents -> null
                Activity.Starting -> "starting"
                Activity.Thinking -> "thinking"
                is Activity.Running -> "running"
                Activity.Writing -> "writing"
                Activity.Waiting -> "waiting"
            })
            if (activity is Activity.Running) put("tool", ContextNotes.clean(activity.tool, MAX_TOOL_NAME).ifEmpty { "tool" })
        }.toString()

        /** Longest background process description sent to the page. */
        const val MAX_PROCESS_TEXT = 200

        /** A task id the page may ask to stop: the CLI's ids are short and plain. */
        private val TASK_ID = Regex("[A-Za-z0-9_.-]{1,64}")

        /** `{type:"processes", processes:[{id, kind, description, startedAt}]}`: the rows above the activity strip. */
        fun processesMessage(processes: List<BackgroundProcess>): String = buildJsonObject {
            put("type", "processes")
            putJsonArray("processes") {
                for (p in processes) addJsonObject {
                    put("id", p.id)
                    put("kind", ContextNotes.clean(p.kind, MAX_TOOL_NAME).ifEmpty { "Task" })
                    put("description", ContextNotes.clean(p.description, MAX_PROCESS_TEXT))
                    put("startedAt", p.startedAt)
                }
            }
        }.toString()

        /** Longest category name shown in the context tooltip. */
        const val MAX_CATEGORY_NAME = 40
        /** Longest model name or description shown in the picker. */
        const val MAX_MODEL_TEXT = 60

        /**
         * The composer's model and effort pickers, with the chip's [ModelChoice.modelName]; it and the option names and
         * descriptions are cleaned like context category names.
         */
        fun modelMessage(choice: ModelChoice): String = buildJsonObject {
            put("type", "model")
            put("model", choice.model)
            put("modelName", ContextNotes.clean(choice.modelName, MAX_MODEL_TEXT).ifEmpty { choice.model })
            choice.effort?.let { put("effort", it) }
            putJsonArray("efforts") { choice.efforts.forEach { add(it) } }
            putJsonArray("options") {
                for (o in choice.options) addJsonObject {
                    put("value", o.value)
                    put("name", ContextNotes.clean(o.name, MAX_MODEL_TEXT).ifEmpty { o.value })
                    o.description?.let { ContextNotes.clean(it, MAX_MODEL_TEXT) }?.takeIf { it.isNotEmpty() }?.let { put("description", it) }
                }
            }
        }.toString()

        /** `{type:"remote", state}`: state is `off`, `starting`, `on`, `reconnecting` or `stopping`. */
        fun remoteControlMessage(state: RemoteControl): String = buildJsonObject {
            put("type", "remote")
            put("state", when (state) {
                RemoteControl.Off -> "off"
                RemoteControl.Starting -> "starting"
                is RemoteControl.On -> if (state.reconnecting) "reconnecting" else "on"
                is RemoteControl.Stopping -> "stopping"
            })
        }.toString()

        /** `{type:"usage", used, max, percent, autocompactAt?, categories:[{name, tokens}]}`; names are cleaned like tool names. */
        fun usageMessage(usage: ContextUsage): String = buildJsonObject {
            put("type", "usage")
            put("used", usage.used)
            put("max", usage.max)
            put("percent", usage.percent)
            usage.autocompactAt?.let { put("autocompactAt", it) }
            putJsonArray("categories") {
                for (c in usage.categories) {
                    val name = ContextNotes.clean(c.name, MAX_CATEGORY_NAME)
                    if (name.isNotEmpty()) addJsonObject {
                        put("name", name)
                        put("tokens", c.tokens)
                    }
                }
            }
        }.toString()

        /** All image work (decoding, scaling, reading files) runs here, one task at a time. */
        private val IMAGE_EXECUTOR = AppExecutorUtil.createBoundedApplicationPoolExecutor("Tether images", 1)
        /** Local images one reply may ask for at a time. */
        private val PATH_EXECUTOR = AppExecutorUtil.createBoundedApplicationPoolExecutor("Tether paths", 1)
        /** Runs `@` file searches, apart from [PATH_EXECUTOR] so a slow search never holds up link resolution. */
        private val FILE_SEARCH_EXECUTOR = AppExecutorUtil.createBoundedApplicationPoolExecutor("Tether file search", 1)
        /** Coalescing key: one page's newer file search cancels its older one. */
        private val FIND_FILES = Any()
        const val MAX_IMAGE_PATHS = 20
        const val MAX_PATH_CANDIDATES = 200

        /** Consecutive groups of [items] whose JSON adds up to at most [limit] characters; a larger item goes alone. */
        fun batches(items: List<JsonObject>, limit: Int): List<List<JsonObject>> {
            val out = mutableListOf<MutableList<JsonObject>>()
            var size = 0
            for (item in items) {
                val length = item.toString().length
                if (out.isEmpty() || size + length > limit) {
                    out += mutableListOf<JsonObject>()
                    size = 0
                }
                out.last() += item
                size += length
            }
            return out
        }

        private val ID = Regex("[A-Za-z0-9_-]{1,32}")

        /** A file name for notices: plain text, one line, at most 80 characters. */
        private fun displayName(raw: String?): String =
            raw?.replace(Regex("\\s+"), " ")?.trim()?.take(80)?.takeIf { it.isNotEmpty() } ?: "image"
    }
}
