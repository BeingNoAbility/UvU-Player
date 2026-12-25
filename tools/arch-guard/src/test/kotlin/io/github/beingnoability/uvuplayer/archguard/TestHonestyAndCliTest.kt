package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TestHonestyAndCliTest {
    @Test
    fun ug19RejectsEscapingSafeCallAndUnbalancedIfAssertionsAndAllowsExemptDataDrivenMapCheck() = withTempRepo { repo ->
        repo.file(
            "player-core/src/test/kotlin/HonestyTest.kt",
            """
            package demo
            import kotlin.test.Test
            import kotlin.test.assertEquals
            import kotlin.test.assertFalse
            import kotlin.test.assertNotNull
            import kotlin.test.assertTrue
            import kotlin.test.expect
            import kotlin.test.fail

            class HonestyTest {
                @Test
                fun goodPatterns() {
                    val value: String? = "ok"
                    val nonNull = assertNotNull(value)
                    nonNull.let { assertEquals("ok", it) }

                    val flag = true
                    if (flag) {
                        assertTrue(true)
                    } else {
                        assertFalse(false)
                    }

                    if (flag) {
                        assertTrue(true)
                    } else {
                        fail("unexpected")
                    }

                    if (flag) {
                        assertTrue(true)
                    } else {
                        throw AssertionError("unexpected")
                    }

                    if (!flag) fail("negative guard is valid")

                    if (!flag) {
                        fail("symmetric guard is valid")
                    } else {
                        assertTrue(true)
                    }

                    val map = mapOf("title" to "UvU")
                    assertTrue(map.isNotEmpty())
                    if ("title" in map) {
                        assertEquals("UvU", map["title"])
                    }
                }

                @Test
                fun badSafeCalls() {
                    val v: String? = null
                    v?.let { assertEquals("a", it) }
                    v?.also { fail("skipped when null") }
                    v?.run { expect("a") { this } }
                    v?.apply { assertTrue(isNotEmpty()) }
                }

                @Test
                fun badIfWithoutElse(cond: Boolean = false) {
                    if (cond) {
                        assertTrue(true)
                    }
                }

                @Test
                fun badIfWithNonAssertingElse(cond: Boolean = false) {
                    if (cond) {
                        assertTrue(true)
                    } else {
                        println("skipped")
                    }
                }

                @Test
                fun badElseOnlyAssertion(cond: Boolean = false) {
                    if (cond) {
                        println("skipped")
                    } else {
                        assertTrue(true)
                    }
                }

                @Test
                fun badDataDrivenMapCheckWithoutUnconditionalAssertion() {
                    val map = mapOf("title" to "UvU")
                    if ("title" in map) {
                        assertEquals("UvU", map["title"])
                    }
                }
            }
            """.trimIndent() + "\n",
        )

        val report = repo.runRules(RuleId.UG_19)
        assertEquals(8, report.violations.size, "Violations: ${report.violations}")
    }

    @Test
    fun ug20AllowsDirectAndOneHopHelperAssertionsAndRejectsAssertionFreeOrTwoHopTests() = withTempRepo { repo ->
        repo.file(
            "player-core/src/test/kotlin/AssertionPresenceTest.kt",
            """
            package demo
            import kotlin.test.Test
            import kotlin.test.assertEquals
            import kotlin.test.assertTrue
            import kotlin.test.expect
            import kotlin.test.fail

            class AssertionPresenceTest {
                private fun oneHopHelper() {
                    assertEquals(1, 1)
                }

                private fun twoHopOuter() {
                    oneHopHelper()
                }

                @Test
                fun directBlock() {
                    assertTrue(true)
                }

                @Test
                fun directExpressionBody() = run {
                    expect(2) { 1 + 1 }
                }

                @Test
                fun directFail() {
                    fail("explicit")
                }

                @Test
                fun oneHopCall() {
                    oneHopHelper()
                }

                @Test
                fun oneHopExpressionBody() = oneHopHelper()

                @Test
                fun badNoAssertionBlock() {
                    val x = 1 + 1
                    println(x)
                }

                @Test
                fun badNoAssertionExpressionBody() = println("no assert")

                @Test
                fun badTwoHopOnly() {
                    twoHopOuter()
                }
            }
            """.trimIndent() + "\n",
        )

        val report = repo.runRules(RuleId.UG_20)
        assertEquals(3, report.violations.size, "Violations: ${report.violations}")
        assertTrue(report.violations.any { it.message.contains("badNoAssertionBlock") })
        assertTrue(report.violations.any { it.message.contains("badNoAssertionExpressionBody") })
        assertTrue(report.violations.any { it.message.contains("badTwoHopOnly") })
    }

    @Test
    fun cliHandlesPassFailUpdateApiAndInvalidArgsCleanly() = withTempRepo { repo ->
        repo
            .file("player-core-spi/build.gradle.kts", "kotlin { explicitApi() }\n")
            .file("ext-source-spi/build.gradle.kts", "kotlin { explicitApi() }\n")
            .file("player-core-ui-kit/build.gradle.kts", "kotlin { explicitApi() }\n")
            .file("player-core-spi/src/main/kotlin/Ok.kt", "package spi\npublic class Ok\n")

        // 1. --update-api writes 3 snapshots and exits 0
        val out1 = ByteArrayOutputStream()
        val err1 = ByteArrayOutputStream()
        val codeUpdate = executeCli(
            arrayOf("--repo-root=${repo.root}", "--update-api"),
            PrintStream(out1, true, StandardCharsets.UTF_8),
            PrintStream(err1, true, StandardCharsets.UTF_8),
        )
        assertEquals(0, codeUpdate, err1.toString(StandardCharsets.UTF_8))
        assertTrue(out1.toString(StandardCharsets.UTF_8).contains("spec/api/player-core-spi.api"))

        // 2. --rules UG-08 exits 0 after snapshots generated
        val out2 = ByteArrayOutputStream()
        val err2 = ByteArrayOutputStream()
        val codePass = executeCli(
            arrayOf("--repo-root", repo.root.toString(), "--rules", "UG-08"),
            PrintStream(out2, true, StandardCharsets.UTF_8),
            PrintStream(err2, true, StandardCharsets.UTF_8),
        )
        assertEquals(0, codePass, err2.toString(StandardCharsets.UTF_8))
        assertTrue(out2.toString(StandardCharsets.UTF_8).contains("PASSED"))

        // 3. Introducing a violation causes exit 1 with [UG-11] path:line: message output
        repo.file("player-core/src/main/kotlin/Bad.kt", "package demo\nfun f(x: String?) = x!!\n")
        val out3 = ByteArrayOutputStream()
        val err3 = ByteArrayOutputStream()
        val codeFail = executeCli(
            arrayOf("--repo-root=${repo.root}", "--rules=UG-11"),
            PrintStream(out3, true, StandardCharsets.UTF_8),
            PrintStream(err3, true, StandardCharsets.UTF_8),
        )
        assertEquals(1, codeFail)
        val errText = err3.toString(StandardCharsets.UTF_8)
        assertTrue(errText.contains("[UG-11] player-core/src/main/kotlin/Bad.kt:2:"), "Actual stderr:\n$errText")

        // 4. Unknown rule returns exit code 2
        val out4 = ByteArrayOutputStream()
        val err4 = ByteArrayOutputStream()
        val codeInvalid = executeCli(
            arrayOf("--repo-root=${repo.root}", "--rules=UG-99"),
            PrintStream(out4, true, StandardCharsets.UTF_8),
            PrintStream(err4, true, StandardCharsets.UTF_8),
        )
        assertEquals(2, codeInvalid)
    }
}
