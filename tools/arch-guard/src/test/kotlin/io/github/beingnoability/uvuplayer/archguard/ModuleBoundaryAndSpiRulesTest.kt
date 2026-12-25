package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ModuleBoundaryAndSpiRulesTest {
    @Test
    fun ug05PassesCleanNineModuleSetupIncludingCommentsAndTestOkHttp() = withTempRepo { repo ->
        repo
            .file(
                "player-core-spi/build.gradle.kts",
                """
                dependencies {
                    // Never depend on media3, libmpv, smbj, sqldelight, or ktor-okhttp
                    api(libs.ktor.core)
                }
                """.trimIndent() + "\n",
            )
            .file("player-core-ui-kit/build.gradle.kts", "dependencies { api(project(\":player-core-spi\")) }\n")
            .file("player-core/build.gradle.kts", "dependencies { api(project(\":player-core-spi\")) }\n")
            .file("ext-source-spi/build.gradle.kts", "dependencies { implementation(libs.ktor.core) }\n")
            .file("ext-source-spi/src/main/kotlin/Contract.kt", "package ext\ninterface Contract\n")
            .file("ext-danmaku/build.gradle.kts", "dependencies { api(project(\":ext-source-spi\")) }\n")
            .file("ext-danmaku/src/main/kotlin/Host.kt", "package ext.danmaku\nclass Host\n")
            .file("ext-comment/build.gradle.kts", "dependencies { api(project(\":ext-source-spi\")) }\n")
            .file("ext-comment/src/main/kotlin/Host.kt", "package ext.comment\nclass Host\n")
            .file(
                "source-dandanplay/build.gradle.kts",
                """
                dependencies {
                    implementation(project(":ext-source-spi"))
                    testImplementation(libs.ktor.okhttp)
                }
                """.trimIndent() + "\n",
            )
            .file("source-dandanplay/src/main/kotlin/Source.kt", "package src\nclass Source\n")
            .file(
                "source-bangumi/build.gradle.kts",
                """
                dependencies {
                    implementation(project(":ext-source-spi"))
                    testImplementation(libs.ktor.okhttp)
                }
                """.trimIndent() + "\n",
            )
            .file("source-bangumi/src/main/kotlin/Source.kt", "package src\nclass Source\n")

        val report = repo.runRules(RuleId.UG_05)
        assertTrue(report.violations.isEmpty(), "Expected 0 violations, got: ${report.violations}")
    }

    @Test
    fun ug05DetectsAllCrossModuleAndPurityViolations() = withTempRepo { repo ->
        repo
            .dir("plugin-anime-core")
            .file("player-core/build.gradle.kts", "dependencies { implementation(project(\":ext-danmaku\")) }\n")
            .file("player-core-spi/build.gradle.kts", "dependencies { implementation(libs.media3.exoplayer) }\n")
            .file("ext-source-spi/build.gradle.kts", "plugins { alias(libs.plugins.android.library) }\n")
            .file("ext-source-spi/src/main/kotlin/Bad.kt", "package ext\nimport android.content.Context\nval x = \"dandanplay\"\n")
            .file("ext-danmaku/build.gradle.kts", "dependencies { implementation(project(\":ext-comment\")) }\n")
            .file("ext-comment/src/main/kotlin/Leaky.kt", "package ext.comment\nval host = \"bangumi\"\n")
            .file(
                "source-dandanplay/build.gradle.kts",
                """
                plugins { alias(libs.plugins.android.library) }
                dependencies {
                    implementation(
                        libs.ktor.okhttp
                    )
                }
                """.trimIndent() + "\n",
            )
            .file("source-bangumi/src/main/kotlin/Bad.kt", "package src\nimport android.net.Uri\nclass Bad\n")

        val report = repo.runRules(RuleId.UG_05)
        val msgs = report.violations.map { "${it.path}: ${it.message}" }
        assertTrue(msgs.any { it.contains("plugin-anime-core") }, "Missing legacy dir violation: $msgs")
        assertTrue(msgs.any { it.contains("player-core/build.gradle.kts") }, "Missing core dep violation: $msgs")
        assertTrue(msgs.any { it.contains("player-core-spi/build.gradle.kts") }, "Missing spi media3 violation: $msgs")
        assertTrue(msgs.any { it.contains("ext-source-spi/build.gradle.kts") }, "Missing ext-source-spi gradle violation: $msgs")
        assertTrue(msgs.any { it.contains("ext-source-spi/src/main/kotlin/Bad.kt") }, "Missing ext-source-spi src violation: $msgs")
        assertTrue(msgs.any { it.contains("ext-danmaku/build.gradle.kts") }, "Missing host sibling dep violation: $msgs")
        assertTrue(msgs.any { it.contains("ext-comment/src/main/kotlin/Leaky.kt") }, "Missing host source leak violation: $msgs")
        assertTrue(msgs.any { it.contains("source-dandanplay/build.gradle.kts") && it.contains("ktor-okhttp") }, "Missing source okhttp violation: $msgs")
        assertTrue(msgs.any { it.contains("source-bangumi/src/main/kotlin/Bad.kt") }, "Missing source android import violation: $msgs")
    }

    @Test
    fun ug06RejectsDefaultParamsOnSpiInterfaceComposableMethodsOnly() = withTempRepo { repo ->
        repo.file(
            "player-core-spi/src/main/kotlin/SpiUi.kt",
            """
            package spi
            import androidx.compose.runtime.Composable

            interface SpiHost {
                @Composable
                fun OkSlot(title: String)

                fun nonComposableWithDefault(count: Int = 1)

                @Composable
                fun BadSlot(title: String = "default")

                interface Nested {
                    @Composable
                    fun BadNested(enabled: Boolean = false)
                }
            }

            class SpiClass {
                @Composable
                fun ClassComposableWithDefault(a: Int = 0) {}
            }
            """.trimIndent() + "\n",
        )

        val report = repo.runRules(RuleId.UG_06)
        assertEquals(2, report.violations.size, "Violations: ${report.violations}")
        assertTrue(report.violations.any { it.message.contains("BadSlot") })
        assertTrue(report.violations.any { it.message.contains("BadNested") })
    }

    @Test
    fun ug07VerifiesConsumerRulesCoverageAndSealedSubclassKeepRules() = withTempRepo { repo ->
        repo
            .file(
                "player-core-spi/src/main/kotlin/Contracts.kt",
                """
                package com.demo.spi

                interface PublicApi
                enum class Mode { A, B; companion object { fun parse(): Mode = A } }
                sealed interface ResultState {
                    data object Ok : ResultState
                    data class Fail(val msg: String) : ResultState
                }
                internal class HiddenInternal
                private class HiddenPrivate
                """.trimIndent() + "\n",
            )
            .file(
                "player-core-spi/consumer-rules.pro",
                """
                -keep interface com.demo.spi.PublicApi { *; }
                -keep enum com.demo.spi.Mode { *; }
                -keep interface com.demo.spi.ResultState { *; }
                -keep class * implements com.demo.spi.ResultState { *; }
                """.trimIndent() + "\n",
            )

        val passReport = repo.runRules(RuleId.UG_07)
        assertTrue(passReport.violations.isEmpty(), "Expected 0 violations, got: ${passReport.violations}")

        // Now add an uncovered class and a sealed interface without subclass keep rule
        repo
            .file(
                "player-core-spi/src/main/kotlin/More.kt",
                """
                package com.demo.spi
                class MissingFromPro
                sealed class MissingSubKeep {
                    data object Child : MissingSubKeep()
                }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core-spi/consumer-rules.pro",
                """
                -keep interface com.demo.spi.PublicApi { *; }
                -keep enum com.demo.spi.Mode { *; }
                -keep interface com.demo.spi.ResultState { *; }
                -keep class * implements com.demo.spi.ResultState { *; }
                -keep class com.demo.spi.MissingSubKeep { *; }
                """.trimIndent() + "\n",
            )

        val failReport = repo.runRules(RuleId.UG_07)
        assertTrue(failReport.violations.any { it.message.contains("MissingFromPro") }, "${failReport.violations}")
        assertTrue(failReport.violations.any { it.message.contains("MissingSubKeep") && it.message.contains("subclass") }, "${failReport.violations}")
        assertTrue(failReport.violations.any { it.message.contains("MissingSubKeep\$Child") }, "${failReport.violations}")
    }

    @Test
    fun ug07RejectsMismatchedProguardTypeKeywordSuchAsKeepInterfaceOnObjectOrClass() = withTempRepo { repo ->
        repo
            .file(
                "player-core-spi/src/main/kotlin/PlatformTypes.kt",
                """
                package com.demo.spi
                object AppLocaleStore
                class StorageBatch
                class RegularModel
                interface RealIface
                """.trimIndent() + "\n",
            )
            .file(
                "player-core-spi/consumer-rules.pro",
                """
                -keep interface com.demo.spi.AppLocaleStore { *; }
                -keep interface com.demo.spi.StorageBatch { *; }
                -keep enum com.demo.spi.RegularModel { *; }
                -keep class com.demo.spi.RealIface { *; }
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_07)
        assertEquals(3, report.violations.size, "Expected 3 mismatched-keyword violations, got: ${report.violations}")
        assertTrue(report.violations.any { it.message.contains("AppLocaleStore") }, "${report.violations}")
        assertTrue(report.violations.any { it.message.contains("StorageBatch") }, "${report.violations}")
        assertTrue(report.violations.any { it.message.contains("RegularModel") }, "${report.violations}")
        assertTrue(report.violations.none { it.message.contains("RealIface") }, "${report.violations}")
    }

    @Test
    fun ug08EnforcesExplicitApiPlacementAndDeterministicSnapshots() = withTempRepo { repo ->
        repo
            .file("player-core-spi/build.gradle.kts", "kotlin { explicitApi() }\n")
            .file("ext-source-spi/build.gradle.kts", "kotlin { explicitApi() }\n")
            .file("player-core-ui-kit/build.gradle.kts", "kotlin { explicitApi() }\n")
            .file("player-core/build.gradle.kts", "plugins {}\n")
            .file(
                "player-core-spi/src/main/kotlin/Api.kt",
                """
                package com.demo.spi
                import androidx.compose.runtime.Composable

                /** Doc comment ignored in snapshot. */
                public interface Host {
                    @Composable
                    public fun render(label: String, enabled: Boolean = true)
                    public val version: Int
                }

                internal fun secretHelper(): Int = 1
                """.trimIndent() + "\n",
            )
            .file("ext-source-spi/src/main/kotlin/Ext.kt", "package com.demo.ext\npublic data class Tag(public val id: String)\n")
            .file("player-core-ui-kit/src/main/kotlin/Ui.kt", "package com.demo.ui\npublic fun button(text: String): Unit { println(text) }\n")

        // Before snapshots exist -> UG-08 must fail with missing .api files
        val missingReport = repo.runRules(RuleId.UG_08)
        assertEquals(3, missingReport.violations.size, "${missingReport.violations}")

        // Update snapshots -> UG-08 passes
        val updateReport = repo.updateApi()
        assertEquals(3, updateReport.updatedApiFiles.size)
        val passReport = repo.runRules(RuleId.UG_08)
        assertTrue(passReport.violations.isEmpty(), "Expected 0 violations after update, got: ${passReport.violations}")

        // Changing body / comments only must NOT drift snapshot
        repo.file(
            "player-core-ui-kit/src/main/kotlin/Ui.kt",
            "package com.demo.ui\n// New comment\npublic fun button(text: String): Unit { val x = text.length; println(x) }\n",
        )
        val stillPass = repo.runRules(RuleId.UG_08)
        assertTrue(stillPass.violations.isEmpty(), "Body/comment edit should not drift snapshot: ${stillPass.violations}")

        // Changing public signature OR adding explicitApi() to player-core MUST fail UG-08
        repo.file("player-core-ui-kit/src/main/kotlin/Ui.kt", "package com.demo.ui\npublic fun button(text: String, icon: Int = 0): Unit {}\n")
        repo.file("player-core/build.gradle.kts", "kotlin { explicitApi() }\n")
        val driftReport = repo.runRules(RuleId.UG_08)
        assertTrue(driftReport.violations.any { it.path == "spec/api/player-core-ui-kit.api" }, "${driftReport.violations}")
        assertTrue(driftReport.violations.any { it.path == "player-core/build.gradle.kts" }, "${driftReport.violations}")
    }
}
