package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoroutineAndSafetyRulesTest {
    @Test
    fun ug09DetectsSuspendRunCatchingAndRespectsGatingFinallyAndNonCoroutineLambdas() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/Repo.kt",
                """
                package demo
                class Repo {
                    suspend fun fetchRemote(): String = "ok"
                }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/SafeUsages.kt",
                """
                package demo
                import java.io.File
                import java.util.concurrent.Executor
                import java.util.concurrent.locks.ReentrantLock
                import kotlin.concurrent.withLock

                fun nonSuspendCaller(repo: Repo) {
                    runCatching { "plain" }
                }

                suspend fun safePatterns(
                    repo: Repo,
                    executor: Executor,
                    lock: ReentrantLock,
                    items: List<String>,
                    file: File,
                ) {
                    runCatching { items.firstOrNull { it.isNotEmpty() } }
                    runCatching { lock.withLock { 42 } }
                    runCatching { file.delete() }
                    runCatching { File("/tmp/x").delete() }
                    runCatching { ProviderSingleton.get("ctx") }
                    executor.execute {
                        runCatching { items.size }
                    }
                    try {
                        repo.fetchRemote()
                    } finally {
                        runCatching { repo.fetchRemote() }
                    }
                }

                object ProviderSingleton {
                    fun get(ctx: String): String = ctx
                }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/BadUsages.kt",
                """
                package demo
                import kotlinx.coroutines.CoroutineScope
                import kotlinx.coroutines.delay
                import kotlinx.coroutines.flow.Flow
                import kotlinx.coroutines.flow.first
                import kotlinx.coroutines.launch
                import kotlinx.coroutines.sync.Mutex
                import kotlinx.coroutines.sync.withLock

                suspend fun badCrossFile(repo: Repo) {
                    runCatching { repo.fetchRemote() }
                }

                fun badInLaunch(scope: CoroutineScope) {
                    scope.launch {
                        runCatching { delay(100) }
                    }
                }

                suspend fun badFlowAndMutex(flow: Flow<Int>, mutex: Mutex) {
                    runCatching { flow.first() }
                    runCatching { mutex.withLock { 1 } }
                }
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_09)
        assertEquals(4, report.violations.size, "Violations: ${report.violations}")
        assertTrue(report.violations.all { it.path.endsWith("BadUsages.kt") }, "${report.violations}")
    }

    @Test
    fun ug10EnforcesCancellationExceptionRethrowOrEnsureActive() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/Api.kt",
                "package demo\nsuspend fun fetchStuff(): String = \"ok\"\n",
            )
            .file(
                "player-core/src/main/kotlin/TryCatchCases.kt",
                """
                package demo
                import kotlinx.coroutines.CancellationException
                import kotlinx.coroutines.currentCoroutineContext
                import kotlinx.coroutines.delay
                import kotlinx.coroutines.ensureActive
                import java.io.IOException

                suspend fun okPrecedingCatch() {
                    try {
                        fetchStuff()
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        println(e)
                    }
                }

                suspend fun okIsCheckAndThrow() {
                    try {
                        delay(10)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        println(t)
                    }
                }

                suspend fun okEnsureActive() {
                    try {
                        delay(10)
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        println(e)
                    }
                }

                suspend fun okUnconditionalRethrow() {
                    try {
                        delay(10)
                    } catch (err: Throwable) {
                        println(err)
                        throw err
                    }
                }

                suspend fun okSpecificException() {
                    try {
                        delay(10)
                    } catch (e: IOException) {
                        println(e)
                    }
                }

                suspend fun badSwallowException() {
                    try {
                        fetchStuff()
                    } catch (e: Exception) {
                        println(e)
                    }
                }

                suspend fun badIsCheckWithoutThrow() {
                    try {
                        delay(10)
                    } catch (t: Throwable) {
                        if (t is CancellationException) {
                            println("forgot throw")
                        }
                    }
                }
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_10)
        assertEquals(2, report.violations.size, "Violations: ${report.violations}")
    }

    @Test
    fun ug11FlagsEmptyCatchBangBangAndForbiddenConcurrencyPrimitivesOnlyInCode() = withTempRepo { repo ->
        repo.file(
            "player-core/src/main/kotlin/Safety.kt",
            """
            package demo
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.GlobalScope

            fun safeStringsAndComments() {
                val js = "if (!!data.ok) { GlobalScope; Thread.sleep(1); Dispatchers.Unconfined }"
                // empty catch {} and x!! in comments are fine
                try {
                    println(js)
                } catch (e: Exception) {
                    println(e.message)
                }
            }

            fun badCases(input: String?) {
                try {
                    println(input)
                } catch (e: Exception) {
                    // comment only is still empty!
                }
                val forced = input!!
                val scope = GlobalScope
                Thread.sleep(5)
                val d = Dispatchers.Unconfined
                println(forced.toString() + scope + d)
            }
            """.trimIndent() + "\n",
        )

        val report = repo.runRules(RuleId.UG_11)
        assertEquals(5, report.violations.size, "Violations: ${report.violations}")
    }

    @Test
    fun ug12RestrictsRunBlockingToFourRegisteredFilesWithMainThreadGuard() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/Media3PlayerEngine.kt",
                """
                package demo
                import kotlinx.coroutines.runBlocking
                fun isOnAndroidMainThread(): Boolean = false
                class Media3PlayerEngine {
                    fun close() {
                        if (isOnAndroidMainThread()) return
                        runBlocking { }
                    }
                }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/MpvPlayerEngine.kt",
                """
                package demo
                import kotlinx.coroutines.runBlocking
                class MpvPlayerEngine {
                    fun closeWithoutGuard() = runBlocking { }
                }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/Unregistered.kt",
                """
                package demo
                import kotlinx.coroutines.runBlocking
                fun isOnAndroidMainThread(): Boolean = false
                fun bad() {
                    if (!isOnAndroidMainThread()) runBlocking { }
                }
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/src/main/kotlin/App.kt",
                """
                package app
                import kotlinx.coroutines.runBlocking
                fun boot() { runBlocking { } }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/ui/UiFile.kt",
                """
                package ui
                import kotlinx.coroutines.runBlocking
                fun render() { runBlocking { } }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/AndroidAppLogger.kt",
                """
                package demo
                import kotlinx.coroutines.runBlocking
                suspend fun insideSuspend() {
                    if (!isOnAndroidMainThread()) runBlocking { }
                }
                fun isOnAndroidMainThread(): Boolean = false
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_12)
        assertEquals(5, report.violations.size, "Violations: ${report.violations}")
        assertTrue(report.violations.none { it.path.endsWith("Media3PlayerEngine.kt") })
    }

    @Test
    fun ug13RejectsIpv6BreakingHostSplitsAndUnguardedSubstringBefore() = withTempRepo { repo ->
        repo.file(
            "player-core/src/main/kotlin/HostParsing.kt",
            """
            package demo

            fun okGuarded(rawAuthority: String): String {
                if (rawAuthority.startsWith("[")) {
                    return rawAuthority.substringAfter("[").substringBefore("]")
                }
                return rawAuthority.substringBefore(':')
            }

            fun okNonHost(label: String): List<String> = label.split(':')

            fun badSplit(serverHost: String): List<String> = serverHost.trim().split(':')

            fun badSplitEvenWithGuard(endpoint: String): List<String> {
                if (endpoint.startsWith("[")) return listOf(endpoint)
                return endpoint.split(":")
            }

            fun badUnguardedSubstringBefore(remoteAddr: String): String =
                remoteAddr.substringBefore(":")
            """.trimIndent() + "\n",
        )

        val report = repo.runRules(RuleId.UG_13)
        assertEquals(3, report.violations.size, "Violations: ${report.violations}")
    }
}
