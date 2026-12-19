package dev.myair.reviewview

import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.GeneratedSourcesFilter
import com.intellij.openapi.roots.TestSourcesFilter
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil
import dev.myair.review.DiffNoiseTag
import dev.myair.review.SemanticFileInfo
import dev.myair.review.classifyFilePath
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.useLines

/**
 * Classifies repository-relative [paths] under [root] using native IntelliJ Platform project roots
 * ([TestSourcesFilter], [GeneratedSourcesFilter]) and PSI AST inspection ([PsiManager]), falling back cleanly
 * to pure path/header heuristics when a file is deleted, binary, or lacks a PSI tree.
 *
 * Must be called off the EDT.
 */
fun classifyProjectFiles(
    project: Project,
    root: Path,
    paths: Collection<String>,
    changedLinesByPath: Map<String, List<IntRange>> = emptyMap(),
): Map<String, SemanticFileInfo> {
    val lfs = LocalFileSystem.getInstance()
    val result = LinkedHashMap<String, SemanticFileInfo>(paths.size)
    for (path in paths) {
        val nio = root.resolve(path)
        val firstLines = runCatching {
            if (nio.exists()) nio.useLines { seq -> seq.take(12).toList() } else emptyList()
        }.getOrDefault(emptyList())
        val info = runReadAction {
            val vf = lfs.findFileByNioFile(nio)
            if (vf == null || !vf.isValid || project.isDisposed) {
                return@runReadAction classifyFilePath(path, firstLines = firstLines)
            }
            val isTest = runCatching { TestSourcesFilter.isTestSources(vf, project) }.getOrDefault(false)
            val isGenerated = runCatching { GeneratedSourcesFilter.isGeneratedSourceByAnyFilter(vf, project) }.getOrDefault(false)
            val psiTags = changedLinesByPath[path]?.takeIf { it.isNotEmpty() }?.let { ranges ->
                classifyPsiChangedRanges(project, vf, ranges)
            }.orEmpty()
            classifyFilePath(
                path = path,
                isTestByIde = isTest,
                isGeneratedByIde = isGenerated,
                firstLines = firstLines,
                psiNoiseTags = psiTags,
            )
        }
        result[path] = info
    }
    return result
}

/**
 * Inspects PSI elements intersecting [changedLines] (1-based inclusive) to determine whether every changed
 * non-whitespace token lies strictly inside import/package declarations or comments.
 */
private fun classifyPsiChangedRanges(
    project: Project,
    vf: com.intellij.openapi.vfs.VirtualFile,
    changedLines: List<IntRange>,
): Set<DiffNoiseTag> {
    val psiFile = PsiManager.getInstance(project).findFile(vf) ?: return emptySet()
    val doc = PsiDocumentManager.getInstance(project).getDocument(psiFile) ?: return emptySet()
    if (doc.lineCount == 0) return emptySet()

    var sawToken = false
    var allImports = true
    var allComments = true

    for (range in changedLines) {
        val startLine = (range.first - 1).coerceIn(0, doc.lineCount - 1)
        val endLine = (range.last - 1).coerceIn(startLine, doc.lineCount - 1)
        val startOffset = doc.getLineStartOffset(startLine)
        val endOffset = doc.getLineEndOffset(endLine)
        var offset = startOffset
        while (offset < endOffset) {
            val leaf = psiFile.findElementAt(offset) ?: break
            val next = leaf.textRange?.endOffset ?: (offset + 1)
            if (leaf !is PsiWhiteSpace && leaf.text.isNotBlank()) {
                sawToken = true
                if (!isInsideImportOrPackage(leaf)) allImports = false
                if (!isInsideComment(leaf)) allComments = false
                if (!allImports && !allComments) return emptySet()
            }
            offset = maxOf(next, offset + 1)
        }
    }

    if (!sawToken) return emptySet()
    return buildSet {
        if (allImports) add(DiffNoiseTag.IMPORTS_ONLY)
        if (allComments) add(DiffNoiseTag.FORMATTING_ONLY)
    }
}

private fun isInsideComment(element: PsiElement): Boolean =
    element is PsiComment || PsiTreeUtil.getParentOfType(element, PsiComment::class.java, false) != null

private fun isInsideImportOrPackage(element: PsiElement): Boolean {
    var cur: PsiElement? = element
    var depth = 0
    while (cur != null && depth < 12) {
        val name = cur.javaClass.simpleName
        if ("Import" in name || "PackageDirective" in name || "PackageStatement" in name) return true
        cur = cur.parent
        depth++
    }
    return false
}
