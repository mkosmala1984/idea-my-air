package dev.myair.sessioninput

import dev.myair.actions.Git
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.io.IOException
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name

/** The most files listed of a directory that is no repository. */
const val MAX_WALKED = 20_000

/**
 * The files under [dir] as `/` separated paths from it: those git tracks or would, or, outside a repository, all but those
 * in hidden directories, up to [limit]. Runs git or walks the disk, so never on the EDT.
 */
fun projectFiles(dir: Path, limit: Int = MAX_WALKED): List<String> =
    if (Git.root(dir) != null) Git.run(dir, "ls-files", "-z", "--cached", "--others", "--exclude-standard").split('\u0000').filter { it.isNotEmpty() }.distinct()
    else walked(dir, limit)

private fun walked(dir: Path, limit: Int): List<String> {
    val found = ArrayList<String>()
    Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(sub: Path, attributes: BasicFileAttributes) =
            if (sub != dir && sub.name.startsWith(".")) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

        override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
            if (found.size == limit) return FileVisitResult.TERMINATE
            found += dir.relativize(file).invariantSeparatorsPathString
            return FileVisitResult.CONTINUE
        }

        // One directory the user may not read must not hide the others.
        override fun visitFileFailed(file: Path, e: IOException) = FileVisitResult.CONTINUE
    })
    return found
}
