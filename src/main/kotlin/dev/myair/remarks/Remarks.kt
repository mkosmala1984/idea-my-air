package dev.myair.remarks

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.util.concurrency.AppExecutorUtil
import dev.myair.store.Homes
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** The session whose turn a diff shows, or the one that goes on in its place after `/clear` ([moveTo]); [dir] is its directory. Any thread. */
class RemarkedSession(val dir: Path, id: String) {
    private val current = MutableStateFlow(id)
    val id: String get() = current.value

    /** Its remarks that are in no message yet. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val remarks: Flow<List<Remark>> = current.flatMapLatest { Remarks.getInstance().of(it) }

    fun moveTo(next: String) {
        Remarks.getInstance().move(current.value, next)
        current.value = next
    }
}

/** The remarks of every session that are not in a message yet, as [RemarkStore] keeps them. Any thread. */
@Service(Service.Level.APP)
class Remarks internal constructor(private val store: RemarkStore, private val io: Executor) {
    @Suppress("unused") // The platform makes the service with it.
    constructor() : this(RemarkStore(Homes.myAir.resolve("remarks")), AppExecutorUtil.createBoundedApplicationPoolExecutor("My Air remarks", 1))

    private val known = ConcurrentHashMap<String, MutableStateFlow<List<Remark>>>()

    /** The remarks of [session]; none until they were read. */
    fun of(session: String): StateFlow<List<Remark>> = flow(session)

    private fun flow(session: String) = known.computeIfAbsent(session) { MutableStateFlow<List<Remark>>(emptyList()).also { read(session, it) } }

    /** Another IDE may have changed them since they were read here. */
    fun reload(session: String) {
        read(session, flow(session))
    }

    private fun read(session: String, into: MutableStateFlow<List<Remark>>) = onDisk("The remarks on changed lines cannot be read") { into.value = store.read(session) }

    /** Keeps [remark] in place of the one with its id, or as a new one. */
    fun keep(session: String, remark: Remark): CompletableFuture<Void> = change(session) { all ->
        if (all.any { it.id == remark.id }) all.map { if (it.id == remark.id) remark else it } else all + remark
    }

    fun delete(session: String, id: String): CompletableFuture<Void> = change(session) { all -> all.filter { it.id != id } }

    /** Forgets [written], which are in a message now; one edited meanwhile stays. */
    fun written(session: String, written: List<Remark>): CompletableFuture<Void> = change(session) { it - written.toSet() }

    /** The view of session [from] goes on with [to]: what is not in a message yet goes with it, as the draft does. */
    fun move(from: String, to: String) {
        if (from == to) return
        onDisk("The remarks on changed lines did not follow the session") {
            val moved = store.read(from)
            if (moved.isEmpty()) return@onDisk
            flow(to).value = store.change(to) { it + moved }
            flow(from).value = store.change(from) { emptyList() }
        }
    }

    private fun change(session: String, change: (List<Remark>) -> List<Remark>): CompletableFuture<Void> {
        val shown = flow(session)
        return onDisk("A remark on changed lines is not saved") { shown.value = store.change(session, change) }
    }

    private fun onDisk(problem: String, run: () -> Unit): CompletableFuture<Void> = CompletableFuture.runAsync(run, io).whenComplete { _, e ->
        if (e == null) return@whenComplete
        thisLogger().error(problem, e)
        NotificationGroupManager.getInstance().getNotificationGroup("My Air").createNotification("$problem: ${(e.cause ?: e).message}", NotificationType.ERROR).notify(null)
    }

    companion object {
        fun getInstance(): Remarks = service()
    }
}
