package io.github.beingnoability.uvuplayer.archguard.psi

import io.github.beingnoability.uvuplayer.archguard.model.LineIndex
import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiWhiteSpace
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtEscapeStringTemplateEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtModifierListOwner
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents

private val AUDIT_LINE_COMMENT_REGEX = Regex("//\\s*AUDIT:")

fun KtCallExpression.calleeSimpleName(): String? =
    (calleeExpression as? KtNameReferenceExpression)?.getReferencedName()

fun KtAnnotated.hasAnnotationNamed(shortName: String): Boolean =
    annotationEntries.any { it.shortName?.asString() == shortName }

fun KtAnnotated.isComposable(): Boolean = hasAnnotationNamed("Composable")

fun KtModifierListOwner.isPrivateOrInternal(): Boolean =
    hasModifier(KtTokens.PRIVATE_KEYWORD) || hasModifier(KtTokens.INTERNAL_KEYWORD)

/**
 * Checks effective public visibility (neither this declaration nor any enclosing class/object is private or internal).
 */
fun KtDeclaration.isEffectivelyPublic(): Boolean {
    if (isPrivateOrInternal()) return false
    for (parent in parents) {
        if (parent is KtClassOrObject && parent.isPrivateOrInternal()) {
            return false
        }
    }
    return true
}

/**
 * Returns the start offset of a declaration excluding leading KDoc, comments, and whitespace.
 */
fun KtDeclaration.codeStartOffset(): Int {
    var child: PsiElement? = firstChild
    while (child != null && (child is PsiWhiteSpace || child is PsiComment || child is KDoc)) {
        child = child.nextSibling
    }
    return child?.textRange?.startOffset ?: textRange.startOffset
}

/**
 * Evaluates a static (non-interpolated) string literal expression, or returns null if dynamic/non-string.
 */
fun KtExpression.staticStringLiteralOrNull(): String? {
    var expr: KtExpression? = this
    while (expr is KtParenthesizedExpression) {
        expr = expr.expression
    }
    val template = expr as? KtStringTemplateExpression ?: return null
    val sb = StringBuilder()
    for (entry in template.entries) {
        when (entry) {
            is KtLiteralStringTemplateEntry -> sb.append(entry.text)
            is KtEscapeStringTemplateEntry -> sb.append(entry.unescapedValue)
            else -> return null
        }
    }
    return sb.toString()
}

/**
 * Strips all Kotlin PSI comments while preserving line count and 1-based line offsets.
 */
fun stripKotlinCommentsPreservingLines(ktFile: KtFile): String {
    val text = ktFile.text
    val comments = ktFile.collectDescendantsOfType<PsiComment>()
    if (comments.isEmpty()) return text
    val chars = text.toCharArray()
    for (comment in comments) {
        val range = comment.textRange
        val end = range.endOffset.coerceAtMost(chars.size)
        for (i in range.startOffset until end) {
            if (chars[i] != '\n') {
                chars[i] = ' '
            }
        }
    }
    return String(chars)
}

/**
 * Returns the simple name of a type reference (stripping nullability, type arguments, and package qualifiers).
 */
fun KtTypeReference.simpleTypeName(): String {
    val raw = normalizeWithoutComments(this)
        .substringBefore('<')
        .removeSuffix("?")
        .trim()
    return raw.substringAfterLast('.')
}

/**
 * Formats a PSI subtree to a deterministic single-line string with comments stripped and whitespace normalized.
 */
fun normalizeWithoutComments(element: PsiElement): String {
    val sb = StringBuilder()
    fun appendLeaves(node: PsiElement) {
        if (node is PsiComment || node is KDoc) return
        val first = node.firstChild
        if (first == null) {
            sb.append(node.text)
            return
        }
        var curr: PsiElement? = first
        while (curr != null) {
            appendLeaves(curr)
            curr = curr.nextSibling
        }
    }
    appendLeaves(element)
    return sb.toString()
        .replace(Regex("\\s+"), " ")
        .replace(" <", "<")
        .replace("< ", "<")
        .replace(" >", ">")
        .replace(" ,", ",")
        .replace("( ", "(")
        .replace(" )", ")")
        .replace(" ?", "?")
        .replace(" .", ".")
        .replace(". ", ".")
        .trim()
}

/**
 * Checks whether an annotation at [annotationLine] has an adjacent `// AUDIT:` comment on the same line
 * or in contiguous preceding `//` comment lines (allowing stacked `@...` annotations directly above).
 */
fun hasAdjacentKotlinAuditComment(
    ktFile: KtFile,
    lineIndex: LineIndex,
    annotationLine: Int,
): Boolean {
    val auditCommentLines = HashSet<Int>()
    for (comment in ktFile.collectDescendantsOfType<PsiComment>()) {
        if (AUDIT_LINE_COMMENT_REGEX.containsMatchIn(comment.text)) {
            val startLine = lineIndex.lineOfOffset(comment.textRange.startOffset)
            val endLine = lineIndex.lineOfOffset((comment.textRange.endOffset - 1).coerceAtLeast(comment.textRange.startOffset))
            for (line in startLine..endLine) {
                auditCommentLines.add(line)
            }
        }
    }
    if (annotationLine in auditCommentLines) return true
    var cursor = annotationLine - 1
    while (cursor >= 1) {
        if (cursor in auditCommentLines) return true
        val trimmed = lineIndex.lineText(cursor).trim()
        if (trimmed.startsWith("//") || trimmed.startsWith("@")) {
            cursor -= 1
        } else {
            break
        }
    }
    return false
}

/**
 * Returns the immediate qualified receiver expression if [call] is the selector of a dot/safe qualified expression.
 */
fun KtCallExpression.qualifiedReceiverOrNull(): KtExpression? {
    val parent = parent as? KtQualifiedExpression ?: return null
    return if (parent.selectorExpression == this) parent.receiverExpression else null
}

/**
 * Returns the annotation entry's value argument expressions, or empty list if none.
 */
fun KtAnnotationEntry.argumentExpressions(): List<KtExpression> =
    valueArgumentList?.arguments?.mapNotNull { it.getArgumentExpression() }.orEmpty()
