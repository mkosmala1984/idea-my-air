package dev.myair.review

import com.google.gson.JsonParser
import dev.myair.actions.FileChange
import dev.myair.actions.GitState
import dev.myair.folders.SessionFolders
import dev.myair.reviewview.FindingFilter
import dev.myair.reviewview.reviewViewOf
import dev.myair.store.BranchReview
import dev.myair.store.Chapter
import dev.myair.store.ChapterRange
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewLensesAndSemanticTest {
    private val base = BranchReview(
        "feature/lenses", "main", Path.of("E:/repo"), null, null, null, null,
        emptyList(), emptyList(), emptyList(), emptyList(), emptyMap(),
    )

    @Test fun `set_chapters accepts optional line ranges and set_viewed tracks coverage`() {
        val updated = ReviewChanges.apply(
            base,
            """[
                {"op":"set_chapters","chapters":[
                    {"title":"Core","text":"Logic","files":["src/main/App.kt"],"ranges":[{"file":"src/main/Shared.kt","start":10,"end":42}]}
                ]},
                {"op":"set_viewed","files":["src/main/App.kt","src/main/Shared.kt"],"viewed":true}
            ]""",
        )
        val ch = updated.chapters.single()
        assertEquals(listOf("src/main/App.kt", "src/main/Shared.kt"), ch.coveredFiles())
        assertEquals("L10-42", formatChapterRanges(ch.rangesFor("src/main/Shared.kt")))
        assertEquals(setOf("src/main/App.kt", "src/main/Shared.kt"), updated.viewed)

        val unviewed = ReviewChanges.apply(updated, """[{"op":"set_viewed","files":["src/main/App.kt"],"viewed":false}]""")
        assertEquals(setOf("src/main/Shared.kt"), unviewed.viewed)

        assertThrows<IllegalArgumentException> {
            ReviewChanges.apply(base, """[{"op":"set_chapters","chapters":[{"title":"Bad","text":"x","files":[],"ranges":[{"file":"a.kt","start":20,"end":10}]}]}]""")
        }
    }

    @Test fun `reviewCoverage and reviewJson report uncategorized files and viewed percentage`() {
        val review = base.copy(
            chapters = listOf(Chapter("Core", "text", listOf("src/A.kt"), listOf(ChapterRange("src/B.kt", 1, 20)))),
            viewed = setOf("src/A.kt", "stale.kt"),
        )
        val changes = listOf(
            FileChange("src/A.kt", FileChange.Kind.MODIFIED, 5, 2, FileChange.Stage.COMMITTED),
            FileChange("src/B.kt", FileChange.Kind.MODIFIED, 3, 1, FileChange.Stage.COMMITTED),
            FileChange("src/C.kt", FileChange.Kind.ADDED, 10, 0, FileChange.Stage.COMMITTED),
            FileChange("src/test/ATest.kt", FileChange.Kind.ADDED, 20, 0, FileChange.Stage.COMMITTED),
        )
        val paths = changes.map { it.path }
        assertEquals(listOf("src/C.kt", "src/test/ATest.kt"), uncategorizedFiles(review, paths))
        assertEquals(ReviewCoverage(total = 4, viewed = 1, unexplained = 2, percent = 25), reviewCoverage(review, paths))

        val structure = SessionFolders().createFolder(null, "r", "Review: lenses")
        val git = ReviewGit(GitState("feature/lenses", false, Path.of("E:/repo"), "main", false, "mb", changes, emptyList(), null), "h", null, emptyMap(), null, null, "mb..h", null, null)
        val json = JsonParser.parseString(reviewJson(structure, "r", review, git, emptyMap())).asJsonObject
        assertEquals(listOf("src/C.kt", "src/test/ATest.kt"), json["uncategorized"].asJsonArray.map { it.asString })
        assertEquals(25, json["coverage"].asJsonObject["percent"].asInt)
        assertEquals(1, json["coverage"].asJsonObject["viewed"].asInt)
        assertEquals(2, json["coverage"].asJsonObject["unexplained"].asInt)

        val view = reviewViewOf(review, git, emptyMap(), emptyMap(), FindingFilter.all, emptyMap())
        assertEquals(listOf("src/A.kt", "src/B.kt"), view.chapters.single().files.map { it.path })
        assertTrue(view.chapters.single().files[0].viewed)
        assertFalse(view.chapters.single().files[1].viewed)
        assertEquals(listOf(ChapterRange("src/B.kt", 1, 20)), view.chapters.single().files[1].ranges)
        assertEquals(setOf(DiffNoiseTag.TEST), view.semantic["src/test/ATest.kt"]?.tags)
        assertEquals(emptySet(), view.semantic["src/A.kt"]?.tags)
    }

    @Test fun `classifyFilePath detects tests, docs, lockfiles, generated files and IDE PSI overrides`() {
        assertEquals(setOf(DiffNoiseTag.TEST), classifyFilePath("src/test/kotlin/dev/myair/FooTest.kt").tags)
        assertEquals(setOf(DiffNoiseTag.TEST), classifyFilePath("canvas-web/src/diff/diff.test.tsx").tags)
        assertEquals(setOf(DiffNoiseTag.DOCS), classifyFilePath("docs/internals/reviews.md").tags)
        assertEquals(setOf(DiffNoiseTag.LOCKFILE), classifyFilePath("canvas-web/package-lock.json").tags)
        assertEquals(setOf(DiffNoiseTag.GENERATED), classifyFilePath("src/main/resources/canvas/index.html").tags)
        assertEquals(setOf(DiffNoiseTag.GENERATED), classifyFilePath("src/main/Api.kt", firstLines = listOf("// DO NOT EDIT - generated by openapi")).tags)
        assertEquals(setOf(DiffNoiseTag.TEST), classifyFilePath("custom/SpecHelper.kt", isTestByIde = true).tags)
        assertEquals(setOf(DiffNoiseTag.GENERATED), classifyFilePath("custom/Model.kt", isGeneratedByIde = true).tags)
        assertFalse(classifyFilePath("src/main/kotlin/dev/myair/review/ReviewService.kt").foldByDefault)
    }

    @Test fun `classifyHunkLines and classifyUnifiedPatch detect import-only, formatting-only and deleted bodies`() {
        assertEquals(
            setOf(DiffNoiseTag.IMPORTS_ONLY),
            classifyHunkLines(listOf("import java.util.List"), listOf("import java.util.Map", "import java.util.Set")),
        )
        assertEquals(
            setOf(DiffNoiseTag.FORMATTING_ONLY),
            classifyHunkLines(listOf("val x=1;"), listOf("  val x=1  ")),
        )
        assertEquals(
            setOf(DiffNoiseTag.DELETED_BODY),
            classifyHunkLines(listOf("fun old() {", "val a = 1", "val b = 2", "val c = 3", "val d = 4", "return a + b + c + d", "}"), emptyList()),
        )

        val patch = """
            diff --git a/src/Service.kt b/src/Service.kt
            --- a/src/Service.kt
            +++ b/src/Service.kt
            @@ -1,2 +1,3 @@
            -import foo.A
            +import foo.A
            +import foo.B
            diff --git a/src/Core.kt b/src/Core.kt
            --- a/src/Core.kt
            +++ b/src/Core.kt
            @@ -10,2 +10,2 @@
            -return a + 1
            +return a + 2
        """.trimIndent()
        val classified = classifyUnifiedPatch(patch)
        assertEquals(setOf(DiffNoiseTag.IMPORTS_ONLY), classified["src/Service.kt"]?.tags)
        assertEquals(emptySet(), classified["src/Core.kt"]?.tags)
    }
}
