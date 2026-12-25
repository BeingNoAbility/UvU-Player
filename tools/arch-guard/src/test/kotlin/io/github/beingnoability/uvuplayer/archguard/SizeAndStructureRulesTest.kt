package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SizeAndStructureRulesTest {
    @Test
    fun ug01AllowsFilesWithinLimitsAndIgnoresTestsAndCppIncludes() = withTempRepo { repo ->
        val kt900 = (1..900).joinToString("\n") { "// line $it" } + "\n"
        val c800 = (1..800).joinToString("\n") { "// c line $it" } + "\n"
        val header1200 = (1..1200).joinToString("\n") { "// header $it" } + "\n"
        val test1200 = (1..1200).joinToString("\n") { "// test $it" } + "\n"

        repo
            .file("player-core/src/main/kotlin/Ok.kt", kt900)
            .file("player-core/src/main/cpp/uvu_bridge.c", c800)
            .file("player-core/src/main/cpp/include/libavutil/big.c", header1200)
            .file("player-core/src/test/kotlin/BigTest.kt", test1200)

        val report = repo.runRules(RuleId.UG_01)
        assertTrue(report.violations.isEmpty(), "Expected 0 violations, got: ${report.violations}")
    }

    @Test
    fun ug01RejectsOversizedKotlinAndCFilesInSrcMain() = withTempRepo { repo ->
        val kt901 = (1..901).joinToString("\n") { "// line $it" } + "\n"
        val c801 = (1..801).joinToString("\n") { "// c line $it" } + "\n"

        repo
            .file("player-core/src/main/kotlin/TooBig.kt", kt901)
            .file("player-core/src/main/cpp/uvu_big.c", c801)

        val report = repo.runRules(RuleId.UG_01)
        assertEquals(2, report.violations.size)
        assertEquals(
            setOf("player-core/src/main/kotlin/TooBig.kt", "player-core/src/main/cpp/uvu_big.c"),
            report.violations.map { it.path }.toSet(),
        )
    }

    @Test
    fun ug02RespectsComposableAndRegularLimitsAndSkipsExpressionBodyAndKdoc() = withTempRepo { repo ->
        val kdoc = (1..25).joinToString("\n") { " * doc $it" }
        val body118 = (1..118).joinToString("\n") { "    val v$it = $it" }
        val body157 = (1..157).joinToString("\n") { "    val c$it = $it" }
        val exprBody = (1..150).joinToString(" +\n") { "    $it" }

        repo
            .file(
                "player-core/src/main/kotlin/Functions.kt",
                """
                package demo
                import androidx.compose.runtime.Composable

                /**
                $kdoc
                 */
                fun regularExact120() {
                $body118
                }

                @Composable
                fun composableExact160() {
                $body157
                }

                fun expressionBodyIgnored(): Int =
                $exprBody
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/test/kotlin/LongTestFun.kt",
                "fun testFun() {\n" + (1..200).joinToString("\n") { "    val t$it = $it" } + "\n}\n",
            )

        val report = repo.runRules(RuleId.UG_02)
        assertTrue(report.violations.isEmpty(), "Expected 0 violations, got: ${report.violations}")
    }

    @Test
    fun ug02RejectsFunctionsExceeding120RegularAnd160ComposableLines() = withTempRepo { repo ->
        val body119 = (1..119).joinToString("\n") { "    val v$it = $it" }
        val body158 = (1..158).joinToString("\n") { "    val c$it = $it" }

        repo.file(
            "player-core/src/main/kotlin/TooLong.kt",
            """
            package demo
            import androidx.compose.runtime.Composable

            fun regular121() {
            $body119
            }

            @Composable
            fun composable161() {
            $body158
            }
            """.trimIndent() + "\n",
        )

        val report = repo.runRules(RuleId.UG_02)
        assertEquals(2, report.violations.size)
        assertTrue(report.violations.any { it.message.contains("regular121") })
        assertTrue(report.violations.any { it.message.contains("composable161") })
    }

    @Test
    fun ug03AllowsExemptionsAndRejectsExcessParameters() = withTempRepo { repo ->
        repo.file(
            "player-core/src/main/kotlin/Params.kt",
            """
            package demo
            import androidx.compose.runtime.Composable

            data class BigData(
                val a1: Int, val a2: Int, val a3: Int, val a4: Int, val a5: Int,
                val a6: Int, val a7: Int, val a8: Int, val a9: Int, val a10: Int,
            ) {
                constructor(
                    b1: Int, b2: Int, b3: Int, b4: Int, b5: Int,
                    b6: Int, b7: Int, b8: Int, b9: Int, b10: Int, b11: Int,
                ) : this(b1, b2, b3, b4, b5, b6, b7, b8, b9, b10)

                fun copy(
                    c1: Int, c2: Int, c3: Int, c4: Int, c5: Int,
                    c6: Int, c7: Int, c8: Int, c9: Int, c10: Int,
                ): BigData = this
            }

            interface Base {
                fun many(p1: Int, p2: Int, p3: Int, p4: Int, p5: Int, p6: Int, p7: Int, p8: Int)
            }

            class Sub : Base {
                override fun many(p1: Int, p2: Int, p3: Int, p4: Int, p5: Int, p6: Int, p7: Int, p8: Int) {}
            }

            class Native {
                external fun jniBridge(
                    p1: Int, p2: Int, p3: Int, p4: Int, p5: Int,
                    p6: Int, p7: Int, p8: Int, p9: Int, p10: Int,
                )
            }

            @Composable
            fun okComposable12(
                p1: Int, p2: Int, p3: Int, p4: Int, p5: Int, p6: Int,
                p7: Int, p8: Int, p9: Int, p10: Int, p11: Int, p12: Int,
            ) {}

            fun badRegular9(
                p1: Int, p2: Int, p3: Int, p4: Int, p5: Int, p6: Int, p7: Int, p8: Int, p9: Int,
            ) {}

            @Composable
            fun badComposable13(
                p1: Int, p2: Int, p3: Int, p4: Int, p5: Int, p6: Int, p7: Int,
                p8: Int, p9: Int, p10: Int, p11: Int, p12: Int, p13: Int,
            ) {}
            """.trimIndent() + "\n",
        )

        val report = repo.runRules(RuleId.UG_03)
        assertEquals(2, report.violations.size, "Violations: ${report.violations}")
        assertTrue(report.violations.any { it.message.contains("badRegular9") })
        assertTrue(report.violations.any { it.message.contains("badComposable13") })
    }

    @Test
    fun ug04EnforcesAntiFakeSplitNamingAndAntiStacking() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/TimeFormatUtils.kt",
                """
                package demo
                fun PlayerScreen() {}
                private fun InternalHelperScreen() {}
                """.trimIndent() + "\n",
            )
            .file("player-core/src/main/kotlin/Base64Codec.kt", "package demo\nclass Base64Codec\n")
            .file("player-core/src/main/kotlin/PlayerBase.kt", "package demo\nclass A\n")
            .file("player-core/src/main/kotlin/PlayerPart1.kt", "package demo\nclass B\n")
            .file("player-core/src/main/kotlin/PlayerMisc.kt", "package demo\nclass C\n")
            .file("player-core/src/main/kotlin/IdentityHelpers.kt", "package demo\nclass D\n")
            .file("player-core/src/main/kotlin/EngineImpl2.kt", "package demo\nclass E\n")
            .file("player-core/src/main/kotlin/StringUtils2.kt", "package demo\nclass F\n")
            .file(
                "player-core/src/main/kotlin/StackedScreens.kt",
                """
                package demo
                fun FirstScreen() {}
                internal class SecondViewModel
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_04)
        assertEquals(7, report.violations.size, "Violations: ${report.violations}")
        val paths = report.violations.map { it.path }.toSet()
        assertTrue("player-core/src/main/kotlin/TimeFormatUtils.kt" !in paths)
        assertTrue("player-core/src/main/kotlin/Base64Codec.kt" !in paths)
        assertTrue("player-core/src/main/kotlin/StackedScreens.kt" in paths)
    }
}
