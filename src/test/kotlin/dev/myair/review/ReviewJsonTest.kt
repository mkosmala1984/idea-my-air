package dev.myair.review

import com.google.gson.JsonParser
import dev.myair.actions.GitState
import dev.myair.actions.RangeSize
import dev.myair.claude.SessionStatus
import dev.myair.folders.Plan
import dev.myair.folders.SessionFolders
import dev.myair.store.BranchReview
import dev.myair.store.Finding
import dev.myair.store.Report
import dev.myair.store.Run
import dev.myair.store.Severity
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewJsonTest {
    private fun run(id: String, job: String?, reported: String? = null, commit: String? = null, session: String? = null) =
        Run(id, "a", session, job, "main..HEAD", "2026-11-19T10:00:00Z", reported, commit)

    private fun finding(id: String, line: Int, commit: String, severity: Severity = Severity.minor) =
        Finding(id, "a.kt", "bug", listOf(Report("W1", "a", commit, line, severity, "s", "x")))

    private val review = BranchReview(
        "b", "main", Path.of("E:/d"), 7, null, null, "sum", emptyList(),
        listOf(run("W1", "j1", "2026-11-19T10:05:00Z", "c1"), run("W2", "j2", session = "s2"), run("W3", "j3", session = "s3"), run("W4", "j4")),
        listOf(finding("F1", 10, "c1", Severity.blocker), finding("F2", 40, "c1"), finding("F3", 10, "gone")),
        emptyList(), mapOf("F" to 4, "W" to 5), mapOf("F1" to "B1"),
    )

    private val structure = SessionFolders().createFolder(null, "shop", "shop").createFolder("shop", "r", "Review: b").createFolder("shop", "p", "Feature", plan = Plan())

    private val git = ReviewGit(
        GitState("b", false, Path.of("E:/d"), "main", false, "mb", emptyList(), emptyList(), null), "c2", 1,
        mapOf("c1" to mapOf("a.kt" to listOf(12..12)), "gone" to null), null, "ABC-1", "mb..c2", RangeSize(3, 2), null,
    )

    @Test fun `review json carries maybe fixed and run status`() {
        val json = JsonParser.parseString(reviewJson(structure, "r", review, git, mapOf("j2" to SessionStatus.WORKING, "j3" to SessionStatus.NEEDS_INPUT, "j4" to SessionStatus.IDLE))).asJsonObject
        assertEquals("shop/Review: b", json["folder"].asString)
        val findings = json["findings"].asJsonArray.associate { it.asJsonObject["id"].asString to it.asJsonObject }
        assertTrue(findings.getValue("F1")["maybe_fixed"].asBoolean)
        assertFalse(findings.getValue("F2")["maybe_fixed"].asBoolean)
        assertFalse(findings.getValue("F3")["maybe_fixed"].asBoolean, "a commit git does not know makes nothing maybe fixed")
        assertEquals("blocker", findings.getValue("F1")["severity"].asString)
        assertEquals(10, findings.getValue("F1")["line"].asInt)
        val runs = json["runs"].asJsonArray.associate { it.asJsonObject["id"].asString to it.asJsonObject["status"].asString }
        assertEquals(mapOf("W1" to "reported", "W2" to "running", "W3" to "waiting", "W4" to "stopped"), runs)
        assertEquals("c1", json["reviewed"].asString)
        assertEquals("c2", json["head"].asString)
        assertEquals(1, json["since_reviewed"].asInt)
        assertTrue(json["git_error"].isJsonNull)
        listOf("format", "next", "blockers").forEach { assertFalse(json.has(it), it) }
    }

    @Test fun `review json carries merge base, range, its size and the stored base`() {
        val json = JsonParser.parseString(reviewJson(structure, "r", review, git, emptyMap())).asJsonObject
        assertEquals("mb", json["merge_base"].asString)
        assertEquals("mb..c2", json["range"].asString)
        assertEquals(3, json["commits"].asInt)
        assertEquals(2, json["files"].asInt)
        assertEquals("ABC-1", json["stored_base"].asString)
    }

    @Test fun `without git facts nothing is maybe fixed and the git keys are null`() {
        val json = JsonParser.parseString(reviewJson(structure, "r", review, null, emptyMap())).asJsonObject
        assertTrue(json["findings"].asJsonArray.none { it.asJsonObject["maybe_fixed"].asBoolean })
        listOf("head", "since_reviewed", "git_error", "merge_base", "range", "commits", "files", "stored_base").forEach { assertTrue(json[it].isJsonNull, it) }
    }

    @Test fun `the linked plan is given as its folder's path, null once that folder holds no plan or is gone`() {
        fun plan(review: BranchReview, s: SessionFolders = structure) = JsonParser.parseString(reviewJson(s, "r", review, null, emptyMap())).asJsonObject["plan"]
        assertEquals("shop/Feature", plan(review.copy(plan = "p")).asString)
        assertTrue(plan(review.copy(plan = "p"), structure.removePlan("p")).isJsonNull)
        assertTrue(plan(review.copy(plan = "gone")).isJsonNull)
        assertTrue(plan(review).isJsonNull)
    }

    @Test fun `review start json carries folder, branch, base, dir, optional pr and plan, and manager`() {
        val manager = dev.myair.store.PlanManager("m1", Path.of("E:/wt"), Path.of("E:/main"), "default")
        val started = review.copy(plan = "p", manager = manager)
        val json = JsonParser.parseString(reviewStartJson(structure, "r", started)).asJsonObject
        assertEquals("r", json["id"].asString)
        assertEquals("shop/Review: b", json["folder"].asString)
        assertEquals("b", json["branch"].asString)
        assertEquals("main", json["base"].asString)
        assertEquals(review.dir.toString(), json["dir"].asString)
        assertEquals(7, json["pr"].asInt)
        assertEquals("shop/Feature", json["plan"].asString)
        assertEquals("m1", json["manager"].asJsonObject["id"].asString)
        assertEquals(Path.of("E:/wt").toString(), json["manager"].asJsonObject["cwd"].asString)
        assertEquals(Path.of("E:/main").toString(), json["manager"].asJsonObject["project"].asString)
        assertEquals("default", json["manager"].asJsonObject["profile"].asString)

        val minimal = JsonParser.parseString(reviewStartJson(structure, "r", review.copy(pr = null, plan = null, manager = null))).asJsonObject
        assertFalse(minimal.has("pr"))
        assertFalse(minimal.has("plan"))
        assertFalse(minimal.has("manager"))
    }
}
