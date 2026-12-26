package dev.myair.sessioninput

import dev.myair.sessionview.ImageAttachment
import dev.myair.sessionview.UserMessage
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class SessionDraftsTest {
    @TempDir
    lateinit var dir: Path
    private val drafts by lazy { SessionDrafts(dir.resolve("drafts")) }
    private fun image(name: String, vararg bytes: Byte) = DraftImage(name, ImageAttachment("image/png", bytes))

    @Test
    fun `a draft comes back with its images in order, each session's its own`() {
        drafts.write("a", Draft("one\ntwo ż", listOf(image("x.png", 1, 2), image("Pasted image", 3))))
        drafts.write("b", Draft("other", emptyList()))
        val read = SessionDrafts(dir.resolve("drafts")).read("a")!!
        assertEquals("one\ntwo ż", read.text)
        assertEquals(listOf("x.png", "Pasted image"), read.images.map { it.name })
        assertContentEquals(byteArrayOf(1, 2), read.images[0].image.bytes)
        assertEquals("image/png", read.images[0].image.mediaType)
        assertEquals("other", drafts.read("b")!!.text)
        assertNull(drafts.read("c"))
    }

    @Test
    fun `messages not sent after all stand in front of the draft kept for the session`() {
        drafts.write("a", Draft("half a thought", listOf(image("x.png", 1))))
        drafts.putBack("a", listOf(UserMessage("first", emptyList()), UserMessage("second", emptyList())))
        val read = drafts.read("a")!!
        assertEquals("first\nsecond\nhalf a thought", read.text)
        assertEquals(listOf("x.png"), read.images.map { it.name })
        drafts.putBack("b", listOf(UserMessage("alone", emptyList())))
        assertEquals("alone", drafts.read("b")!!.text)
    }

    @Test
    fun `a removed image goes, and a sent message leaves nothing on the disk`() {
        drafts.write("a", Draft("x", listOf(image("1", 1), image("2", 2))))
        drafts.write("a", Draft("x", listOf(image("2", 2))))
        assertEquals(2, dir.resolve("drafts/a").listDirectoryEntries().size)
        assertEquals(listOf("2"), drafts.read("a")!!.images.map { it.name })
        drafts.write("a", Draft(" ", emptyList()))
        assertFalse(dir.resolve("drafts/a").exists())
        assertNull(drafts.read("a"))
    }

    @Test
    fun `messages nobody read stand in front of what was being written`() {
        val back = returned(listOf(UserMessage("first", listOf(ImageAttachment("image/png", byteArrayOf(1)))), UserMessage("second", emptyList())), Draft("third", listOf(image("2", 2))))
        assertEquals("first\nsecond\nthird", back.text)
        assertEquals(listOf("Image", "2"), back.images.map { it.name })
        assertEquals("first", returned(listOf(UserMessage("first", emptyList())), null).text)
    }

    @Test
    fun `an id cannot lead out of the drafts`() {
        assertThrows<IllegalArgumentException> { drafts.read("../x") }
    }
}
