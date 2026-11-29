package dev.myair.store

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinNT
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TabStoreTest {
    @TempDir
    lateinit var root: Path

    private val tab = OpenTab(listOf("s1"), "Title", "my-air")

    @Test
    fun `an IDE sees what another IDE published, and its own tabs`() {
        val self = TabStore(root)
        self.publish(listOf(tab))
        val pid = ProcessHandle.current().pid()
        assertEquals(listOf(IdeTabs(pid, TabStore.startMillis(ProcessHandle.current())!!, listOf(tab))), TabStore(root).all())
    }

    @Test
    fun `a file is replaced while a reader holds it open`() {
        val target = root.resolve("held.json").apply { writeText("old") }
        Files.newInputStream(target).use { held ->
            writeAtomically(target, "new")
            assertEquals("old", held.readAllBytes().decodeToString())
        }
        assertEquals("new", target.readText())
        assertEquals(listOf(target), root.listDirectoryEntries())
    }

    /** Opens [file] without delete sharing, as a virus scanner may for a moment after it is written. */
    private fun holdExclusively(file: Path): WinNT.HANDLE =
        Kernel32.INSTANCE.CreateFile(file.toString(), WinNT.GENERIC_READ, WinNT.FILE_SHARE_READ, null, WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
            .also { check(it != WinBase.INVALID_HANDLE_VALUE) { "cannot open $file: error ${Kernel32.INSTANCE.GetLastError()}" } }

    @Test
    fun `a file held for a moment without delete sharing is replaced once it is let go`() {
        val target = root.resolve("held.json").apply { writeText("old") }
        val handle = holdExclusively(target)
        val release = thread { Thread.sleep(120).also { Kernel32.INSTANCE.CloseHandle(handle) } }
        writeAtomically(target, "new")
        release.join()
        assertEquals("new", target.readText())
        assertEquals(listOf(target), root.listDirectoryEntries())
    }

    @Test
    fun `a file held throughout fails the write and leaves no temp file behind`() {
        val target = root.resolve("held.json").apply { writeText("old") }
        val handle = holdExclusively(target)
        try {
            assertFailsWith<IllegalStateException> { writeAtomically(target, "new") }
        } finally {
            Kernel32.INSTANCE.CloseHandle(handle)
        }
        assertEquals("old", target.readText())
        assertEquals(listOf(target), root.listDirectoryEntries())
    }

    @Test
    fun `a list left by a dead IDE is ignored and removed`() {
        val dead = root.resolve("ides/999999.json")
        TabStore(root).publish(listOf(tab))
        dead.writeText("""{"pid":999999,"started":1,"tabs":[]}""")
        val all = TabStore(root) { pid, _ -> pid != 999999L }.all()
        assertEquals(listOf(ProcessHandle.current().pid()), all.map { it.pid })
        assertFalse(dead.exists())
    }

    @Test
    fun `a withdrawn IDE is no longer listed`() {
        val store = TabStore(root)
        store.publish(listOf(tab))
        store.withdraw()
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun `focus requests reach the addressed IDE, waiting ones included, and are consumed`() {
        val store = TabStore(root)
        val pid = ProcessHandle.current().pid()
        store.requestFocus(pid, "before-start")
        val received = LinkedBlockingQueue<String>()
        store.receiveRequests { received.put(it) }.use {
            assertEquals("before-start", received.poll(5, TimeUnit.SECONDS))
            store.requestFocus(pid, "s1")
            assertEquals("s1", received.poll(5, TimeUnit.SECONDS))
            store.requestFocus(pid + 1, "for another IDE")
            assertNull(received.poll(1500, TimeUnit.MILLISECONDS))
        }
        assertTrue(root.resolve("requests/$pid").listDirectoryEntries().isEmpty())
    }

    @Test
    fun `a broken focus request is reported, removed, and does not stop later requests`() {
        val store = TabStore(root)
        val pid = ProcessHandle.current().pid()
        val inbox = root.resolve("requests/$pid").apply { Files.createDirectories(this) }
        inbox.resolve("broken.json").writeText("{not json")
        val received = LinkedBlockingQueue<String>()
        val errors = LinkedBlockingQueue<Throwable>()
        store.receiveRequests(onError = { errors.put(it) }) { received.put(it) }.use {
            assertNotNull(errors.poll(5, TimeUnit.SECONDS))
            store.requestFocus(pid, "after-broken")
            assertEquals("after-broken", received.poll(5, TimeUnit.SECONDS))
        }
        assertTrue(inbox.listDirectoryEntries().isEmpty())
    }

    @Test
    fun `withFileLock serializes concurrent updates without losing writes`() {
        val target = root.resolve("counter.txt").apply { writeText("0") }
        val failures = CopyOnWriteArrayList<Throwable>()
        val threads = (1..8).map {
            thread {
                try {
                    repeat(20) {
                        withFileLock(target) {
                            val n = target.readText().toInt()
                            writeAtomically(target, (n + 1).toString())
                        }
                    }
                } catch (e: Throwable) {
                    failures += e
                }
            }
        }
        threads.forEach { it.join() }
        assertTrue(failures.isEmpty(), "worker failures: $failures")
        assertEquals("160", target.readText())
    }

    @Test
    fun `withFileLock times out rather than blocking indefinitely when contended`() {
        val target = root.resolve("contended.txt").apply { writeText("0") }
        val acquired = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder = thread {
            withFileLock(target) {
                acquired.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue(acquired.await(5, TimeUnit.SECONDS))
            val error = assertFailsWith<IllegalStateException> {
                withFileLock(target, timeoutMs = 100) { error("should not run") }
            }
            assertTrue("timed out" in error.message.orEmpty())
        } finally {
            release.countDown()
            holder.join()
        }
    }

    @Test
    fun `withFileLock is reentrant on the same thread and releases after an exception`() {
        val target = root.resolve("reentrant.txt").apply { writeText("0") }
        val result = withFileLock(target) {
            withFileLock(target) {
                writeAtomically(target, "1")
                "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals("1", target.readText())
        assertFailsWith<IllegalStateException> {
            withFileLock(target) { error("fail") }
        }
        withFileLock(target) { writeAtomically(target, "2") }
        assertEquals("2", target.readText())
    }

    @Test
    fun `empty, missing-sessionId, failing-handler and transiently locked focus requests do not duplicate or stop the watcher`() {
        val store = TabStore(root)
        val pid = ProcessHandle.current().pid()
        val inbox = root.resolve("requests/$pid").apply { Files.createDirectories(this) }
        inbox.resolve("empty.json").writeText("")
        inbox.resolve("missing.json").writeText("{}")
        val locked = inbox.resolve("locked.json").apply { writeText("""{"sessionId":"locked"}""") }
        // Hold without delete sharing so deleteWithRetry() fails while read succeeds; delivered set must prevent duplicates.
        val handle = holdExclusively(locked)
        var handleClosed = false
        fun releaseHandle() {
            if (!handleClosed) {
                handleClosed = true
                Kernel32.INSTANCE.CloseHandle(handle)
            }
        }
        val received = LinkedBlockingQueue<String>()
        val errors = LinkedBlockingQueue<Throwable>()
        var failOnce = true
        try {
            store.receiveRequests(onError = { errors.put(it) }) { id ->
                if (id == "throw-once" && failOnce) {
                    failOnce = false
                    error("handler boom")
                }
                received.put(id)
            }.use {
                // locked.json is delivered once despite delete failure, and empty.json + missing.json + delete failure produce 3 errors.
                assertEquals("locked", received.poll(5, TimeUnit.SECONDS))
                repeat(3) { assertNotNull(errors.poll(5, TimeUnit.SECONDS), "expected error #${it + 1}") }
                assertFalse(inbox.resolve("empty.json").exists())
                assertFalse(inbox.resolve("missing.json").exists())

                // While locked.json is STILL held, a new request must not re-deliver "locked".
                store.requestFocus(pid, "second")
                assertEquals("second", received.poll(5, TimeUnit.SECONDS))
                assertNull(received.poll(200, TimeUnit.MILLISECONDS))

                // Handler failure reports its own error without stopping later requests.
                store.requestFocus(pid, "throw-once")
                val handlerErr = assertNotNull(errors.poll(5, TimeUnit.SECONDS))
                assertEquals("handler boom", handlerErr.message)

                // Releasing the handle lets the next drain clean up locked.json without re-delivering it.
                releaseHandle()
                store.requestFocus(pid, "still-alive")
                assertEquals("still-alive", received.poll(5, TimeUnit.SECONDS))
                assertNull(received.poll(200, TimeUnit.MILLISECONDS))
                assertFalse(locked.exists())
            }
        } finally {
            releaseHandle()
        }
    }

    @Test
    fun `a focus request briefly locked without read sharing is retried and delivered`() {
        val store = TabStore(root)
        val pid = ProcessHandle.current().pid()
        val inbox = root.resolve("requests/$pid").apply { Files.createDirectories(this) }
        val file = inbox.resolve("transient.json").apply { writeText("""{"sessionId":"after-lock"}""") }
        val handle = Kernel32.INSTANCE.CreateFile(file.toString(), WinNT.GENERIC_READ, 0, null, WinNT.OPEN_EXISTING, WinNT.FILE_ATTRIBUTE_NORMAL, null)
            .also { check(it != WinBase.INVALID_HANDLE_VALUE) { "cannot lock $file: error ${Kernel32.INSTANCE.GetLastError()}" } }
        val release = thread { Thread.sleep(100).also { Kernel32.INSTANCE.CloseHandle(handle) } }
        val received = LinkedBlockingQueue<String>()
        val errors = LinkedBlockingQueue<Throwable>()
        store.receiveRequests(onError = { errors.put(it) }) { received.put(it) }.use {
            assertEquals("after-lock", received.poll(5, TimeUnit.SECONDS))
        }
        release.join()
        assertTrue(errors.isEmpty(), "unexpected errors: $errors")
        assertFalse(file.exists())
    }
}
