package dev.myair.review

import dev.myair.store.BranchReview
import dev.myair.store.Chapter
import dev.myair.store.ChapterRange

/** Coverage statistics of a branch review's File Lenses and viewed progress against the branch's changed files. */
data class ReviewCoverage(
    val total: Int,
    val viewed: Int,
    val unexplained: Int,
    val percent: Int,
)

/** Distinct repository-relative paths covered by [this] chapter, either whole-file ([Chapter.files]) or by slice ([Chapter.ranges]), preserving first-seen order. */
fun Chapter.coveredFiles(): List<String> = (files + ranges.map { it.file }).distinct()

/** Line ranges [this] chapter assigns to [file]. */
fun Chapter.rangesFor(file: String): List<ChapterRange> = ranges.filter { it.file == file }

/** Formats one or more line ranges concisely, e.g. `L10-42` or `L10-20, L55`. */
fun formatChapterRanges(ranges: List<ChapterRange>): String =
    ranges.joinToString(", ") { if (it.start == it.end) "L${it.start}" else "L${it.start}-${it.end}" }

/** All repository-relative paths covered by at least one chapter of [review]. */
fun explainedFiles(review: BranchReview): Set<String> = review.chapters.flatMap { it.coveredFiles() }.toSet()

/** Changed paths not covered by any chapter of [review], preserving the input order. */
fun uncategorizedFiles(review: BranchReview, changedPaths: Collection<String>): List<String> {
    val covered = explainedFiles(review)
    return changedPaths.filter { it !in covered }
}

/** Counts total changed files, how many of them are marked viewed, how many remain uncategorized, and viewed percentage. */
fun reviewCoverage(review: BranchReview, changedPaths: Collection<String>): ReviewCoverage {
    val distinct = changedPaths.distinct()
    val total = distinct.size
    val covered = explainedFiles(review)
    val viewedCount = distinct.count { it in review.viewed }
    val unexplained = distinct.count { it !in covered }
    val percent = if (total == 0) 100 else (viewedCount * 100) / total
    return ReviewCoverage(total = total, viewed = viewedCount, unexplained = unexplained, percent = percent)
}
