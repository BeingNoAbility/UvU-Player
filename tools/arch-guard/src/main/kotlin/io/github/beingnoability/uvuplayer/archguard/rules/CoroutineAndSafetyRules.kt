package io.github.beingnoability.uvuplayer.archguard.rules

import io.github.beingnoability.uvuplayer.archguard.analysis.SuspendIndex
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.calleeSimpleName
import io.github.beingnoability.uvuplayer.archguard.psi.simpleTypeName
import io.github.beingnoability.uvuplayer.archguard.psi.staticStringLiteralOrNull
import io.github.beingnoability.uvuplayer.archguard.scan.RepoSnapshot
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnonymousInitializer
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCatchClause
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFinallySection
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents

object CoroutineAndSafetyRules {
    private val RUN_BLOCKING_ALLOWED_FILES = setOf(
        "Media3PlayerEngine.kt",
        "MpvPlayerEngine.kt",
        "AndroidAppLogger.kt",
        "TvLanQrBridgeServer.kt",
    )

    private val HOST_RECEIVER_REGEX = Regex("(?i).*(host|authority|endpoint|addr|server).*")

    private val STRING_TRANSFORM_CALLS = setOf(
        "trim",
        "trimStart",
        "trimEnd",
        "lowercase",
        "uppercase",
        "orEmpty",
        "toString",
        "removePrefix",
        "removeSuffix",
        "substringAfter",
        "substringBefore",
        "substringAfterLast",
        "substringBeforeLast",
        "replace",
    )

