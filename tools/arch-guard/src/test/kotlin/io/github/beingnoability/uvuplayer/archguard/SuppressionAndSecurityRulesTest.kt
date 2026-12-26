package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SuppressionAndSecurityRulesTest {
    @Test
    fun ug14EnforcesStrictSuppressAllowlistAndForbidsTestImportsInMain() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/AppHttpTlsRuntime.kt",
                """
                package demo

                @Suppress("DEPRECATION")
                fun legacy() {}

                @Suppress("UNCHECKED_CAST")
                fun cast(x: Any): String = x as String

                // AUDIT: invoked reflectively by Android NetworkSecurityConfig
                @Suppress("unused")
                fun checkServerTrusted() {}
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/BadSuppressAndImports.kt",
                """
                @file:Suppress("LongMethod")
                package demo

                import org.junit.Test
                import kotlin.test.assertEquals
                import io.mockk.mockk
                import org.mockito.Mockito

                @Suppress("UNUSED_PARAMETER")
                fun foo(a: Int) {}

                // AUDIT: wrong file
                @Suppress("unused")
                fun bar() {}
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_14)
        assertEquals(7, report.violations.size, "Violations: ${report.violations}")
        assertTrue(report.violations.none { it.path.endsWith("AppHttpTlsRuntime.kt") })

        // Missing AUDIT comment in AppHttpTlsRuntime.kt must also fail
        repo.file(
            "player-core/src/main/kotlin/AppHttpTlsRuntime.kt",
            """
            package demo
            @Suppress("unused")
            fun checkServerTrusted() {}
            """.trimIndent() + "\n",
        )
        val missingAuditReport = repo.runRules(RuleId.UG_14)
        assertTrue(missingAuditReport.violations.any { it.path.endsWith("AppHttpTlsRuntime.kt") })
    }

    @Test
    fun ug15PassesAllRegisteredAuditedAnchorsSingleTrustManagerAndBundleConfig() = withTempRepo { repo ->
        repo
            .file(
                "player-core/src/main/kotlin/AppHttpTlsRuntime.kt",
                """
                package demo
                import android.annotation.SuppressLint
                import javax.net.ssl.X509ExtendedTrustManager

                // AUDIT: single custom trust manager delegates to system trust manager first
                @SuppressLint("CustomX509TrustManager")
                class AppTrustManager : X509ExtendedTrustManager()
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/SubtitleOverlayView.kt",
                """
                package demo
                // AUDIT: programmatic custom view is never inflated from XML
                @android.annotation.SuppressLint("ViewConstructor")
                class SubtitleOverlayView
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/src/main/AndroidManifest.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools">
                    <!-- AUDIT: Android TV fallback requires full READ_MEDIA_VIDEO -->
                    <uses-permission
                        android:name="android.permission.READ_MEDIA_VIDEO"
                        tools:ignore="SelectedPhotoAccess" />
                </manifest>
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/src/main/res/xml/network_security_config.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <network-security-config xmlns:tools="http://schemas.android.com/tools">
                    <!-- AUDIT: LAN WebDAV and loopback range bridge require cleartext -->
                    <base-config cleartextTrafficPermitted="true" tools:ignore="InsecureBaseConfiguration" />
                </network-security-config>
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/build.gradle.kts",
                """
                android {
                    bundle {
                        language {
                            enableSplit = false
                        }
                    }
                }
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_15)
        assertTrue(report.violations.isEmpty(), "Expected 0 violations, got: ${report.violations}")
    }

    @Test
    fun ug15RejectsBaselineUnregisteredAnchorsExtraTrustManagersAndBadBundleConfig() = withTempRepo { repo ->
        repo
            .file("player-core/lint-baseline.xml", "<issues/>\n")
            .file(
                "player-core/src/main/kotlin/SubtitleOverlayView.kt",
                """
                package demo
                @android.annotation.SuppressLint("ViewConstructor")
                class MissingAuditView
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/Rogue.kt",
                """
                package demo
                import android.annotation.SuppressLint
                import javax.net.ssl.X509TrustManager
                // AUDIT: not registered here
                @SuppressLint("ViewConstructor")
                class RogueTrustManager : X509TrustManager
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/AppHttpTlsRuntime.kt",
                """
                package demo
                import javax.net.ssl.X509ExtendedTrustManager
                class PrimaryTrustManager : X509ExtendedTrustManager()
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/src/main/AndroidManifest.xml",
                """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:tools="http://schemas.android.com/tools">
                    <uses-permission
                        android:name="android.permission.READ_MEDIA_VIDEO"
                        tools:ignore="SelectedPhotoAccess" />
                </manifest>
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/build.gradle.kts",
                """
                android {
                    bundle {
                        // language { enableSplit = false }
                        language {
                            enableSplit = true
                        }
                    }
                }
                """.trimIndent() + "\n",
            )

        val report = repo.runRules(RuleId.UG_15)
        val paths = report.violations.map { it.path }
        assertTrue("player-core/lint-baseline.xml" in paths, "${report.violations}")
        assertTrue("player-core/src/main/kotlin/SubtitleOverlayView.kt" in paths, "${report.violations}")
        assertTrue("player-core/src/main/kotlin/Rogue.kt" in paths, "${report.violations}")
        assertTrue("androidApp/src/main/AndroidManifest.xml" in paths, "${report.violations}")
        assertTrue("androidApp/build.gradle.kts" in paths, "${report.violations}")
        assertTrue(report.violations.any { it.message.contains("At most 1 X509TrustManager") }, "${report.violations}")
    }

    @Test
    fun ug15LocksLintXmlStrictlyToAuditedSelectedPhotoAccess() = withTempRepo { repo ->
        repo
            .file(
                "androidApp/build.gradle.kts",
                """
                android { bundle { language { enableSplit = false } } }
                """.trimIndent() + "\n",
            )
            .file(
                "androidApp/lint.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <lint>
                    <!-- AUDIT: full/pure TV fallback -->
                    <issue id="SelectedPhotoAccess">
                        <ignore path="src/main/AndroidManifest.xml" />
                    </issue>
                </lint>
                """.trimIndent() + "\n",
            )

        val validReport = repo.runRules(RuleId.UG_15)
        assertTrue(validReport.violations.isEmpty(), "Expected 0 violations, got: ${validReport.violations}")

        // Rogue lint.xml in another module or extra issue in androidApp/lint.xml must fail
        repo
            .file("player-core/lint.xml", "<lint><issue id=\"UseKtx\" severity=\"ignore\" /></lint>\n")
            .file(
                "androidApp/lint.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <lint>
                    <!-- AUDIT: invalid extra issue -->
                    <issue id="SelectedPhotoAccess">
                        <ignore path="src/main/AndroidManifest.xml" />
                    </issue>
                    <issue id="UseKtx" severity="ignore" />
                </lint>
                """.trimIndent() + "\n",
            )
        val badReport = repo.runRules(RuleId.UG_15)
        val badPaths = badReport.violations.map { it.path }
        assertTrue("player-core/lint.xml" in badPaths, "${badReport.violations}")
        assertTrue("androidApp/lint.xml" in badPaths, "${badReport.violations}")

        // Empty <lint/>, root attribute, or Gradle baseline/lintConfig bypass must all fail UG-15
        repo
            .file("androidApp/lint.xml", "<!-- AUDIT: empty --><lint severity=\"ignore\" />\n")
            .file(
                "player-core/build.gradle.kts",
                """
                android {
                    lint {
                        baseline = file("custom-base.xml")
                        lintConfig = file("custom-lint.xml")
                    }
                }
                """.trimIndent() + "\n",
            )
        val bypassReport = repo.runRules(RuleId.UG_15)
        assertTrue(bypassReport.violations.any { it.path == "androidApp/lint.xml" && it.message.contains("bare <lint>") }, "${bypassReport.violations}")
        assertTrue(bypassReport.violations.any { it.path == "player-core/build.gradle.kts" && it.message.contains("baseline") }, "${bypassReport.violations}")
        assertTrue(bypassReport.violations.any { it.path == "player-core/build.gradle.kts" && it.message.contains("lintConfig") }, "${bypassReport.violations}")
    }

    @Test
    fun ug15EnforcesReadOnlyMediaSourcesAndBackupSyncPhysicalIsolation() = withTempRepo { repo ->
        repo
            .file(
                "androidApp/build.gradle.kts",
                "android { bundle { language { enableSplit = false } } }\n",
            )
            .file(
                "player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/webdav/CleanWebDavClient.kt",
                """
                package io.github.beingnoability.uvuplayer.webdav
                val allowed = setOf("PROPFIND", "GET", "HEAD", "OPTIONS")
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/smb/CleanSmbClient.kt",
                """
                package io.github.beingnoability.uvuplayer.smb
                object AccessMask { const val GENERIC_READ = 1 }
                object SMB2ShareAccess { const val FILE_SHARE_DELETE = 4 }
                val readOnly = AccessMask.GENERIC_READ + SMB2ShareAccess.FILE_SHARE_DELETE
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/webdav/CleanBackupSync.kt",
                """
                package io.github.beingnoability.uvuplayer.backup.webdav
                val putMethod = "PUT"
                """.trimIndent() + "\n",
            )

        val cleanReport = repo.runRules(RuleId.UG_15)
        assertTrue(cleanReport.violations.isEmpty(), "Expected 0 violations, got: ${cleanReport.violations}")

        // Inject write violations into media source packages and cross-reference into backup/webdav
        repo
            .file(
                "player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/webdav/BadWebDavWrite.kt",
                """
                package io.github.beingnoability.uvuplayer.webdav
                import io.ktor.http.HttpMethod
                val v1 = HttpMethod("PUT")
                val v2 = HttpMethod.Delete
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/smb/BadSmbWrite.kt",
                """
                package io.github.beingnoability.uvuplayer.smb
                val w1 = AccessMask.GENERIC_WRITE
                val w2 = AccessMask.DELETE
                val w3 = SMB2CreateDisposition.FILE_OVERWRITE_IF
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/local/BadLocalDelete.kt",
                """
                package io.github.beingnoability.uvuplayer.local
                fun wipe(f: java.io.File, ctx: Any, uri: Any) {
                    f.deleteRecursively()
                    DocumentFile.fromTreeUri(ctx, uri)?.delete()
                }
                """.trimIndent() + "\n",
            )
            .file(
                "player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/webdav/BadSyncCrossImport.kt",
                """
                package io.github.beingnoability.uvuplayer.backup.webdav
                import io.github.beingnoability.uvuplayer.domain.WebDavConnection
                import io.github.beingnoability.uvuplayer.webdav.WebDavSource
                fun leak(c: WebDavConnection, s: WebDavSource) = c.toString() + s.toString()
                """.trimIndent() + "\n",
            )

        val badReport = repo.runRules(RuleId.UG_15)
        val byPath = badReport.violations.groupBy { it.path }
        assertTrue(byPath["player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/webdav/BadWebDavWrite.kt"].orEmpty().size >= 2, "${badReport.violations}")
        assertTrue(byPath["player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/smb/BadSmbWrite.kt"].orEmpty().size >= 3, "${badReport.violations}")
        assertTrue(byPath["player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/local/BadLocalDelete.kt"].orEmpty().size >= 2, "${badReport.violations}")
        assertTrue(byPath["player-core/src/main/kotlin/io/github/beingnoability/uvuplayer/backup/webdav/BadSyncCrossImport.kt"].orEmpty().size >= 2, "${badReport.violations}")
    }
}
