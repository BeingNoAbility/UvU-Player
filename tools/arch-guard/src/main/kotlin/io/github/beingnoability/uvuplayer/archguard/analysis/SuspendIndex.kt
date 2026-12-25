package io.github.beingnoability.uvuplayer.archguard.analysis

import io.github.beingnoability.uvuplayer.archguard.model.ParsedKotlinFile
import io.github.beingnoability.uvuplayer.archguard.psi.calleeSimpleName
import io.github.beingnoability.uvuplayer.archguard.psi.qualifiedReceiverOrNull
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtFunctionLiteral
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtPropertyAccessor
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents

/**
 * Pass 1 index of all `suspend fun` simple names declared across `src/main` plus built-in
 * coroutine / Ktor / SQLDelight suspend APIs, with import-based disambiguation for ambiguous names.
 */
class SuspendIndex(
    val globalSuspendNames: Set<String>,
    private val fileLocalSuspendNames: Map<String, Set<String>>,
    private val fileLocalZeroArgSuspendNames: Map<String, Set<String>>,
) {
    fun localSuspendNamesFor(relativePath: String): Set<String> =
        fileLocalSuspendNames[relativePath].orEmpty()

    fun isSuspendCall(call: KtCallExpression, parsedFile: ParsedKotlinFile): Boolean {
        val callee = call.calleeSimpleName() ?: return false
        val ktFile = parsedFile.ktFile
        val localNames = fileLocalSuspendNames[parsedFile.relativePath].orEmpty()

        // 1. Ambiguous flow terminal operators gated by kotlinx.coroutines.flow import (or same-file suspend decl)
        if (callee in AMBIGUOUS_FLOW_NAMES) {
            if (callee in localNames) return true
            return importsFlowOperator(ktFile, callee)
        }

        // 2. withLock gated strictly by kotlinx.coroutines.sync.withLock (or kotlinx.coroutines.sync.*)
        if (callee == "withLock") {
            if (callee in localNames) return true
            return importsCoroutinesWithLock(ktFile)
        }

        val isKnown = callee in localNames || callee in globalSuspendNames
        if (!isKnown) return false

        // 3. Guard against common JDK / Android / Collection non-suspend collisions
        val receiver = call.qualifiedReceiverOrNull()
        val receiverBase = receiver?.rightmostIdentifierOrNull()
        if (receiverBase != null && receiverBase in NON_SUSPEND_STATIC_RECEIVERS) {
            return false
        }

        val nonLambdaArgCount = call.valueArguments.count { it !is KtLambdaArgument && it.getArgumentExpression() !is KtLambdaExpression }
        val hasLambdaArg = call.lambdaArguments.isNotEmpty() ||
            call.valueArguments.any { it.getArgumentExpression() is KtLambdaExpression }

        if (callee == "execute") {
            if (receiverBase != null && receiverBase.lowercase().contains("executor")) return false
            if (hasLambdaArg && nonLambdaArgCount == 0 && !importsKtorClient(ktFile) && callee !in localNames) {
                return false
            }
        }

        if (callee == "post") {
            if (hasLambdaArg && nonLambdaArgCount == 0 && receiverBase != null &&
                isAndroidHandlerOrViewReceiver(receiverBase)
            ) {
                return false
            }
        }

        val zeroArgLocals = fileLocalZeroArgSuspendNames[parsedFile.relativePath].orEmpty()

        if (callee == "delete" && nonLambdaArgCount == 0 && !hasLambdaArg) {
            if ("delete" !in zeroArgLocals) return false
        }

        if (callee == "get") {
            if (nonLambdaArgCount == 0 && !hasLambdaArg && "get" !in zeroArgLocals) {
                return false
            }
            if (receiverBase != null &&
                receiverBase.firstOrNull()?.isUpperCase() == true &&
                !importsKtorClient(ktFile) &&
                "get" !in localNames
            ) {
                return false
            }
        }

        if (callee in ANDROID_BUNDLE_PREFS_GETTERS && receiverBase != null &&
            isBundleOrPrefsReceiver(receiverBase)
        ) {
            return false
        }

        if (callee in COLLECTION_COLLISION_NAMES && receiverBase != null &&
            isCollectionLikeReceiver(receiverBase)
        ) {
            return false
        }

        if (callee == "remove" && nonLambdaArgCount == 2 && !hasLambdaArg &&
            receiverBase != null && receiverBase.lowercase().endsWith("cache")
        ) {
            return false
        }

        return true
    }

    /**
     * Checks whether [element] executes directly inside a `suspend fun` or coroutine builder lambda,
     * walking through transparent inline stdlib/scope lambdas and stopping at non-coroutine callbacks
     * (such as `Executor.execute { ... }`, `Thread { ... }`, `Handler.post { ... }`, etc.).
     */
    fun isInSuspendContext(element: PsiElement): Boolean {
        for (parent in element.parents) {
            when (parent) {
                is KtFunctionLiteral -> {
                    val ownerCall = enclosingCallForLambda(parent) ?: return false
                    val callee = ownerCall.calleeSimpleName() ?: return false
                    if (callee in COROUTINE_BUILDER_NAMES) return true
                    if (callee in TRANSPARENT_INLINE_LAMBDAS) continue
                    // Non-coroutine / non-inline lambda (e.g., Executor.execute { ... }) breaks suspend context.
                    return false
                }

                is KtNamedFunction -> {
                    return parent.hasModifier(KtTokens.SUSPEND_KEYWORD)
                }

                is KtPropertyAccessor,
                is KtClassOrObject,
                is KtObjectLiteralExpression,
                -> return false
            }
        }
        return false
    }

    /**
     * Returns the first directly invoked suspend call name inside [scope], without descending into
     * nested non-inline / asynchronous lambdas (like `launch { ... }`, `executor.execute { ... }`)
     * or nested non-suspend local functions.
     */
    fun findDirectSuspendCall(scope: PsiElement, parsedFile: ParsedKotlinFile): KtCallExpression? {
        var found: KtCallExpression? = null

        fun visit(node: PsiElement) {
            if (found != null) return

            if (node is KtNamedFunction && node != scope) {
                // Local function declarations are not invoked inline at their declaration site.
                return
            }
            if (node is KtClassOrObject || node is KtObjectLiteralExpression) {
                return
            }
            if (node is KtFunctionLiteral && node != scope) {
                val ownerCall = enclosingCallForLambda(node)
                val callee = ownerCall?.calleeSimpleName()
                // Only inline transparent lambdas execute synchronously inside the current suspend block.
                // Note: suspend builders like `withContext { ... }` are already caught at the KtCallExpression itself!
                if (callee == null || callee !in TRANSPARENT_INLINE_LAMBDAS) {
                    return
                }
            }
            if (node is KtCallExpression && node != scope) {
                if (isSuspendCall(node, parsedFile)) {
                    found = node
                    return
                }
            }

            var child = node.firstChild
            while (child != null && found == null) {
                visit(child)
                child = child.nextSibling
            }
        }

        visit(scope)
        return found
    }

    companion object {
        val BUILTIN_SUSPEND_NAMES: Set<String> = setOf(
            "delay",
            "withContext",
            "withTimeout",
            "withTimeoutOrNull",
            "await",
            "awaitAll",
            "join",
            "joinAll",
            "yield",
            "send",
            "receive",
            "emit",
            "collect",
            "collectLatest",
            "bodyAsText",
            "bodyAsChannel",
            "bodyAsBytes",
            "execute",
            "request",
            "get",
            "post",
            "head",
            "put",
            "delete",
            "prepareGet",
            "preparePost",
            "prepareRequest",
            "awaitFirst",
            "awaitFirstOrNull",
        )

        val AMBIGUOUS_FLOW_NAMES: Set<String> = setOf(
            "first",
            "firstOrNull",
            "single",
            "singleOrNull",
            "last",
            "lastOrNull",
            "toList",
            "count",
        )

        val COROUTINE_BUILDER_NAMES: Set<String> = setOf(
            "launch",
            "async",
            "withContext",
            "coroutineScope",
            "supervisorScope",
            "runBlocking",
            "LaunchedEffect",
            "produceState",
            "withTimeout",
            "withTimeoutOrNull",
        )

        private val TRANSPARENT_INLINE_LAMBDAS: Set<String> = setOf(
            "let",
            "also",
            "apply",
            "run",
            "with",
            "use",
            "forEach",
            "forEachIndexed",
            "map",
            "mapNotNull",
            "mapIndexed",
            "flatMap",
            "filter",
            "filterNot",
            "any",
            "all",
            "none",
            "find",
            "fold",
            "reduce",
            "buildList",
            "buildMap",
            "buildSet",
            "buildString",
            "repeat",
            "takeIf",
            "takeUnless",
            "synchronized",
            "withLock",
            "measureTimeMillis",
            "measureTimedValue",
            "runCatching",
            "runSuspendCatching",
            "runSourceCatching",
            "onSuccess",
            "onFailure",
            "recover",
            "recoverCatching",
            "mapCatching",
            "getOrElse",
        )

        private val NON_SUSPEND_STATIC_RECEIVERS: Set<String> = setOf(
            "Uri",
            "URI",
            "URL",
            "Color",
            "Charset",
            "Log",
            "System",
            "Runtime",
            "Math",
            "Files",
            "Paths",
            "Pattern",
            "Regex",
            "Json",
            "JSONObject",
            "JSONArray",
            "Intent",
            "Bundle",
            "Parcel",
            "Looper",
            "Build",
            "Settings",
            "Environment",
            "MediaStore",
            "DocumentsContract",
            "AudioManager",
            "WindowManager",
            "ContextCompat",
            "ActivityCompat",
            "LocalDate",
            "LocalDateTime",
            "Instant",
            "Duration",
            "UUID",
            "Base64",
            "MessageDigest",
            "Arrays",
            "Collections",
        )

        private val ANDROID_BUNDLE_PREFS_GETTERS: Set<String> = setOf(
            "getString",
            "getInt",
            "getBoolean",
            "getLong",
            "getFloat",
        )

        private val COLLECTION_COLLISION_NAMES: Set<String> = setOf(
            "add",
            "remove",
            "clear",
            "contains",
            "size",
        )

        private val BUNDLE_PREFS_RECEIVERS: Set<String> = setOf(
            "extras",
            "bundle",
            "intent",
            "cursor",
            "prefs",
            "sharedPrefs",
            "sharedPreferences",
            "context",
            "ctx",
            "resources",
            "res",
            "attrs",
            "json",
            "obj",
            "jsonObject",
            "params",
            "args",
            "arguments",
        )

        private val COLLECTION_RECEIVERS: Set<String> = setOf(
            "list",
            "set",
            "map",
            "mutableList",
            "mutableSet",
            "mutableMap",
            "items",
            "entries",
            "results",
            "result",
            "out",
            "output",
            "errors",
            "warnings",
            "keys",
            "values",
            "queue",
            "deque",
            "stack",
            "buffer",
            "buf",
            "sb",
            "builder",
            "headers",
            "listeners",
            "callbacks",
            "jobs",
            "tasks",
            "pending",
            "seen",
            "visited",
            "ids",
            "names",
            "lines",
            "parts",
            "tokens",
            "segments",
            "chunks",
            "files",
            "uris",
            "paths",
            "tracks",
            "subtitles",
            "comments",
            "danmaku",
            "episodes",
            "folders",
            "matches",
            "candidates",
            "nodes",
            "children",
            "parents",
            "flags",
            "tags",
            "options",
            "active",
            "inFlight",
            "snapshot",
        )

        fun build(mainKotlinFiles: List<ParsedKotlinFile>): SuspendIndex {
            val global = HashSet<String>(BUILTIN_SUSPEND_NAMES)
            val perFile = HashMap<String, MutableSet<String>>()
            val perFileZeroArg = HashMap<String, MutableSet<String>>()

            for (file in mainKotlinFiles) {
                for (fn in file.ktFile.collectDescendantsOfType<KtNamedFunction>()) {
                    if (!fn.hasModifier(KtTokens.SUSPEND_KEYWORD)) continue
                    val name = fn.name ?: continue
                    perFile.getOrPut(file.relativePath) { HashSet() }.add(name)
                    if (fn.valueParameters.isEmpty()) {
                        perFileZeroArg.getOrPut(file.relativePath) { HashSet() }.add(name)
                    }
                    // Keep ambiguous flow operators and withLock strictly import-gated globally,
                    // and keep private suspend functions scoped to their declaring file.
                    if (!fn.hasModifier(KtTokens.PRIVATE_KEYWORD) &&
                        name !in AMBIGUOUS_FLOW_NAMES &&
                        name != "withLock"
                    ) {
                        global.add(name)
                    }
                }
            }

            return SuspendIndex(
                globalSuspendNames = global,
                fileLocalSuspendNames = perFile,
                fileLocalZeroArgSuspendNames = perFileZeroArg,
            )
        }

        private fun enclosingCallForLambda(literal: KtFunctionLiteral): KtCallExpression? {
            val lambdaExpr = literal.parent as? KtLambdaExpression ?: return null
            val argParent = lambdaExpr.parent
            return when (argParent) {
                is KtLambdaArgument -> argParent.parent as? KtCallExpression
                is KtValueArgument -> argParent.parent?.parent as? KtCallExpression
                else -> null
            }
        }

        private fun importsFlowOperator(ktFile: KtFile, opName: String): Boolean =
            ktFile.importDirectives.any { directive ->
                val path = directive.importPath?.pathStr ?: return@any false
                path == "kotlinx.coroutines.flow.*" || path == "kotlinx.coroutines.flow.$opName"
            }

        private fun importsCoroutinesWithLock(ktFile: KtFile): Boolean =
            ktFile.importDirectives.any { directive ->
                val path = directive.importPath?.pathStr ?: return@any false
                path == "kotlinx.coroutines.sync.withLock" || path == "kotlinx.coroutines.sync.*"
            }

        private fun importsKtorClient(ktFile: KtFile): Boolean =
            ktFile.importDirectives.any { directive ->
                val path = directive.importPath?.pathStr ?: return@any false
                path.startsWith("io.ktor.client.")
            }

        private fun KtExpression.rightmostIdentifierOrNull(): String? = when (this) {
            is KtNameReferenceExpression -> getReferencedName()
            is KtQualifiedExpression -> selectorExpression?.rightmostIdentifierOrNull()
            else -> null
        }

        private fun isAndroidHandlerOrViewReceiver(name: String): Boolean {
            val lower = name.lowercase()
            return lower == "handler" ||
                lower == "view" ||
                lower == "surface" ||
                lower == "texture" ||
                lower == "overlay" ||
                lower == "decorview" ||
                lower == "root" ||
                lower == "window" ||
                lower.endsWith("handler") ||
                lower.endsWith("view")
        }

        private fun isBundleOrPrefsReceiver(name: String): Boolean =
            name in BUNDLE_PREFS_RECEIVERS ||
                name.lowercase().endsWith("bundle") ||
                name.lowercase().endsWith("prefs") ||
                name.lowercase().endsWith("json")

        private fun isCollectionLikeReceiver(name: String): Boolean {
            if (name in COLLECTION_RECEIVERS) return true
            val lower = name.lowercase()
            return lower.endsWith("list") ||
                lower.endsWith("set") ||
                lower.endsWith("map") ||
                lower.endsWith("queue") ||
                lower.endsWith("deque") ||
                lower.endsWith("buffer")
        }
    }
}
