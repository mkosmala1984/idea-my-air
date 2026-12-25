package dev.myair.sessionview

import com.google.gson.JsonObject
import dev.myair.store.OnProblem
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * A session shown by My Air itself: its [SessionProcess] and its [SessionThread] kept in step. The [listener] is called
 * under the host's lock, in order, from the process's threads or the caller's, so it must hand its work over and not wait.
 */
class SessionHost(private val listener: Listener, private val onProblem: OnProblem) {
    interface Listener {
        fun changed(changes: List<ThreadChange>)
        fun requested(request: PermissionRequest)
        fun requestWithdrawn(id: String)

        /** At the start of every turn. Its session id is another one after `/clear`. */
        fun info(info: SessionInfo)

        /** The permission mode changed within a turn, such as by a permission allowed with its suggestion. */
        fun modeChanged(mode: String) {}
        fun ended(end: ProcessEnd)

        /** Claude told of the account's limits in a `rate_limit_event`, for [AccountLimits.event]. */
        fun limitsTold(line: JsonObject) {}
    }

    private val lock = Any()
    private val thread = SessionThread(onProblem)
    private var started: SessionProcess? = null

    /** The messages in [queued] with their images, by uuid. */
    private val waiting = LinkedHashMap<String, UserMessage>()

    /**
     * The images sent through this host, by the uuid of their message: a transcript gets the line some time after the page
     * shows the message, and joins messages taken up together into one.
     */
    private val sentImages = HashMap<String, List<ImageAttachment>>()

    /** The running process, for its requests, model and mode; throws before [start]. */
    val process: SessionProcess get() = checkNotNull(synchronized(lock) { started }) { "the session has no process" }

    val turns: List<Turn> get() = synchronized(lock) { thread.turns }
    val working: Boolean get() = synchronized(lock) { thread.working }

    /** What claude waits for the user to answer, oldest first. */
    val requests: List<PermissionRequest> get() = synchronized(lock) { started }?.requests.orEmpty()

    /** The texts of messages sent and not taken up by claude yet, oldest first. */
    val queued: List<String> get() = synchronized(lock) { thread.queued.values.map { it.text } }

    /** The messages claude had not taken up when it ended, oldest first: nobody has read them, so they are the user's to keep. */
    var unread: List<UserMessage> = emptyList()
        get() = synchronized(lock) { field }
        private set

    /** Runs [action] with the turns as they are; no change reaches the listener meanwhile, so a page starts with them and misses none. */
    fun withTurns(action: (List<Turn>) -> Unit) = synchronized(lock) { action(thread.turns) }

    /** Shows the transcript of a session no process runs. Reads the whole file, so never on the EDT. */
    fun load(transcript: Path) = synchronized(lock) { listener.changed(listOf(thread.load(transcript))) }

    /** Starts the session's process, once per host: [command] is the executable with [streamArgs]. */
    fun start(command: List<String>, dir: Path, env: Map<String, String?>): CompletableFuture<SessionCapabilities> = synchronized(lock) {
        check(started == null) { "the session already has a process" }
        SessionProcess(command, dir, env, Events(), onProblem).also { started = it }.start()
    }

    /** Sends a message; while claude works it waits in [queued] until claude takes it up. Returns its uuid. */
    fun send(text: String, images: List<ImageAttachment> = emptyList()): String {
        require(text.isNotBlank() || images.isNotEmpty()) { "an empty message" }
        val uuid = UUID.randomUUID().toString()
        synchronized(lock) {
            process.send(uuid, text, images)
            thread.sent(uuid, text, images.size, Instant.now())
            waiting[uuid] = UserMessage(text, images)
            if (images.isNotEmpty()) sentImages[uuid] = images
        }
        return uuid
    }

    /** What [readImage] reads, or already here when it was sent through this host. Reads files, so never on the EDT; throws [NoImage]. */
    fun openImage(image: PromptImage, transcripts: () -> List<Path>): OpenedImage =
        synchronized(lock) { sentImages[image.message] }?.let { checkedImage(it[image.index].bytes) } ?: readImage(transcripts(), image)

    /** Ends the process, interrupting a running turn. The session may be started elsewhere once this completes. */
    fun close(grace: Duration = Duration.ofSeconds(5)): CompletableFuture<ProcessEnd> = process.close(interrupt = working, grace)

    private fun tell(changes: List<ThreadChange>) {
        if (changes.isNotEmpty()) listener.changed(changes)
    }

    private inner class Events : SessionProcess.Listener {
        override fun event(line: JsonObject) = synchronized(lock) {
            tell(thread.event(line))
            waiting.keys.retainAll(thread.queued.keys)
            if (line.string("type") == "rate_limit_event") listener.limitsTold(line)
            if (line.string("type") == "system") when (line.string("subtype")) {
                "init" -> listener.info(ControlProtocol.sessionInfo(line))
                "status" -> line.string("permissionMode")?.let(listener::modeChanged)
            }
        }

        override fun requested(request: PermissionRequest) = synchronized(lock) { listener.requested(request) }

        override fun requestWithdrawn(id: String) = synchronized(lock) { listener.requestWithdrawn(id) }

        override fun requestRefused(id: String, subtype: String) = synchronized(lock) {
            tell(thread.notice(id, NoticeLevel.ERROR, "Claude asked for \"$subtype\", which My Air does not support. The request was refused."))
        }

        override fun ended(end: ProcessEnd) = synchronized(lock) {
            unread = waiting.values.toList()
            waiting.clear()
            val problem = if (end.requested) null else "Claude ended unexpectedly (exit code ${end.exitCode}). ${end.stderr}".trim()
            tell(thread.processEnded("ended-${process.pid}", problem))
            listener.ended(end)
        }
    }
}
