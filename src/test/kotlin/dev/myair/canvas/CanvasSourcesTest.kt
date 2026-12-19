package dev.myair.canvas

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CanvasSourcesTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `sourceAnchorKey formats side, path, line range and symbol deterministically`() {
        assertEquals("head:src/A.kt", sourceAnchorKey("src/A.kt"))
        assertEquals("head:src/A.kt:12", sourceAnchorKey("src/A.kt", 12))
        assertEquals("head:src/A.kt:12", sourceAnchorKey("src/A.kt", 12, 12))
        assertEquals("head:src/A.kt:12-24", sourceAnchorKey("src/A.kt", 12, 24))
        assertEquals("base:src/A.kt:5-9#Foo.bar", sourceAnchorKey("src/A.kt", 5, 9, SourceSide.BASE, "Foo.bar"))
        assertEquals("diff:src/A.kt#MyClass", sourceAnchorKey("src/A.kt", null, null, SourceSide.DIFF, "MyClass"))
    }

    @Test
    fun `extractCanvasSources finds CodePeek, FileRef, OpenFile and board element refs`() {
        val doc = """
            root = Stack([peek, ref1, ref2, btn, b])
            peek = CodePeek("src/A.kt", 2, 5, "head", "Sample", "Foo.bar")
            ref1 = FileRef("src/A.kt", 2, "Same as peek", 5, "head", "Foo.bar")
            ref2 = FileRef("src/B.kt", 10, null, 20, "diff")
            btn = Button("Open", @OpenFile("src/C.kt", 3, 7, "base", "init"))
            b = Board([s, n, f, e])
            sRef = {path: "src/Shape.kt", line: 4, endLine: 8, symbol: "Shape"}
            s = Shape("rect", "S", {x: 0, y: 0}, null, null, null, null, sRef)
            n = Note("hello", {x: 1, y: 1}, "yellow", {path: "src/Note.kt", line: 1})
            f = Frame("F", {x: 2, y: 2}, [], {path: "src/Frame.kt", side: "diff"})
            e = Edge("s", "n", "calls", "orthogonal", "end", {path: "src/Edge.kt", line: 9})
            # Comment mentioning CodePeek("ignored.kt", 1, 2)
        """.trimIndent()

        val extracted = extractCanvasSources(doc)
        assertEquals(
            listOf(
                SourceAnchor("src/A.kt", 2, 5, SourceSide.HEAD, "Foo.bar", SourceAnchor.Kind.PEEK),
                SourceAnchor("src/B.kt", 10, 20, SourceSide.DIFF, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/C.kt", 3, 7, SourceSide.BASE, "init", SourceAnchor.Kind.REF),
                SourceAnchor("src/Shape.kt", 4, 8, SourceSide.HEAD, "Shape", SourceAnchor.Kind.REF),
                SourceAnchor("src/Note.kt", 1, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/Frame.kt", null, null, SourceSide.DIFF, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/Edge.kt", 9, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
            ),
            extracted,
        )
    }

    @Test
    fun `resolveCanvasSource reads lines, returns quotes, computes hashes and detects staleness`() {
        val file = dir.resolve("src/App.kt").apply { parent.createDirectories() }
        file.writeText((1..10).joinToString("\n") { "line $it" } + "\n")
        val anchor = SourceAnchor("src/App.kt", 3, 5, SourceSide.HEAD, kind = SourceAnchor.Kind.PEEK)

        val first = resolveCanvasSource(anchor, listOf(dir))
        assertTrue(first.ok)
        assertEquals(3, first.startLine)
        assertEquals(5, first.endLine)
        assertEquals(10, first.totalLines)
        assertEquals("line 3", first.firstLine)
        assertEquals("line 5", first.lastLine)
        assertEquals(listOf("line 3", "line 4", "line 5"), first.lines)
        assertFalse(first.stale)
        assertNull(first.error)

        // Same content with expected hash is not stale.
        val same = resolveCanvasSource(anchor, listOf(dir), expectedHash = first.hash)
        assertFalse(same.stale)

        // Modifying a line inside the range marks it stale and changes the hash.
        file.writeText((1..10).joinToString("\n") { if (it == 4) "line 4 edited" else "line $it" } + "\n")
        val edited = resolveCanvasSource(anchor, listOf(dir), expectedHash = first.hash)
        assertTrue(edited.ok)
        assertTrue(edited.stale)
        assertNotEquals(first.hash, edited.hash)
    }

    @Test
    fun `resolveCanvasSource reports path escape, missing file, binary file and invalid line bounds`() {
        val file = dir.resolve("a.txt").apply { writeText("one\ntwo\nthree\n") }
        val bin = dir.resolve("bin.dat").apply { writeBytes(byteArrayOf(1, 2, 0, 4)) }
        assertTrue(file.toFile().exists() && bin.toFile().exists())

        val outside = resolveCanvasSource(SourceAnchor("../secret.txt", 1), listOf(dir))
        assertFalse(outside.ok)
        assertContains(outside.error!!, "outside")

        val missing = resolveCanvasSource(SourceAnchor("missing.kt", 1), listOf(dir))
        assertFalse(missing.ok)
        assertContains(missing.error!!, "does not exist")

        val binary = resolveCanvasSource(SourceAnchor("bin.dat", 1), listOf(dir))
        assertFalse(binary.ok)
        assertContains(binary.error!!, "binary")

        val pastEnd = resolveCanvasSource(SourceAnchor("a.txt", 10), listOf(dir))
        assertFalse(pastEnd.ok)
        assertContains(pastEnd.error!!, "exceeds")

        val inverted = resolveCanvasSource(SourceAnchor("a.txt", 3, 1), listOf(dir))
        assertFalse(inverted.ok)
        assertContains(inverted.error!!, "before")
    }

    @Test
    fun `resolveCanvasSource reads base revision through readBase and snippetsOf keeps only peeks`() {
        val doc = """
            root = Stack([p, r])
            p = CodePeek("src/Base.kt", 1, 2, "base")
            r = FileRef("src/Head.kt", 1)
        """.trimIndent()
        dir.resolve("src").createDirectories()
        dir.resolve("src/Head.kt").writeText("head line\n")

        val resolved = resolveCanvasSources(doc, listOf(dir)) { _, rel ->
            if (rel == "src/Base.kt") "old 1\nold 2\nold 3\n".toByteArray() else null
        }
        assertEquals(2, resolved.size)
        assertTrue(resolved.all { it.ok })
        assertEquals(listOf("old 1", "old 2"), resolved[0].lines)
        assertNull(resolved[1].lines)

        val snippets = snippetsOf(resolved)
        assertEquals(setOf("base:src/Base.kt:1-2"), snippets.keys)
        assertEquals(listOf("old 1", "old 2"), snippets.getValue("base:src/Base.kt:1-2").lines)
        assertEquals(2, sourceHashesOf(resolved).size)
    }

    @Test
    fun `extractCanvasSources extracts refs and callSites from Phase 2 diagram components`() {
        val doc = """
            root = Stack([seq, tree, db, ft])
            seq = SequenceDiagram([{id: "a", label: "A"}], [{from: "a", to: "a", label: "go", ref: {path: "src/Seq.kt", line: 5, endLine: 9}}])
            tree = CallStackDiff([{id: "f", name: "run", ref: {path: "src/Run.kt", line: 1}, callSite: {path: "src/Call.kt", line: 12}}])
            db = DatabaseLens([{id: "s", name: "DB", collections: [{id: "t", name: "t", fields: [], ref: {path: "db/t.sql", line: 2}}]}], null, [{id: "c", name: "C", operations: [{actor: "a", target: "t", op: "read", ref: {path: "src/Dao.kt", line: 4}}]}])
            ft = FlowTour([{id: "n", label: "N", ref: {path: "src/Node.kt", line: 3}}], [{from: "n", to: "n", ref: {path: "src/Edge.kt", line: 6}}], [{caption: "Step", ref: {path: "src/Step.kt", line: 7, endLine: 11}}])
        """.trimIndent()
        val extracted = extractCanvasSources(doc)
        assertEquals(
            listOf(
                SourceAnchor("src/Seq.kt", 5, 9, SourceSide.HEAD, null, SourceAnchor.Kind.PEEK),
                SourceAnchor("src/Run.kt", 1, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/Call.kt", 12, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
                SourceAnchor("db/t.sql", 2, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/Dao.kt", 4, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/Node.kt", 3, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/Edge.kt", 6, null, SourceSide.HEAD, null, SourceAnchor.Kind.REF),
                SourceAnchor("src/Step.kt", 7, 11, SourceSide.HEAD, null, SourceAnchor.Kind.PEEK),
            ),
            extracted,
        )
    }
}
