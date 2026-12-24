package dev.myair.reviewview

import dev.myair.editor.FolderKind
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.concurrency.ThreadingAssertions
import dev.myair.actions.Git
import dev.myair.editor.ClaudeSessionVirtualFile
import dev.myair.planview.FolderTabFile
import dev.myair.planview.FolderTabFileSystem
import dev.myair.planview.FolderTabs
import dev.myair.planview.hasManagerTranscript
import dev.myair.planview.managerStart
import dev.myair.review.REVIEW_MANAGER_FIRST_MESSAGE
import dev.myair.review.ReviewService
import dev.myair.review.reviewManagerPrompt
import dev.myair.store.BranchReview
import dev.myair.store.DEFAULT_PROFILE
import dev.myair.store.PlanManager
import java.nio.file.Path
import java.util.UUID

/** The tab of the review of folder [folderId], `myair-review://<folderId>`. */
class ReviewVirtualFile(folderId: String) : FolderTabFile(folderId, "Review") {
    override val kind get() = FolderKind.REVIEW

    override fun getFileSystem() = ReviewFileSystem.instance
}

class ReviewFileSystem : FolderTabFileSystem(PROTOCOL, { ReviewTabs.getInstance().tabs.file(it) }) {
    companion object {
        const val PROTOCOL = "myair-review"

        val instance get() = VirtualFileManager.getInstance().getFileSystem(PROTOCOL) as ReviewFileSystem
    }
}

/**
 * How [review]'s manager starts ([managerStart]): a new one in the review's work tree, its project the main checkout
 * ([mainCheckout] of the work tree, asked only then); a stored one where it was stored. [firstArgs], the arguments left
 * via [FolderTabs.adopt], follow; without them a session with no transcript yet gets [REVIEW_MANAGER_FIRST_MESSAGE] after
 * `--`, a resumed one nothing.
 */
fun reviewManagerStart(
    review: BranchReview, newId: String, mainCheckout: (Path) -> Path, firstArgs: List<String>? = null, hasTranscript: (String, String) -> Boolean,
): Pair<PlanManager, List<String>> {
    val (manager, args) = managerStart(review.manager, newId, review.dir, review.manager?.project ?: mainCheckout(review.dir), DEFAULT_PROFILE, hasTranscript)
    return manager to args + (firstArgs ?: if (args.first() == "--session-id") listOf("--", REVIEW_MANAGER_FIRST_MESSAGE) else emptyList())
}

/** The tab file of each review folder and the file of its manager session ([FolderTabs]); the manager is stored in `review.json`. */
@Service(Service.Level.APP)
class ReviewTabs {
    val tabs = FolderTabs(::ReviewVirtualFile)

    /**
     * The manager session's file of the review of [folderId], kept while `SessionTerminals` has its process, else built
     * again from the review's `manager` (a new session in the review's work tree when there is none, stored in `review.json`
     * and filed in the review folder).
     */
    fun startManager(folderId: String): ClaudeSessionVirtualFile {
        ThreadingAssertions.assertEventDispatchThread()
        tabs.running(folderId)?.let { return it }
        val newId = UUID.randomUUID().toString()
        lateinit var args: List<String>
        val firstArgs = tabs.takeFirstArgs(folderId)
        val manager = checkNotNull(ReviewService.getInstance().update(folderId) { review ->
            val (manager, start) = reviewManagerStart(review, newId, Git::mainCheckout, firstArgs, ::hasManagerTranscript)
            args = start
            review.copy(manager = manager)
        }.manager)
        return tabs.managerFile(folderId, manager, newId, args)
    }

    /** Updates the stored working directory of the review manager of [folderId], if one is stored. */
    fun updateManagerCwd(folderId: String, cwd: Path) {
        ThreadingAssertions.assertEventDispatchThread()
        ReviewService.getInstance().update(folderId) { review ->
            review.copy(manager = review.manager?.copy(cwd = cwd))
        }
        tabs.manager(folderId)?.let { it.cwd = cwd }
    }

    /** The profile to check before the manager of the review of [folderId] starts ([FolderTabs.profileToCheck]); one not made yet is `default`'s. */
    fun profileToCheck(folderId: String): String? =
        tabs.profileToCheck(folderId) { ReviewService.getInstance().review(folderId).manager?.profile ?: DEFAULT_PROFILE }

    /** The review whose manager [file] is; null for any other session's file. */
    fun reviewOf(file: ClaudeSessionVirtualFile): ReviewVirtualFile? = tabs.tabOf(file)

    /** The system prompt of [file] when it is a review's manager, written to a file at every start of its process; else null. */
    fun managerPrompt(file: ClaudeSessionVirtualFile): String? = reviewOf(file)?.folderId?.let {
        reviewManagerPrompt(it, ReviewService.getInstance().review(it))
    }

    companion object {
        fun getInstance(): ReviewTabs = service()
    }
}
