package tether.image

/** Something waiting above the message box to go out with the next message, shown in the tray under [name]. */
sealed interface Attachment {
    val id: String
    val name: String
}

/**
 * An image: validated bytes for Claude, a small [thumb] for the tray and the sent message, as a `data:` URL ("" when
 * none could be made), and the [file] holding those bytes on disk, which opens in the editor once the message is sent
 * ("" when it couldn't be written).
 */
class ImageAttachment(
    override val id: String,
    override val name: String,
    val image: Image,
    val thumb: String,
    val file: String = "",
) : Attachment

/**
 * Any other file, or a folder, on this machine: only its absolute [path] goes to the agent, which reads what it needs
 * from disk itself, so nothing is loaded into the conversation until then.
 */
class FileAttachment(override val id: String, override val name: String, val path: String) : Attachment

/**
 * One chat's attachments for its next message, in the order they were added: at most [maxImages] images and
 * [maxFiles] file references. Not thread-safe: EDT only.
 */
class PendingAttachments(private val maxImages: Int = Images.MAX_PER_MESSAGE, private val maxFiles: Int = MAX_FILES) {
    private val items = LinkedHashMap<String, Attachment>()

    val size: Int get() = items.size

    /** How many of the waiting attachments are images. */
    val imageCount: Int get() = items.values.count { it is ImageAttachment }

    /** How many of the waiting attachments are file references. */
    val fileCount: Int get() = size - imageCount

    /** Whether a file reference to [path] is already waiting. */
    fun hasFile(path: String): Boolean = items.values.any { it is FileAttachment && it.path == path }

    /** False when [attachment]'s kind already has its fill waiting (see [maxImages] and [maxFiles]). */
    fun add(attachment: Attachment): Boolean {
        if (attachment.id !in items && isFull(attachment)) return false
        items[attachment.id] = attachment
        return true
    }

    private fun isFull(attachment: Attachment): Boolean = when (attachment) {
        is ImageAttachment -> imageCount >= maxImages
        is FileAttachment -> fileCount >= maxFiles
    }

    fun remove(id: String) {
        items.remove(id)
    }

    /** Removes and returns the attachments with these ids, in the given order; unknown ids are skipped. */
    fun take(ids: List<String>): List<Attachment> = ids.distinct().mapNotNull { items.remove(it) }

    fun clear() = items.clear()

    /** The waiting attachments, in the order they were added. */
    fun all(): List<Attachment> = items.values.toList()

    companion object {
        /** Most file references one message carries. */
        const val MAX_FILES = 20
    }
}
