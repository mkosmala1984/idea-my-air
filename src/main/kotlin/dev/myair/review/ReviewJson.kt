package dev.myair.review

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import dev.myair.claude.SessionStatus
import dev.myair.folders.SessionFolders
import dev.myair.store.BranchReview
import dev.myair.store.toJson

private val GSON = GsonBuilder().serializeNulls().create()

/**
 * What `my_air_review_get` returns: the review of folder [folderId] as `review.json` holds it, without `format`, `next`
 * and `blockers`, plus the folder's path in [structure], the linked plan as its folder's path (null without one or once
 * that folder is gone or holds no plan, as for [linkedPlan]), each finding's `line`, `severity` and derived `maybe_fixed`,
 * each run's derived `status`, and the git facts: `merge_base`, `range` (what a Whole branch run reviews) with its
 * `commits` and `files`, and `stored_base` (`branch.<branch>.myAirBase`).
 */
fun reviewJson(structure: SessionFolders, folderId: String, review: BranchReview, git: ReviewGit?, liveJobs: Map<String, SessionStatus>): String {
    val json = JsonParser.parseString(review.toJson()).asJsonObject
    listOf("format", "next", "blockers").forEach { json.remove(it) }
    json.addProperty("folder", structure.pathOf(folderId))
    json.addProperty("plan", review.plan?.takeIf { linkedPlan(review, structure) != null }?.let(structure::pathOf))
    json["findings"].asJsonArray.zip(review.findings).forEach { (element, finding) ->
        element.asJsonObject.apply {
            addProperty("line", finding.line)
            addProperty("severity", finding.severity.name)
            addProperty("maybe_fixed", maybeFixed(finding, git?.changed?.get(finding.reports.last().commit)))
        }
    }
    json["runs"].asJsonArray.zip(review.runs).forEach { (element, run) -> element.asJsonObject.addProperty("status", runStatus(run, liveJobs).name) }
    json.addProperty("reviewed", reviewedCommit(review))
    json.addProperty("head", git?.head)
    json.addProperty("since_reviewed", git?.sinceReviewed)
    json.addProperty("merge_base", git?.state?.mergeBase)
    json.addProperty("range", git?.range)
    json.addProperty("commits", git?.size?.commits)
    json.addProperty("files", git?.size?.files)
    json.addProperty("stored_base", git?.storedBase)
    json.addProperty("git_error", git?.error)
    if (!json.has("viewed")) json.add("viewed", JsonArray())
    val changedPaths = git?.state?.changes?.map { it.path }
    if (changedPaths != null) {
        val uncat = uncategorizedFiles(review, changedPaths)
        val cov = reviewCoverage(review, changedPaths)
        json.add("uncategorized", JsonArray().apply { uncat.forEach { add(JsonPrimitive(it)) } })
        json.add("coverage", JsonObject().apply {
            addProperty("total", cov.total)
            addProperty("viewed", cov.viewed)
            addProperty("unexplained", cov.unexplained)
            addProperty("percent", cov.percent)
        })
    } else {
        json.add("uncategorized", JsonNull.INSTANCE)
        json.add("coverage", JsonNull.INSTANCE)
    }
    return GSON.toJson(json)
}

/** Compact confirmation for `my_air_review_apply` when `full` is not requested (skips git and full markdown/reports). */
fun reviewApplyJson(structure: SessionFolders, folderId: String, review: BranchReview, applied: Int): String {
    val counts = review.findings.groupingBy { it.state.name }.eachCount()
    val json = JsonObject().apply {
        addProperty("folder", structure.pathOf(folderId))
        addProperty("applied", applied)
        add("findings", JsonObject().apply { counts.forEach { (k, v) -> addProperty(k, v) } })
        addProperty("unresolvedQuestions", review.questions.count { !it.resolved })
        addProperty("viewed", review.viewed.size)
    }
    return GSON.toJson(json)
}

/** What `my_air_review_start` returns. */
fun reviewStartJson(structure: SessionFolders, folderId: String, review: BranchReview): String {
    val json = JsonObject().apply {
        addProperty("id", folderId)
        addProperty("folder", structure.pathOf(folderId))
        addProperty("branch", review.branch)
        addProperty("base", review.base)
        addProperty("dir", review.dir.toString())
        review.pr?.let { addProperty("pr", it) }
        review.plan?.takeIf { linkedPlan(review, structure) != null }?.let { addProperty("plan", structure.pathOf(it)) }
        review.manager?.let { m ->
            add("manager", JsonObject().apply {
                addProperty("id", m.session)
                addProperty("cwd", m.cwd.toString())
                addProperty("project", m.project.toString())
                addProperty("profile", m.profile)
            })
        }
    }
    return GSON.toJson(json)
}
