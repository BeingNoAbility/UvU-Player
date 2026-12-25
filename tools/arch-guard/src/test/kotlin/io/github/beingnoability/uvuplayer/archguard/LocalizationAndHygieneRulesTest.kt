package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalizationAndHygieneRulesTest {
    @Test
    fun ug16PassesSymmetricResourcesPlaceholdersEscapedPercentsAndGlobalRefs() = withTempRepo { repo ->
        repo
            .file(
                "androidApp/src/debug/res/values/strings.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="app_name" translatable="false">UvU Debug</string>
                </resources>
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/src/main/AndroidManifest.xml",
                """<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:label="@string/app_name" /></manifest>""",
            )
            .file(
                "player-core/src/main/res/values/strings_ui.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="episode_label">Episode %1${'$'}d of %2${'$'}s (100%%)</string>
                    <string name="brand_tag" translatable="false">UvU</string>
                </resources>
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/res/values-zh/strings_ui.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="episode_label">%2${'$'}s 第 %1${'$'}d 集（100%%）</string>
                </resources>
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/Ui.kt",
                """
                package demo
                import io.github.beingnoability.uvuplayer.core.R as CoreR
                fun useStrings() = listOf(CoreR.string.episode_label, CoreR.string.brand_tag)
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_16)
        assertTrue(report.violations.isEmpty(), "Expected 0 violations, got: ${report.violations}")
    }

    @Test
    fun ug16CatchesAsymmetryPlaceholderMismatchDeadKeysTranslatableFalseInZhAndMilestonePrefix() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/res/values/strings.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="missing_zh">Missing ZH</string>
                    <string name="bad_fmt">Count %1${'$'}d</string>
                    <string name="no_translate" translatable="false">Raw</string>
                    <string name="p5_legacy_key">Old</string>
                    <string name="dead_key">Never Used</string>
                </resources>
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/res/values-zh/strings.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <resources>
                    <string name="extra_zh">多余</string>
                    <string name="bad_fmt">数量 %1${'$'}s</string>
                    <string name="no_translate">不应该翻译</string>
                    <string name="p5_legacy_key">旧键</string>
                    <string name="dead_key">未引用</string>
                </resources>
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/UseSome.kt",
                """
                package demo
                import io.github.beingnoability.uvuplayer.core.R
                // R.string.dead_key in comment does NOT count as a live reference
                fun use() = listOf(R.string.missing_zh, R.string.bad_fmt, R.string.no_translate, R.string.p5_legacy_key, R.string.extra_zh)
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_16)
        val messages = report.violations.map { it.message }
        assertTrue(messages.any { it.contains("missing_zh") }, "$messages")
        assertTrue(messages.any { it.contains("extra_zh") }, "$messages")
        assertTrue(messages.any { it.contains("bad_fmt") && it.contains("placeholders") }, "$messages")
        assertTrue(messages.any { it.contains("no_translate") && it.contains("translatable=\"false\"") }, "$messages")
        assertTrue(messages.any { it.contains("p5_legacy_key") && it.contains("milestone prefix") }, "$messages")
        assertTrue(messages.any { it.contains("dead_key") && it.contains("Dead string resource") }, "$messages")
    }

    @Test
    fun ug17EnforcesDualChannelCjkGuardAndCjkLexiconInvariants() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/AllowedCjk.kt",
                """
                package demo
                data class LocalizedText(val en: String, val zh: String)
                // 中文注释始终允许
                val okPositional = LocalizedText("Hello", "你好")
                val okNamed = LocalizedText(zh = "设置", en = "Settings")
                val okRegex1 = Regex("第(\\d+)集")
                val okRegex2 = "第\\d+话".toRegex()
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/EpisodeCjkLexicon.kt",
                """
                package demo
                object EpisodeCjkLexicon {
                    val markers = listOf("第", "集", "话")
                    val charMarker = '集'
                }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/BadCjk.kt",
                """
                package demo
                data class LocalizedText(val en: String, val zh: String = "")
                val rawBare = "未本地化中文"
                val rawTriple = ${"\"\"\""}多行中文${"\"\"\""}
                val rawChar = '集'
                val blankEn = LocalizedText("", "仅有中文")
                val blankZh = LocalizedText(en = "Only EN", zh = "   ")
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/BadCjkLexicon.kt",
                """
                package demo
                import android.content.Context
                import androidx.compose.runtime.Composable
                import androidx.compose.ui.Modifier
                @Composable
                fun BadLexiconUi(modifier: Modifier, ctx: Context) {
                    throw IllegalStateException("中文")
                }
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/src/play/kotlin/FlavorCjk.kt",
                """
                package demo
                val flavorHardcoded = "商店风味未本地化"
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_17)
        assertTrue(report.violations.none { it.path.endsWith("AllowedCjk.kt") }, "${report.violations}")
        assertTrue(report.violations.none { it.path.endsWith("EpisodeCjkLexicon.kt") }, "${report.violations}")
        val badCjkCount = report.violations.count { it.path.endsWith("BadCjk.kt") }
        // rawBare, rawTriple, rawChar, blankEn (4 CJK literals in BadCjk.kt; blankZh has no CJK)
        assertEquals(4, badCjkCount, "${report.violations}")
        assertEquals(1, report.violations.count { it.path.endsWith("FlavorCjk.kt") }, "${report.violations}")
        val badLexiconViolations = report.violations.filter { it.path.endsWith("BadCjkLexicon.kt") }
        assertTrue(badLexiconViolations.any { it.message.contains("@Composable") }, "$badLexiconViolations")
        assertTrue(badLexiconViolations.any { it.message.contains("android.content.Context") }, "$badLexiconViolations")
        assertTrue(badLexiconViolations.any { it.message.contains("UI package") }, "$badLexiconViolations")
        assertTrue(badLexiconViolations.any { it.message.contains("throw") }, "$badLexiconViolations")
    }

    @Test
    fun ug18RejectsArchaeologyPathsAndCommentsWhilePreservingWhyComments() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/PlaybackPhase.kt",
                """
                package demo
                /** Why: keeps seek position aligned on API 26 (release v1.2.0). */
                class PlaybackPhase {
                    // Why: fallback when container lacks duration metadata
                    fun run() {}
                }
                """.trimIndent() + "\n",
            )
            .file("player-core/src/main/res/values/strings_phase5.xml", "<resources/>\n")
            .file(
                "player-core/src/test/kotlin/Phase3AuditTest.kt",
                """
                package demo
                /** Regression for CR-14 and v0.19 */
                class AuditTest {
                    // Fixed in Phase 2A (E-P2-03) and P5-12A
                    fun helper() {}
                }
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_18)
        assertTrue(report.violations.none { it.path.endsWith("PlaybackPhase.kt") }, "${report.violations}")
        assertTrue(report.violations.any { it.path.endsWith("strings_phase5.xml") }, "${report.violations}")
        assertTrue(report.violations.any { it.path.endsWith("Phase3AuditTest.kt") && it.line == 1 }, "${report.violations}")
        val commentViolations = report.violations.filter { it.path.endsWith("Phase3AuditTest.kt") && it.line > 1 }
        assertEquals(5, commentViolations.size, "Expected CR-14, v0.19, Phase 2A, E-P2-03, P5-12A: $commentViolations")
    }
}