    fun checkUg09RunCatchingSuspendSwallow(
        snapshot: RepoSnapshot,
        suspendIndex: SuspendIndex,
    ): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            for (call in file.ktFile.collectDescendantsOfType<KtCallExpression>()) {
                if (call.calleeSimpleName() != "runCatching") continue
                if (isInsideFinallySection(call)) continue
                if (!suspendIndex.isInSuspendContext(call)) continue

                val lambdaBody = extractCallLambdaBody(call) ?: continue
                val suspendCall = suspendIndex.findDirectSuspendCall(lambdaBody, file) ?: continue
                val susName = suspendCall.calleeSimpleName() ?: "suspend"
                violations.add(
                    Violation(
                        rule = RuleId.UG_09,
                        path = file.relativePath,
                        line = file.lineIndex.lineOfOffset(call.textRange.startOffset),
                        message = "runCatching inside suspend/coroutine context invokes suspend call '$susName()' and would swallow CancellationException; use runSuspendCatching or explicit try/catch.",
                    ),
                )
            }
        }
        return violations
    }

    fun checkUg10CatchCancellationRethrow(
        snapshot: RepoSnapshot,
        suspendIndex: SuspendIndex,
    ): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            for (tryExpr in file.ktFile.collectDescendantsOfType<KtTryExpression>()) {
                if (!suspendIndex.isInSuspendContext(tryExpr)) continue
                val suspendCall = suspendIndex.findDirectSuspendCall(tryExpr.tryBlock, file) ?: continue
                val susName = suspendCall.calleeSimpleName() ?: "suspend"

                var seenCancellationCatch = false
                for (clause in tryExpr.catchClauses) {
                    val caughtType = clause.catchParameter?.typeReference?.simpleTypeName() ?: continue
                    if (caughtType == "CancellationException") {
                        seenCancellationCatch = true
                        continue
                    }
                    if (caughtType != "Throwable" && caughtType != "Exception") continue
                    if (seenCancellationCatch) continue

                    val body = clause.catchBody
                    val paramName = clause.catchParameter?.name
                    if (body != null && (rethrowsCancellationException(body, paramName) || callsEnsureActive(body))) {
                        continue
                    }

                    violations.add(
                        Violation(
                            rule = RuleId.UG_10,
                            path = file.relativePath,
                            line = file.lineIndex.lineOfOffset(clause.textRange.startOffset),
                            message = "catch ($caughtType) around suspend call '$susName()' must rethrow CancellationException or call ensureActive().",
                        ),
                    )
                }
            }
        }
        return violations
    }

    fun checkUg11EmptyCatchBangBangForbiddenPrimitives(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            val ktFile = file.ktFile
            val lineIndex = file.lineIndex

            val importsThreadSleep = ktFile.importDirectives.any { imp ->
                val p = imp.importPath?.pathStr
                p == "java.lang.Thread.sleep" || p == "java.lang.Thread.*"
            }
            val importsUnconfined = ktFile.importDirectives.any { imp ->
                val p = imp.importPath?.pathStr
                p == "kotlinx.coroutines.Dispatchers.Unconfined" || p == "kotlinx.coroutines.Dispatchers.*"
            }

            // 1. Empty catch blocks (comments-only still count as empty)
            for (clause in ktFile.collectDescendantsOfType<KtCatchClause>()) {
                val body = clause.catchBody
                val isEmpty = body == null || (body is KtBlockExpression && body.statements.isEmpty())
                if (isEmpty) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_11,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(clause.textRange.startOffset),
                            message = "Empty catch block is forbidden in src/main.",
                        ),
                    )
                }
            }

            // 2. Non-null assertion operator !!
            for (postfix in ktFile.collectDescendantsOfType<KtPostfixExpression>()) {
                if (postfix.operationReference.text == "!!") {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_11,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(postfix.operationReference.textRange.startOffset),
                            message = "Non-null assertion '!!' is forbidden in src/main.",
                        ),
                    )
                }
            }

            // 3. GlobalScope, Thread.sleep, Dispatchers.Unconfined
            for (ref in ktFile.collectDescendantsOfType<KtNameReferenceExpression>()) {
                if (isInsideImportOrPackage(ref)) continue
                val name = ref.getReferencedName()
                if (name == "GlobalScope") {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_11,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(ref.textRange.startOffset),
                            message = "GlobalScope is forbidden in src/main.",
                        ),
                    )
                } else if (name == "Unconfined" && importsUnconfined && !isSelectorOfQualified(ref)) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_11,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(ref.textRange.startOffset),
                            message = "Dispatchers.Unconfined is forbidden in src/main.",
                        ),
                    )
                }
            }

            for (qualified in ktFile.collectDescendantsOfType<KtQualifiedExpression>()) {
                if (isInsideImportOrPackage(qualified)) continue
                val receiverText = qualified.receiverExpression.text.trim()
                val selector = qualified.selectorExpression

                if (selector is KtCallExpression && selector.calleeSimpleName() == "sleep" &&
                    (receiverText == "Thread" || receiverText.endsWith(".Thread"))
                ) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_11,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(qualified.textRange.startOffset),
                            message = "Thread.sleep() is forbidden in src/main.",
                        ),
                    )
                }

                if (selector is KtNameReferenceExpression && selector.getReferencedName() == "Unconfined" &&
                    (receiverText == "Dispatchers" || receiverText.endsWith(".Dispatchers"))
                ) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_11,
                            path = file.relativePath,
                            line = lineIndex.lineOfOffset(qualified.textRange.startOffset),
                            message = "Dispatchers.Unconfined is forbidden in src/main.",
                        ),
                    )
                }
            }

            if (importsThreadSleep) {
                for (call in ktFile.collectDescendantsOfType<KtCallExpression>()) {
                    if (call.calleeSimpleName() == "sleep" && !isSelectorOfQualified(call)) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_11,
                                path = file.relativePath,
                                line = lineIndex.lineOfOffset(call.textRange.startOffset),
                                message = "Thread.sleep() is forbidden in src/main.",
                            ),
                        )
                    }
                }
            }
        }
        return violations
    }

    fun checkUg12RunBlockingRestriction(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            for (call in file.ktFile.collectDescendantsOfType<KtCallExpression>()) {
                if (call.calleeSimpleName() != "runBlocking") continue
                val line = file.lineIndex.lineOfOffset(call.textRange.startOffset)

                val forbiddenPath = file.relativePath.startsWith("androidApp/") ||
                    file.relativePath.startsWith("ext-") ||
                    file.relativePath.startsWith("source-") ||
                    file.relativePath.contains("/ui/")
                if (forbiddenPath) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_12,
                            path = file.relativePath,
                            line = line,
                            message = "runBlocking is forbidden under ui/, androidApp/, ext-*, or source-*.",
                        ),
                    )
                    continue
                }

                val insideSuspendFun = call.parents.any { parent ->
                    parent is KtNamedFunction && parent.hasModifier(KtTokens.SUSPEND_KEYWORD)
                }
                if (insideSuspendFun) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_12,
                            path = file.relativePath,
                            line = line,
                            message = "runBlocking is forbidden inside a suspend function.",
                        ),
                    )
                    continue
                }

                if (file.fileName !in RUN_BLOCKING_ALLOWED_FILES) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_12,
                            path = file.relativePath,
                            line = line,
                            message = "runBlocking is allowed ONLY in ${RUN_BLOCKING_ALLOWED_FILES.sorted().joinToString(", ")}.",
                        ),
                    )
                    continue
                }

                val enclosingScope = findEnclosingExecutableScope(call)
                val hasMainThreadGuard = enclosingScope
                    .collectDescendantsOfType<KtCallExpression>()
                    .any { it.calleeSimpleName() == "isOnAndroidMainThread" }
                if (!hasMainThreadGuard) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_12,
                            path = file.relativePath,
                            line = line,
                            message = "runBlocking in ${file.fileName} must be guarded by isOnAndroidMainThread() in its enclosing function/block.",
                        ),
                    )
                }
            }
        }
        return violations
    }

    fun checkUg13Ipv6HostSplit(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            for (qualified in file.ktFile.collectDescendantsOfType<KtQualifiedExpression>()) {
                val call = qualified.selectorExpression as? KtCallExpression ?: continue
                val callee = call.calleeSimpleName() ?: continue
                if (callee != "split" && callee != "substringBefore") continue
                if (!hasColonArgument(call)) continue

                val receiverName = extractHostReceiverIdentifier(qualified.receiverExpression) ?: continue
                if (!HOST_RECEIVER_REGEX.matches(receiverName)) continue

                val line = file.lineIndex.lineOfOffset(call.textRange.startOffset)
                if (callee == "split") {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_13,
                            path = file.relativePath,
                            line = line,
                            message = "Calling .split(':') on host/endpoint receiver '$receiverName' breaks IPv6 literals.",
                        ),
                    )
                } else {
                    val enclosingScope = findEnclosingExecutableScope(call)
                    if (!containsStartsWithBracketCheck(enclosingScope)) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_13,
                                path = file.relativePath,
                                line = line,
                                message = "Calling .substringBefore(':') on host/endpoint receiver '$receiverName' requires an IPv6 startsWith(\"[\") guard in the enclosing function.",
                            ),
                        )
                    }
                }
            }
        }
        return violations
    }

    private fun isInsideFinallySection(element: PsiElement): Boolean {
        for (parent in element.parents) {
            when (parent) {
                is KtFinallySection -> return true
                is KtNamedFunction -> return false
                is KtFunctionLiteral -> {
                    // Keep walking through inner lambdas inside finally { ... }
                    continue
                }
            }
        }
        return false
    }

    private fun extractCallLambdaBody(call: KtCallExpression): KtBlockExpression? {
        val trailing = call.lambdaArguments.firstOrNull()?.getLambdaExpression()?.bodyExpression
        if (trailing != null) return trailing
        val argLambda = call.valueArguments
            .mapNotNull { it.getArgumentExpression() as? KtLambdaExpression }
            .lastOrNull()
        return argLambda?.bodyExpression
    }

    private fun rethrowsCancellationException(body: KtExpression, catchParamName: String?): Boolean {
        if (unconditionallyRethrowsParam(body, catchParamName)) return true
        val checksIsCancellation = body.collectDescendantsOfType<KtIsExpression>().any { isExpr ->
            !isExpr.isNegated && isExpr.typeReference?.simpleTypeName() == "CancellationException"
        } || body.collectDescendantsOfType<KtWhenConditionIsPattern>().any { whenIs ->
            !whenIs.isNegated && whenIs.typeReference?.simpleTypeName() == "CancellationException"
        }
        if (!checksIsCancellation) return false
        return body.collectDescendantsOfType<KtThrowExpression>().isNotEmpty()
    }

    private fun unconditionallyRethrowsParam(body: KtExpression, catchParamName: String?): Boolean {
        if (catchParamName.isNullOrEmpty()) return false
        fun isRethrowOfParam(expr: KtExpression): Boolean {
            if (expr !is KtThrowExpression) return false
            val thrown = expr.thrownExpression as? KtNameReferenceExpression ?: return false
            return thrown.getReferencedName() == catchParamName
        }
        if (isRethrowOfParam(body)) return true
        if (body is KtBlockExpression) {
            return body.statements.any { isRethrowOfParam(it) }
        }
        return false
    }

    private fun callsEnsureActive(body: KtExpression): Boolean =
        body.collectDescendantsOfType<KtCallExpression>().any { it.calleeSimpleName() == "ensureActive" }

    private fun isInsideImportOrPackage(element: PsiElement): Boolean =
        element.parents.any { it is KtImportDirective || it is KtPackageDirective }

    private fun isSelectorOfQualified(element: PsiElement): Boolean {
        val parent = element.parent as? KtQualifiedExpression ?: return false
        return parent.selectorExpression == element
    }

    private fun findEnclosingExecutableScope(element: PsiElement): PsiElement {
        for (parent in element.parents) {
            if (parent is KtNamedFunction || parent is KtPropertyAccessor || parent is KtAnonymousInitializer) {
                return parent
            }
        }
        return element.containingFile
    }

    private fun hasColonArgument(call: KtCallExpression): Boolean =
        call.valueArguments.any { arg ->
            val expr = arg.getArgumentExpression() ?: return@any false
            isColonCharOrStringLiteral(expr)
        }

    private fun isColonCharOrStringLiteral(expr: KtExpression): Boolean {
        var current: KtExpression? = expr
        while (current is KtParenthesizedExpression) {
            current = current.expression
        }
        if (current is KtConstantExpression && current.text == "':'") return true
        return current?.staticStringLiteralOrNull() == ":"
    }

    private fun extractHostReceiverIdentifier(expr: KtExpression): String? {
        var current: KtExpression? = expr
        while (current != null) {
            current = when (current) {
                is KtParenthesizedExpression -> current.expression
                is KtPostfixExpression -> current.baseExpression
                is KtQualifiedExpression -> {
                    val sel = current.selectorExpression
                    if (sel is KtCallExpression && sel.calleeSimpleName() in STRING_TRANSFORM_CALLS) {
                        current.receiverExpression
                    } else {
                        sel
                    }
                }
                is KtNameReferenceExpression -> return current.getReferencedName()
                is KtCallExpression -> return current.calleeSimpleName()
                else -> return null
            }
        }
        return null
    }

    private fun containsStartsWithBracketCheck(scope: PsiElement): Boolean =
        scope.collectDescendantsOfType<KtCallExpression>().any { call ->
            if (call.calleeSimpleName() != "startsWith") return@any false
            val firstArg = call.valueArguments.firstOrNull()?.getArgumentExpression() ?: return@any false
            isOpenBracketLiteral(firstArg)
        }

    private fun isOpenBracketLiteral(expr: KtExpression): Boolean {
        var current: KtExpression? = expr
        while (current is KtParenthesizedExpression) {
            current = current.expression
        }
        if (current is KtConstantExpression && current.text == "'['") return true
        return current?.staticStringLiteralOrNull() == "["
    }
}
