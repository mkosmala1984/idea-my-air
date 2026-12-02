package dev.myair.mcp

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertTrue
import dev.myair.folders.Folder
import dev.myair.store.PlanManager
import dev.myair.store.PlanManagers
import dev.myair.claude.ClaudeSession
import dev.myair.claude.Brief
import dev.myair.claude.LiveSession
import dev.myair.claude.SessionStatus
import dev.myair.folders.Blocker
import dev.myair.folders.Decision
import dev.myair.folders.DecisionStatus
import dev.myair.folders.EvalKind
import dev.myair.folders.Milestone
import dev.myair.folders.Plan
import dev.myair.folders.PlanQuestion
import dev.myair.folders.PlanTask
import dev.myair.folders.Requirement
import dev.myair.folders.Review
import dev.myair.folders.ReviewStatus
import dev.myair.folders.PlanStatus
import dev.myair.folders.SessionFolders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FolderQueriesTest {
    private val zone = ZoneId.of("Europe/Warsaw")
    private val now = ZonedDateTime.of(2026, 10, 24, 12, 0, 0, 0, zone)

    private fun session(id: String, title: String, project: String, at: ZonedDateTime, prompts: List<String> = emptyList()) =
        ClaudeSession(id, Path.of(project), title, at.toInstant(), emptyList(), prompts)

    private val sessions = listOf(
        session("old", "Migration import", "/shop", now.minusDays(10)),
        session("fix", "Fix NPE in report", "/shop", now.minusDays(2)),
        session("tf", "Store export", "/store", now.minusHours(3)),
        session("new", "Spike: MCP", "/my-air", now.minusMinutes(5)),
    )

    private val structure = SessionFolders()
        .createFolder(null, "shop", "shop").createFolder("shop", "fixes", "fixes")
        .assign("fix", "fixes").assign("old", "shop")

    private fun ids(
        since: String? = null, until: String? = null, query: String? = null, folder: String? = null, unfiled: Boolean? = null,
        offset: Int? = null, limit: Int? = null,
    ) = findSessions(sessions, structure, now, since, until, query, folder, unfiled, offset, limit) { null }.sessions.map { it.id }

    @Test
    fun `time bounds accept relative, date and date-time forms, inclusive, a bare until covering its day`() {
        assertEquals(listOf("new", "tf", "fix"), ids(since = "7d"))
        assertEquals(listOf("new", "tf"), ids(since = "12h"))
        assertEquals(listOf("tf", "fix", "old"), ids(until = now.minusHours(3).toLocalDateTime().toString()))
        assertEquals(listOf("fix", "old"), ids(until = now.minusDays(2).toLocalDate().toString()))
        assertEquals(listOf("fix"), ids(since = now.minusDays(2).toLocalDate().toString(), until = now.minusDays(1).toLocalDate().toString()))
        listOf("7 days", "2026-13-01", "yesterday", "7w").forEach { bad -> assertThrows<IllegalArgumentException>(bad) { ids(since = bad) } }
    }

    @Test
    fun `query, folder with its subfolders, and filed or unfiled narrow the result`() {
        assertEquals(listOf("tf"), ids(query = "store export"))
        assertEquals(listOf("fix", "old"), ids(folder = "Shop"))
        assertEquals(listOf("fix"), ids(folder = "shop/fixes"))
        assertEquals(listOf("new", "tf"), ids(unfiled = true))
        assertEquals(listOf("fix", "old"), ids(unfiled = false))
        assertThrows<IllegalArgumentException> { ids(folder = "shop", unfiled = true) }
        assertThrows<IllegalArgumentException> { ids(folder = "nowhere") }
    }

    @Test
    fun `a session in its bound project's folder counts as filed there`() {
        val bound = structure.createFolder("shop", "tf", "store", dirs = listOf(Path.of("/store").toString()))
        fun ids(folder: String? = null, unfiled: Boolean? = null) =
            findSessions(sessions, bound, now, null, null, null, folder, unfiled, null, null) { null }.sessions.map { it.id }
        assertEquals(listOf("tf"), ids(folder = "shop/store"))
        assertEquals(listOf("tf", "fix", "old"), ids(folder = "shop"))
        assertEquals(listOf("new"), ids(unfiled = true))
        val page = findSessions(sessions, bound, now, null, null, "store", null, null, null, null) { null }
        assertEquals("shop/store", JsonParser.parseString(page.toJson(bound, zone)).asJsonObject.getAsJsonArray("sessions")[0].asJsonObject["folder"].asString)
        val folder = JsonParser.parseString(bound.treeJson()).asJsonArray[0].asJsonObject.getAsJsonArray("folders")[1].asJsonObject
        assertEquals(Path.of("/store").toString(), folder["dirs"].asJsonArray.single().asString)
    }

    @Test
    fun `the tree json names each folder's working directory, omitting it when unset`() {
        val tree = JsonParser.parseString(structure.setWorkdir("fixes", "/work").treeJson()).asJsonArray[0].asJsonObject
        assertTrue(!tree.has("workdir"))
        assertEquals("/work", tree.getAsJsonArray("folders").map { it.asJsonObject }.single { it["path"].asString.endsWith("fixes") }["workdir"].asString)
    }

    @Test
    fun `pages count every match, default to 20 and refuse more than 100`() {
        val page = findSessions(sessions, structure, now, null, null, null, null, null, 1, 2) { null }
        assertEquals(4, page.total)
        assertEquals(listOf("tf", "fix"), page.sessions.map { it.id })
        assertEquals(emptyList(), ids(offset = 10))
        val many = (1..120).map { session("s$it", "t", "/p", now.minusMinutes(it.toLong())) }
        assertEquals(DEFAULT_LIMIT, findSessions(many, SessionFolders(), now, null, null, null, null, null, null, null) { null }.sessions.size)
        assertThrows<IllegalArgumentException> { ids(limit = 101) }
        assertThrows<IllegalArgumentException> { ids(limit = 0) }
        assertThrows<IllegalArgumentException> { ids(offset = -1) }
    }

    @Test
    fun `a query also matches a session by a message found in its transcript, and the page carries the text around it`() {
        val read = Path.of("/t/fix.jsonl")
        val other = Path.of("/t/other.jsonl")
        val withTranscripts = sessions.map { if (it.id == "fix") it.copy(transcript = read) else if (it.id == "new") it.copy(transcript = other) else it }
        val content = mapOf(read to "…the NullPointerException came from…", Path.of("/t/gone.jsonl") to "no session reads this file")
        // [content] is what the index found for the query, so it goes with the queries it answers only.
        fun find(query: String?, hits: Map<Path, String> = emptyMap()) =
            findSessions(withTranscripts, structure, now, null, null, query, null, null, null, null, hits) { null }
        // By content (fix) and by title (Spike); a session found by neither stays out.
        assertEquals(listOf("fix"), find("NullPointer", content).sessions.map { it.id })
        assertEquals(mapOf("fix" to "…the NullPointerException came from…"), find("NullPointer", content).snippets)
        assertEquals(listOf("new"), find("Spike").sessions.map { it.id })
        assertEquals(emptyMap(), find("Spike").snippets)
        assertEquals(emptyMap(), find(null).snippets)
        // Only the page's sessions carry a snippet: "new" is the newest, the page holds it alone.
        val both = mapOf(read to "in fix", other to "in new")
        val first = findSessions(withTranscripts, structure, now, null, null, "in", null, null, null, 1, both) { null }
        assertEquals(listOf("new"), first.sessions.map { it.id })
        assertEquals(mapOf("new" to "in new"), first.snippets)
        val json = JsonParser.parseString(find("NullPointer", content).toJson(structure, zone)).asJsonObject
        assertEquals("…the NullPointerException came from…", json.getAsJsonArray("sessions")[0].asJsonObject["match"].asString)
    }

    @Test
    fun `the json names a session's profile unless it is default`() {
        val page = SessionPage(2, 0, listOf(session("a", "A", "/t", now).copy(profile = "test"), session("b", "B", "/t", now)))
        val entries = JsonParser.parseString(page.toJson(structure, zone)).asJsonObject.getAsJsonArray("sessions").map { it.asJsonObject }
        assertEquals("test", entries[0]["profile"].asString)
        assertTrue("profile" !in entries[1].keySet())
    }

    @Test
    fun `the json omits prompts and null folder by default, includes prompts and liveStatus when present`() {
        val long = "x".repeat(PROMPT_CHARS + 50)
        val live = mapOf("fix" to LiveSession(1, "cli", SessionStatus.WORKING, null, java.time.Instant.EPOCH, Path.of("/shop"), java.time.Instant.EPOCH))
        val page = SessionPage(1, 0, listOf(session("fix", "Fix", "/shop", now, listOf(long, "b"))))
        val compact = JsonParser.parseString(page.toJson(structure, zone, live)).asJsonObject.getAsJsonArray("sessions")[0].asJsonObject
        assertEquals("shop/fixes", compact["folder"].asString)
        assertEquals("working", compact["liveStatus"].asString)
        assertTrue(!compact.has("prompts"))
        val withPrompts = JsonParser.parseString(page.toJson(structure, zone, live, includePrompts = true)).asJsonObject.getAsJsonArray("sessions")[0].asJsonObject
        assertEquals(PROMPT_CHARS, withPrompts.getAsJsonArray("prompts")[0].asString.length)
        assertEquals("2026-10-24T12:00+02:00", withPrompts["lastMessage"].asString)
        val unfiled = JsonParser.parseString(SessionPage(1, 0, listOf(session("tf", "T", "/t", now))).toJson(structure, zone)).asJsonObject
        assertTrue(!unfiled.getAsJsonArray("sessions")[0].asJsonObject.has("folder"))
    }

    @Test
    fun `the tree json marks review and canvas folders by kind, right after the path, and no other folder`() {
        val kinds = structure.createFolder(null, "r", "Review: a").createFolder(null, "c", "Canvas: b")
        val tree = JsonParser.parseString(kinds.treeJson(setOf("r"), setOf("c"))).asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("path", "kind"), tree.single { it["path"].asString == "Canvas: b" }.keySet().take(2))
        assertEquals(mapOf("Review: a" to "review", "Canvas: b" to "canvas"), tree.filter { it.has("kind") }.associate { it["path"].asString to it["kind"].asString })
        assertTrue(tree.single { it["path"].asString == "shop" }.getAsJsonArray("folders").none { it.asJsonObject.has("kind") })
        assertTrue(JsonParser.parseString(kinds.treeJson()).asJsonArray.none { it.asJsonObject.has("kind") })
    }

    @Test
    fun `the tree json gives sessionCount by default and full session ids when includeSessions is true`() {
        val compact = JsonParser.parseString(structure.treeJson()).asJsonArray[0].asJsonObject
        assertEquals("shop", compact["path"].asString)
        assertEquals(1, compact["sessionCount"].asInt)
        assertTrue(!compact.has("sessions"))
        assertEquals("shop/fixes", compact.getAsJsonArray("folders")[0].asJsonObject["path"].asString)
        val full = JsonParser.parseString(structure.treeJson(includeSessions = true)).asJsonArray[0].asJsonObject
        assertEquals(listOf("old"), full.getAsJsonArray("sessions").map { it.asString })
        assertTrue(!full.has("sessionCount"))
    }

    @Test
    fun `the plan json lists milestones and tasks, each task with the sessions naming it and their live status`() {
        val planned = structure.createFolder(null, "p", "plan", dirs = listOf(Path.of("/plan").toString()), plan = Plan("ship"))
            .addMilestone("p", "Export").addTask("M1", "Fields").editTask("T2") { it.copy(status = PlanStatus.IN_PROGRESS, next = "dates") }
        fun briefed(id: String, task: String?) = session(id, id, "/elsewhere", now.minusHours(id.length.toLong())).copy(brief = Brief("g", emptyList(), task))
        val live = mapOf("a" to LiveSession(1, "cli", SessionStatus.WORKING, null, java.time.Instant.EPOCH, Path.of("/p"), java.time.Instant.EPOCH))
        val sessionList = listOf(briefed("a", "T2"), briefed("bb", "T2"), briefed("c", null))
        val managers = PlanManagers().set("p", PlanManager("m", Path.of("/plan"), Path.of("/plan")))
        val json = JsonParser.parseString(planned.planJson(planned.find("p")!!, sessionList, live, managers, zone)).asJsonObject
        assertEquals(json, JsonParser.parseString(planned.plansJson(listOf(planned.find("p")!!), sessionList, live, managers, zone)).asJsonArray.single())
        assertEquals("m", json["manager"].asString)
        assertTrue(!JsonParser.parseString(planned.planJson(planned.find("p")!!, sessionList, live, PlanManagers(), zone)).asJsonObject.has("manager"))
        assertEquals("plan", json["folder"].asString)
        assertEquals("ship", json["description"].asString)
        val milestone = json.getAsJsonArray("milestones")[0].asJsonObject
        assertEquals(listOf("M1", "open", "0/1"), listOf("id", "status", "progress").map { milestone[it].asString })
        val task = milestone.getAsJsonArray("tasks")[0].asJsonObject
        assertEquals(listOf("T2", "in_progress", "dates"), listOf("id", "status", "next").map { task[it].asString })
        val sessions = task.getAsJsonArray("sessions").map { it.asJsonObject }
        assertEquals(listOf("a" to "working", "bb" to null), sessions.map { it["id"].asString to it["status"]?.asString })
        assertEquals("0/1 tasks done", JsonParser.parseString(planned.treeJson()).asJsonArray[1].asJsonObject["plan"].asString)
    }

    @Test
    fun `a plan's sections come out with derived requirement statuses`() {
        val plan = Plan(
            milestones = listOf(Milestone("M1", "m", tasks = listOf(PlanTask("T2", "t")))),
            constraints = "no fallbacks",
            decisions = listOf(Decision("D1", "2026-11-18", "use Gson", "s1", DecisionStatus.REVOKED)),
            requirements = listOf(
                Requirement("R1", "one", EvalKind.ASSERT, listOf("T2"), listOf("commit abcdef1")),
                Requirement("R2", "two", EvalKind.JUDGE, evidence = listOf("not done: later")),
                Requirement("R3", "three", EvalKind.CODE),
            ),
            review = Review(ReviewStatus.IN_PROGRESS, "abcdef1", "2026-11-18", listOf(Blocker("B1", "fix it", true))),
            next = mapOf("R" to 4, "D" to 2, "B" to 2, "Q" to 2),
            questions = listOf(PlanQuestion("Q1", "2026-11-18", "SQLite or JSON?", "s1")),
        )
        val planned = structure.copy(nextId = 3).createFolder(null, "p", "plan", dirs = listOf(Path.of("/plan").toString()), plan = plan)
        val json = JsonParser.parseString(planned.planJson(planned.find("p")!!, emptyList(), emptyMap(), PlanManagers(), zone)).asJsonObject
        assertEquals("no fallbacks", json["constraints"].asString)
        val question = json.getAsJsonArray("questions").single().asJsonObject
        assertEquals(listOf("Q1", "2026-11-18", "SQLite or JSON?", "s1", false), listOf(question["id"].asString, question["date"].asString, question["text"].asString, question["session"].asString, question["resolved"].asBoolean))
        val decision = json.getAsJsonArray("decisions").single().asJsonObject
        assertEquals(listOf("D1", "2026-11-18", "use Gson", "s1", "revoked"), listOf("id", "date", "text", "session", "status").map { decision[it].asString })
        val requirements = json.getAsJsonArray("requirements").map { it.asJsonObject }
        assertEquals(listOf("proven", "not_done", "unproven"), requirements.map { it["status"].asString })
        assertEquals(listOf("assert", "judge", "code"), requirements.map { it["eval"].asString })
        assertEquals(listOf("T2"), requirements[0].getAsJsonArray("tasks").map { it.asString })
        assertEquals(listOf("commit abcdef1"), requirements[0].getAsJsonArray("evidence").map { it.asString })
        val review = json["review"].asJsonObject
        assertEquals(listOf("in_progress", "abcdef1", "2026-11-18"), listOf("status", "commit", "date").map { review[it].asString })
        val blocker = review.getAsJsonArray("blockers").single().asJsonObject
        assertEquals(listOf("B1", "fix it", true), listOf(blocker["id"].asString, blocker["text"].asString, blocker["resolved"].asBoolean))
    }

    @Test
    fun `a plan without sections omits empty fields`() {
        val planned = structure.createFolder(null, "p", "plan", dirs = listOf(Path.of("/plan").toString()), plan = Plan())
        val json = JsonParser.parseString(planned.planJson(planned.find("p")!!, emptyList(), emptyMap(), PlanManagers(), zone)).asJsonObject
        listOf("constraints", "review", "questions", "decisions", "requirements", "milestones").forEach { kotlin.test.assertFalse(json.has(it), it) }
    }

    @Test
    fun `plan json supports compact mode, status filter, milestone filter, single task view and compact apply report`() {
        val plan = Plan(
            description = "Long ideal state",
            constraints = "Long constraints",
            decisions = listOf(Decision("D1", "2026-12-01", "d")),
            requirements = listOf(Requirement("R1", "r", EvalKind.CODE, listOf("T2"), listOf("commit abcdef1"))),
            milestones = listOf(
                Milestone("M1", "Phase 1", tasks = listOf(
                    PlanTask("T2", "Done one", PlanStatus.DONE, description = "desc2"),
                    PlanTask("T3", "Waiting one", PlanStatus.WAITING, next = "review PR", description = "desc3"),
                ), description = "m1 desc"),
                Milestone("M4", "Phase 2", tasks = listOf(PlanTask("T5", "Pending one", PlanStatus.PENDING))),
            ),
            next = mapOf("D" to 2, "R" to 2, "Q" to 2),
            questions = listOf(PlanQuestion("Q1", "2026-12-01", "Which DB?")),
        )
        val planned = structure.copy(nextId = 6).createFolder(null, "p", "plan", plan = plan)
        val folder = planned.find("p")!!

        val compact = JsonParser.parseString(planned.planJson(folder, emptyList(), emptyMap(), PlanManagers(), zone, compact = true)).asJsonObject
        assertTrue(!compact.has("description"))
        assertTrue(!compact.has("constraints"))
        assertTrue(!compact.has("questions"))
        assertTrue(!compact.has("decisions"))
        assertEquals(1, compact["openQuestions"].asInt)
        assertEquals(1, compact["decisionsCount"].asInt)
        assertEquals("1/1 proven", compact["requirementsSummary"].asString)
        assertTrue(!compact.getAsJsonArray("milestones")[0].asJsonObject.has("description"))

        val waiting = JsonParser.parseString(planned.planJson(folder, emptyList(), emptyMap(), PlanManagers(), zone, statusFilter = "waiting")).asJsonObject
        assertEquals(1, waiting.getAsJsonArray("milestones").size())
        assertEquals(listOf("T3"), waiting.getAsJsonArray("milestones")[0].asJsonObject.getAsJsonArray("tasks").map { it.asJsonObject["id"].asString })

        val open = JsonParser.parseString(planned.planJson(folder, emptyList(), emptyMap(), PlanManagers(), zone, statusFilter = "open")).asJsonObject
        assertEquals(2, open.getAsJsonArray("milestones").size())

        val oneMilestone = JsonParser.parseString(planned.planJson(folder, emptyList(), emptyMap(), PlanManagers(), zone, milestoneFilter = "M4")).asJsonObject
        assertEquals(listOf("M4"), oneMilestone.getAsJsonArray("milestones").map { it.asJsonObject["id"].asString })

        val oneTask = JsonParser.parseString(planned.planJson(folder, emptyList(), emptyMap(), PlanManagers(), zone, taskFilter = "T3")).asJsonObject
        assertEquals("M1", oneTask["milestone"].asString)
        assertEquals("desc3", oneTask.getAsJsonObject("task")["description"].asString)

        val report = dev.myair.folders.PlanChanges.applyWithReport(planned, "p", """[{"op":"add_task","milestone":"M4","title":"New"},{"op":"update","id":"T3","status":"done"}]""", java.time.LocalDate.of(2026, 12, 1))
        val applyJson = JsonParser.parseString(report.folders.planApplyJson(report.folders.find("p")!!, report)).asJsonObject
        assertEquals(listOf("T6"), applyJson.getAsJsonArray("created").map { it.asString })
        assertEquals(listOf("T3"), applyJson.getAsJsonArray("updated").map { it.asString })
        assertEquals("2/4", applyJson["progress"].asString)
    }

    @Test
    fun `session tail json carries live status, changed files and last N turns`() {
        val s = session("s1", "Worker", "/shop", now).copy(changedFiles = listOf(Path.of("a.kt"), Path.of("b.kt")))
        val live = LiveSession(1, "cli", SessionStatus.IDLE, null, java.time.Instant.EPOCH, Path.of("/shop"), java.time.Instant.EPOCH)
        val turns = (1..5).map { dev.myair.claude.ReplyTurn(it, "p$it", now.toInstant(), listOf("reply $it")) }
        val json = JsonParser.parseString(sessionTailJson(s, live, turns, 2, zone)).asJsonObject
        assertEquals("idle", json["liveStatus"].asString)
        assertEquals(5, json["totalTurns"].asInt)
        assertEquals(listOf("a.kt", "b.kt"), json.getAsJsonArray("changedFiles").map { it.asString })
        assertEquals(listOf(4, 5), json.getAsJsonArray("turns").map { it.asJsonObject["index"].asInt })
    }

    @Test
    fun `the manager set json hints at the plan's workdir only when the manager runs outside the plan's directories`() {
        val planned = structure.createFolder(null, "p", "plan", dirs = listOf(Path.of("/wt").toString()), plan = Plan())
        val folder = planned.find("p")!!
        fun json(cwd: String, f: Folder = folder) = JsonParser.parseString(managerSetJson("plan", f, PlanManager("m", Path.of(cwd), Path.of(cwd)), "old")).asJsonObject
        val outside = json("/main")
        assertEquals(listOf("plan", "old", "m"), listOf(outside["plan"].asString, outside["previous"].asString, outside.getAsJsonObject("manager")["id"].asString))
        assertTrue("set_workdir of 'plan'" in outside["hint"].asString)
        assertTrue(!json("/wt/sub").has("hint"))
        assertTrue(!json("/main", folder.copy(workdir = Path.of("/main").toString())).has("hint"))
    }
}
