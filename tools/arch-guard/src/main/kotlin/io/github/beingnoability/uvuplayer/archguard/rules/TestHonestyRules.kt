package io.github.beingnoability.uvuplayer.archguard.rules

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.calleeSimpleName
import io.github.beingnoability.uvuplayer.archguard.psi.codeStartOffset
import io.github.beingnoability.uvuplayer.archguard.psi.hasAnnotationNamed
import io.github.beingnoability.uvuplayer.archguard.psi.staticStringLiteralOrNull
import io.github.beingnoability.uvuplayer.archguard.scan.RepoSnapshot
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents

object TestHonestyRules {
    private val SAFE_SCOPE_FUNCTIONS = setOf("let", "also", "run", "apply")

    fun checkUg19NoEscapingConditionalAssertions(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()

        for (file in snapshot.testKotlinFiles) {
            val ktFile = file.ktFile
            val lineIndex = file.lineIndex

            // 1. Forbid ?.let / ?.also / ?.run / ?.apply containing assert*/fail/expect
            for (safe in ktFile.collectDescendantsOfType<KtSafeQualifiedExpression>()) {
                val call = safe.selectorExpression as? KtCallExpression ?: continue
                val callee = call.calleeSimpleName() ?: continue
                if (callee !in SAFE_SCOPE_FUNCTIONS) continue

                val lambdas = extractLambdas(call)
                val escapingAssert = lambdas.firstNotNullOfOrNull { findAnyAssertionCall(it) }
                if (escapingAssert != null) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_19,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(safe.textRange.startOffset),
                            message = "Safe-call '?.$callee { ... }' wraps assertion '${escapingAssert.calleeSimpleName()}()' and silently skips if receiver is null; use assertNotNull() first.",
                        ),
                    )
                }
            }

            // 2. Forbid unbalanced conditional assertions (then-only or else-only without asserting/throwing counterpart)
            for (ifExpr in ktFile.collectDescendantsOfType<KtIfExpression>()) {
                val thenBranch = ifExpr.then ?: continue
                val elseBranch = ifExpr.`else`

                val thenPositive = findPositiveAssertionCall(thenBranch)
                if (thenPositive != null) {
                    if (elseBranch != null && containsAssertionOrThrow(elseBranch)) {
                        continue
                    }
                    if (isExemptDataDrivenMapCheck(ifExpr)) {
                        continue
                    }

                    val detail = if (elseBranch == null) "has no else branch" else "else branch has no assert*/fail/expect/throw"
                    violations.add(
                        Violation(
                            rule = RuleId.UG_19,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(ifExpr.textRange.startOffset),
                            message = "Conditional 'if' wraps assertion '${thenPositive.calleeSimpleName()}()' and $detail.",
                        ),
                    )
                    continue
                }

                if (elseBranch != null) {
                    val elsePositive = findPositiveAssertionCall(elseBranch)
                    if (elsePositive != null && !containsAssertionOrThrow(thenBranch)) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_19,
                                path = file.relativePath,
                                line = lineIndex.lineOfOffset(ifExpr.textRange.startOffset),
                                message = "Conditional 'if' wraps assertion '${elsePositive.calleeSimpleName()}()' in else branch while then branch has no assert*/fail/expect/throw.",
                            ),
                        )
                    }
                }
            }
        }

        return violations
    }

    fun checkUg20NoAssertionFreeTests(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()

        for (file in snapshot.testKotlinFiles) {
            val allFunctions = file.ktFile.collectDescendantsOfType<KtNamedFunction>()

            // Build 1-hop map of non-@Test helper functions in the same file that directly invoke assert*/fail/expect
            val assertingHelpers = HashSet<String>()
            for (fn in allFunctions) {
                if (fn.hasAnnotationNamed("Test")) continue
                val name = fn.name ?: continue
                val body = fn.bodyExpression ?: continue
                if (findAnyAssertionCall(body) != null) {
                    assertingHelpers.add(name)
                }
            }

            for (fn in allFunctions) {
                if (!fn.hasAnnotationNamed("Test")) continue
                val body = fn.bodyExpression
                val hasDirectAssertion = body != null && findAnyAssertionCall(body) != null
                val hasOneHopHelper = body != null && body.collectDescendantsOfType<KtCallExpression>().any { call ->
                    val callee = call.calleeSimpleName()
                    callee != null && callee in assertingHelpers
                }
                if (!hasDirectAssertion && !hasOneHopHelper) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_20,
                            path = file.relativePath,
                            line = file.lineIndex.lineOfOffset(fn.codeStartOffset()),
                            message = "@Test function '${fn.name ?: "<anonymous>"}' invokes no assert*/fail/expect directly or via a 1-hop same-file helper.",
                        ),
                    )
                }
            }
        }

        return violations
    }

    private fun extractLambdas(call: KtCallExpression): List<KtLambdaExpression> {
        val out = ArrayList<KtLambdaExpression>()
        call.lambdaArguments.mapNotNullTo(out) { it.getLambdaExpression() }
        call.valueArguments.mapNotNullTo(out) { it.getArgumentExpression() as? KtLambdaExpression }
        return out
    }

    private fun isAnyAssertionCall(call: KtCallExpression): Boolean {
        val name = call.calleeSimpleName() ?: return false
        return name.startsWith("assert") || name == "fail" || name == "expect"
    }

    private fun isPositiveAssertionCall(call: KtCallExpression): Boolean {
        val name = call.calleeSimpleName() ?: return false
        return name.startsWith("assert") || name == "expect"
    }

    private fun findAnyAssertionCall(scope: PsiElement): KtCallExpression? =
        scope.collectDescendantsOfType<KtCallExpression>().firstOrNull { isAnyAssertionCall(it) }

    private fun findPositiveAssertionCall(scope: PsiElement): KtCallExpression? =
        scope.collectDescendantsOfType<KtCallExpression>().firstOrNull { isPositiveAssertionCall(it) }

    private fun containsAssertionOrThrow(scope: PsiElement): Boolean =
        findAnyAssertionCall(scope) != null || scope.collectDescendantsOfType<KtThrowExpression>().isNotEmpty()

    private fun isExemptDataDrivenMapCheck(ifExpr: KtIfExpression): Boolean {
        val cond = ifExpr.condition as? KtBinaryExpression ?: return false
        if (cond.operationToken != KtTokens.IN_KEYWORD) return false
        val left = cond.left ?: return false
        if (left.staticStringLiteralOrNull() == null) return false
        if (cond.right == null) return false

        val enclosingTest = ifExpr.parents
            .filterIsInstance<KtNamedFunction>()
            .firstOrNull { it.hasAnnotationNamed("Test") }
            ?: return false
        val body = enclosingTest.bodyExpression ?: return false
        return hasUnconditionalAssertion(body)
    }

    /**
     * Checks whether [scope] contains at least one assert, fail, or expect call outside conditional branches
     * (`if`, `when`, and safe-call `?.let`/`?.also`/`?.run`/`?.apply`).
     */
    private fun hasUnconditionalAssertion(scope: KtExpression): Boolean {
        var found = false

        fun visit(node: PsiElement) {
            if (found) return
            when (node) {
                is KtIfExpression,
                is KtWhenExpression,
                -> return

                is KtSafeQualifiedExpression -> {
                    val call = node.selectorExpression as? KtCallExpression
                    if (call != null && call.calleeSimpleName() in SAFE_SCOPE_FUNCTIONS) {
                        return
                    }
                }

                is KtCallExpression -> {
                    if (isAnyAssertionCall(node)) {
                        found = true
                        return
                    }
                }
            }
            var child = node.firstChild
            while (child != null && !found) {
                visit(child)
                child = child.nextSibling
            }
        }

        visit(scope)
        return found
    }
}
