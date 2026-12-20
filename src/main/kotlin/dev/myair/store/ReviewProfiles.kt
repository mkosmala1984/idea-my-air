package dev.myair.store

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readText

/** One reviewer of a profile: [prompt] is its first message; a null [model] or [effort] leaves its flag out; a null [profile] is `default`. */
data class Reviewer(val name: String, val prompt: String, val model: String? = null, val effort: String? = null, val profile: String? = null) {
    init {
        require(name.isNotBlank() && prompt.isNotBlank()) { "reviewer $name has a blank name or prompt" }
        require(model == null || model.isNotBlank()) { "model of reviewer $name is blank" }
        require(effort == null || effort in EFFORTS) { "effort of reviewer $name is $effort, not one of $EFFORTS" }
        require(profile == null || profile.isNotBlank()) { "profile of reviewer $name is blank" }
    }
}

data class ReviewProfile(val name: String, val reviewers: List<Reviewer>) {
    init {
        require(name.isNotBlank()) { "review profile name is blank" }
    }
}

fun checkReviewProfiles(profiles: List<ReviewProfile>, source: Path = Path.of("review-profiles.json")) {
    for (p in profiles) {
        check(p.reviewers.map { it.name }.toSet().size == p.reviewers.size) { "$source: reviewer names repeat in ${p.name}" }
    }
    check(profiles.map { it.name }.toSet().size == profiles.size) { "$source: profile names repeat: ${profiles.map { it.name }}" }
}

fun reviewProfilesJson(profiles: List<ReviewProfile>, source: Path = Path.of("review-profiles.json")): String {
    checkReviewProfiles(profiles, source)
    val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    return gson.toJson(mapOf("profiles" to profiles))
}

/** Parses either `{"profiles":[...]}` or a bare JSON array `[...]` of reviewer profiles. */
fun parseReviewProfilesInput(text: String, source: Path = Path.of("review-profiles.json")): List<ReviewProfile> {
    val element = JsonParser.parseString(text)
    val wrapped = if (element.isJsonArray) """{"profiles":$text}""" else text
    return parseReviewProfiles(wrapped, source)
}

fun parseReviewProfiles(text: String, source: Path = Path.of("review-profiles.json")): List<ReviewProfile> {
    val root = Keys(JsonParser.parseString(text), "profiles file", source, setOf("profiles"))
    return root.array("profiles").map { p ->
        val profile = Keys(p, "profile", source, setOf("name", "reviewers"))
        ReviewProfile(
            profile.string("name"),
            profile.array("reviewers").map {
                Keys(it, "reviewer", source, setOf("name", "prompt"), setOf("model", "effort", "profile")).run {
                    Reviewer(string("name"), string("prompt"), if (has("model")) string("model") else null, if (has("effort")) string("effort") else null, if (has("profile")) string("profile") else null)
                }
            },
        )
    }.also { checkReviewProfiles(it, source) }
}

/** `~/.my-air/review-profiles.json`, parsed again only when the file's time or size changes. */
class ReviewProfileStore(val file: Path) {
    private var cached: Pair<Pair<FileTime, Long>, Result<List<ReviewProfile>>>? = null

    /** A failure carries what is wrong with the file; a missing file means no profiles. */
    @Synchronized
    fun read(): Result<List<ReviewProfile>> {
        if (!file.exists()) return Result.success(emptyList())
        val stamp = file.getLastModifiedTime() to file.fileSize()
        cached?.takeIf { it.first == stamp }?.let { return it.second }
        return runCatching { parseReviewProfiles(file.readText(), file) }.also { cached = stamp to it }
    }

    @Synchronized
    fun write(profiles: List<ReviewProfile>) {
        file.parent.createDirectories()
        writeAtomically(file, reviewProfilesJson(profiles, file))
        cached = null
    }

    companion object {
        val INSTANCE = ReviewProfileStore(Homes.myAir.resolve("review-profiles.json"))
    }
}
