package io.github.beingnoability.uvuplayer.archguard.rules

import io.github.beingnoability.uvuplayer.archguard.model.LineIndex
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.KotlinPsiParser
import io.github.beingnoability.uvuplayer.archguard.psi.argumentExpressions
import io.github.beingnoability.uvuplayer.archguard.psi.calleeSimpleName
import io.github.beingnoability.uvuplayer.archguard.psi.codeStartOffset
import io.github.beingnoability.uvuplayer.archguard.psi.hasAdjacentKotlinAuditComment
import io.github.beingnoability.uvuplayer.archguard.psi.normalizeWithoutComments
import io.github.beingnoability.uvuplayer.archguard.psi.staticStringLiteralOrNull
import io.github.beingnoability.uvuplayer.archguard.scan.RepoSnapshot
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

object SuppressionAndSecurityRules {
    private val FORBIDDEN_MAIN_TEST_IMPORT_PREFIXES = listOf(
        "org.junit",
        "kotlin.test",
        "io.mockk",
        "org.mockito",
    )

    private val ALLOWED_LINT_ANCHORS: Map<String, Set<String>> = mapOf(
        "CustomX509TrustManager" to setOf("AppHttpTlsRuntime.kt"),
        "InsecureBaseConfiguration" to setOf("androidApp/src/main/res/xml/network_security_config.xml"),
        "SourceLockedOrientationActivity" to setOf("PlayerWindowAndKeyEffects.kt"),
        "SdCardPath" to setOf("ExternalUriSecurityPolicy.kt", "LocalContentSiblingBridge.kt"),
        "ViewConstructor" to setOf("SubtitleOverlayView.kt", "SubtitleCanvasView.kt", "AssGlTextureView.kt"),
        "AppBundleLocaleChanges" to setOf("AppLocale.kt"),
        "SelectedPhotoAccess" to setOf("androidApp/src/main/AndroidManifest.xml"),
    )

    private val TRUST_MANAGER_SUPERTYPE_REGEX = Regex(".*X509.*TrustManager.*")
    private val XML_COMMENT_REGEX = Regex("<!--[\\s\\S]*?-->")
    private val XML_TOOLS_IGNORE_REGEX = Regex("""\btools:ignore\s*=\s*"([^"]*)"""")
    private val XML_AUDIT_COMMENT_REGEX = Regex("<!--\\s*AUDIT:")

    fun checkUg14SuppressAllowlistAndNoTestImports(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()

        for (file in snapshot.mainKotlinFiles) {
            // 1. Strict @Suppress allowlist
            for (entry in file.ktFile.collectDescendantsOfType<KtAnnotationEntry>()) {
                if (entry.shortName?.asString() != "Suppress") continue
                val line = file.lineIndex.lineOfOffset(entry.textRange.startOffset)
                val args = entry.argumentExpressions()
                if (args.isEmpty()) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_14,
                            path = file.relativePath,
                            line = line,
                            message = "@Suppress must specify an allowlisted warning ID.",
                        ),
                    )
                    continue
                }

                for (argExpr in args) {
                    val value = argExpr.staticStringLiteralOrNull()
                    when (value) {
                        "DEPRECATION", "UNCHECKED_CAST" -> Unit
                        "unused" -> {
                            if (file.fileName != "AppHttpTlsRuntime.kt") {
                                violations.add(
                                    Violation(
                                        rule = RuleId.UG_14,
                                        path = file.relativePath,
                                        line = line,
                                        message = "@Suppress(\"unused\") is allowed ONLY in AppHttpTlsRuntime.kt with an adjacent '// AUDIT:' comment.",
                                    ),
                                )
                            } else if (!hasAdjacentKotlinAuditComment(file.ktFile, file.lineIndex, line)) {
                                violations.add(
                                    Violation(
                                        rule = RuleId.UG_14,
                                        path = file.relativePath,
                                        line = line,
                                        message = "@Suppress(\"unused\") in AppHttpTlsRuntime.kt requires an adjacent '// AUDIT:' comment.",
                                    ),
                                )
                            }
                        }

                        else -> {
                            val rendered = value ?: argExpr.text
                            violations.add(
                                Violation(
                                    rule = RuleId.UG_14,
                                    path = file.relativePath,
                                    line = line,
                                    message = "@Suppress(\"$rendered\") is forbidden in src/main (only DEPRECATION, UNCHECKED_CAST, or audited unused in AppHttpTlsRuntime.kt).",
                                ),
                            )
                        }
                    }
                }
            }

            // 2. No test framework imports in src/main
            for (imp in file.ktFile.importDirectives) {
                val pathStr = imp.importPath?.pathStr ?: continue
                val forbidden = FORBIDDEN_MAIN_TEST_IMPORT_PREFIXES.any { prefix ->
                    pathStr == prefix || pathStr.startsWith("$prefix.")
                }
                if (forbidden) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_14,
                            path = file.relativePath,
                            line = file.lineIndex.lineOfOffset(imp.textRange.startOffset),
                            message = "Test dependency import '$pathStr' is forbidden in src/main.",
                        ),
                    )
                }
            }
        }

        return violations
    }

    fun checkUg15SecurityAndLintInvariants(
        snapshot: RepoSnapshot,
        parser: KotlinPsiParser,
    ): List<Violation> {
        val violations = ArrayList<Violation>()

        // 1. Zero lint-baseline.xml anywhere in repo
        for (baselinePath in snapshot.lintBaselinePaths) {
            violations.add(
                Violation(
                    rule = RuleId.UG_15,
                    path = baselinePath,
                    line = 1,
                    message = "lint-baseline.xml is forbidden; fix or explicitly audit-anchor Lint findings instead.",
                ),
            )
        }

        // 1b. Strictly lock lint.xml (allowed ONLY at androidApp/lint.xml for audited SelectedPhotoAccess path anchor)
        for (lintXmlPath in snapshot.lintXmlPaths) {
            checkLockedLintXml(snapshot.repoRoot.resolve(lintXmlPath), lintXmlPath, violations)
        }

        // 1c. Forbid lint baseline / lintConfig declarations in any build.gradle.kts (prevents filename bypass)
        for (gradleEntry in snapshot.gradleBuildFiles) {
            checkGradleNoLintBypass(gradleEntry.absolutePath, gradleEntry.relativePath, parser, violations)
        }

        // 2. Locked @SuppressLint in Kotlin non-test production sourceSets
        for (file in snapshot.nonTestProductionKotlinFiles) {
            for (entry in file.ktFile.collectDescendantsOfType<KtAnnotationEntry>()) {
                if (entry.shortName?.asString() != "SuppressLint") continue
                val line = file.lineIndex.lineOfOffset(entry.textRange.startOffset)
                val args = entry.argumentExpressions()
                if (args.isEmpty()) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_15,
                            path = file.relativePath,
                            line = line,
                            message = "@SuppressLint must specify a registered anchor ID.",
                        ),
                    )
                    continue
                }
                val hasAudit = hasAdjacentKotlinAuditComment(file.ktFile, file.lineIndex, line)
                for (argExpr in args) {
                    val ruleId = argExpr.staticStringLiteralOrNull()
                    if (ruleId == null) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = file.relativePath,
                                line = line,
                                message = "@SuppressLint argument '${argExpr.text}' must be a static registered anchor string.",
                            ),
                        )
                        continue
                    }
                    val allowedSuffixes = ALLOWED_LINT_ANCHORS[ruleId]
                    if (allowedSuffixes == null || !matchesAnySuffix(file.relativePath, allowedSuffixes)) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = file.relativePath,
                                line = line,
                                message = "@SuppressLint(\"$ruleId\") is not registered for '${file.relativePath}'.",
                            ),
                        )
                    } else if (!hasAudit) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = file.relativePath,
                                line = line,
                                message = "@SuppressLint(\"$ruleId\") requires an adjacent '// AUDIT:' comment.",
                            ),
                        )
                    }
                }
            }
        }

        // 3. Locked tools:ignore in XML non-test production sourceSets
        for (xmlEntry in snapshot.xmlFiles) {
            if (xmlEntry.sourceSet !in io.github.beingnoability.uvuplayer.archguard.model.ParsedKotlinFile.NON_TEST_PRODUCTION_SOURCE_SETS) {
                continue
            }
            val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(xmlEntry.absolutePath, StandardCharsets.UTF_8))
            checkXmlToolsIgnore(xmlEntry.relativePath, raw, violations)
        }

        // 4. Hard-assert <= 1 X509*TrustManager implementation across all src/main, ONLY in AppHttpTlsRuntime.kt
        val trustManagerLocations = ArrayList<Pair<String, Int>>()
        for (file in snapshot.mainKotlinFiles) {
            for (typeDecl in file.ktFile.collectDescendantsOfType<KtClassOrObject>()) {
                val implementsTrustManager = typeDecl.superTypeListEntries.any { entry ->
                    val refText = entry.typeReference?.let { normalizeWithoutComments(it) } ?: return@any false
                    TRUST_MANAGER_SUPERTYPE_REGEX.matches(refText)
                }
                if (!implementsTrustManager) continue
                val line = file.lineIndex.lineOfOffset(typeDecl.codeStartOffset())
                trustManagerLocations.add(file.relativePath to line)
                if (file.fileName != "AppHttpTlsRuntime.kt") {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_15,
                            path = file.relativePath,
                            line = line,
                            message = "Custom X509TrustManager implementation is allowed ONLY in AppHttpTlsRuntime.kt.",
                        ),
                    )
                }
            }
        }
        if (trustManagerLocations.size > 1) {
            for (i in 1 until trustManagerLocations.size) {
                val (path, line) = trustManagerLocations[i]
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = path,
                        line = line,
                        message = "At most 1 X509TrustManager implementation is allowed across src/main (found ${trustManagerLocations.size}).",
                    ),
                )
            }
        }

        // 5. Hard-assert androidApp/build.gradle.kts has language { enableSplit = false } inside bundle
        val androidAppDir = snapshot.repoRoot.resolve("androidApp")
        val androidGradlePath = androidAppDir.resolve("build.gradle.kts")
        if (Files.isDirectory(androidAppDir)) {
            if (!Files.isRegularFile(androidGradlePath)) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = "androidApp/build.gradle.kts",
                        line = 1,
                        message = "Missing androidApp/build.gradle.kts (must declare bundle { language { enableSplit = false } }).",
                    ),
                )
            } else {
                val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(androidGradlePath, StandardCharsets.UTF_8))
                val ktFile = parser.parseFile("build.gradle.kts", raw)
                if (!hasBundleLanguageEnableSplitFalse(ktFile)) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_15,
                            path = "androidApp/build.gradle.kts",
                            line = 1,
                            message = "androidApp/build.gradle.kts must set 'enableSplit = false' inside 'bundle { language { ... } }' so in-app language switching works on Play AAB.",
                        ),
                    )
                }
            }
        }

        // 6. Strictly read-only media sources & isolated WebDAV backup sync boundary
        checkReadOnlyMediaSourceIsolation(snapshot, violations)

        return violations
    }

    private val FORBIDDEN_MEDIA_HTTP_WRITE_VERBS = setOf(
        "PUT",
        "DELETE",
        "MKCOL",
        "MOVE",
        "COPY",
        "PROPPATCH",
    )
    private val FORBIDDEN_MEDIA_KTOR_WRITE_METHODS = setOf("Put", "Delete", "Patch")
    private val FORBIDDEN_SMB_WRITE_FLAGS = setOf(
        "GENERIC_WRITE",
        "GENERIC_ALL",
        "FILE_WRITE_DATA",
        "FILE_APPEND_DATA",
        "FILE_DELETE_CHILD",
        "FILE_DELETE",
        "WRITE_DAC",
        "WRITE_OWNER",
        "FILE_CREATE",
        "FILE_SUPERSEDE",
        "FILE_OVERWRITE",
        "FILE_OVERWRITE_IF",
        "FILE_OPEN_IF",
    )
    private val FORBIDDEN_BACKUP_SYNC_MEDIA_REFS = setOf(
        "WebDavConnection",
        "WebDavConnectionRepository",
        "WebDavConnectionRepositoryProvider",
        "WebDavSource",
        "WebDavClient",
        "WebDavMediaSourceProvider",
    )

    private fun checkReadOnlyMediaSourceIsolation(
        snapshot: RepoSnapshot,
        violations: MutableList<Violation>,
    ) {
        for (file in snapshot.nonTestProductionKotlinFiles) {
            val path = file.relativePath
            val isBackupSyncPkg = path.contains("/backup/webdav/") || file.fileName.startsWith("WebDavBackupSync")
            val isMediaSourcePkg = !isBackupSyncPkg && !path.contains("/backup/") &&
                (path.contains("/webdav/") || path.contains("/smb/") || path.contains("/local/"))

            if (isMediaSourcePkg && path.startsWith("player-core/")) {
                for (str in file.ktFile.collectDescendantsOfType<KtStringTemplateExpression>()) {
                    val lit = str.staticStringLiteralOrNull()?.trim()?.uppercase() ?: continue
                    if (lit in FORBIDDEN_MEDIA_HTTP_WRITE_VERBS) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(str.textRange.startOffset),
                                message = "Media sources are strictly read-only; HTTP write verb \"$lit\" is forbidden in '$path'.",
                            ),
                        )
                    }
                }
                for (qual in file.ktFile.collectDescendantsOfType<KtQualifiedExpression>()) {
                    val recvText = qual.receiverExpression.text.trim()
                    val selRef = (qual.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()
                    if (recvText.endsWith("HttpMethod") && selRef in FORBIDDEN_MEDIA_KTOR_WRITE_METHODS) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(qual.textRange.startOffset),
                                message = "Media sources are strictly read-only; HttpMethod.$selRef is forbidden in '$path'.",
                            ),
                        )
                    }
                    if ((recvText.endsWith("AccessMask") || recvText.endsWith("SMB2AccessMask")) && selRef == "DELETE") {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(qual.textRange.startOffset),
                                message = "Media sources are strictly read-only; $recvText.DELETE is forbidden in '$path'.",
                            ),
                        )
                    }
                    val selCall = qual.selectorExpression as? KtCallExpression
                    val callName = selCall?.calleeSimpleName()
                    if (callName == "deleteRecursively" || (callName == "delete" && recvText.contains("DocumentFile"))) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(qual.textRange.startOffset),
                                message = "Media sources are strictly read-only; '$callName()' is forbidden in '$path'.",
                            ),
                        )
                    }
                }
                for (ref in file.ktFile.collectDescendantsOfType<KtNameReferenceExpression>()) {
                    val name = ref.getReferencedName()
                    if (name.startsWith("WebDavBackupSync")) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(ref.textRange.startOffset),
                                message = "Media source package '$path' must not reference '$name'.",
                            ),
                        )
                    } else if (path.contains("/smb/") && name in FORBIDDEN_SMB_WRITE_FLAGS) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(ref.textRange.startOffset),
                                message = "SMB media source is strictly read-only; write flag '$name' is forbidden in '$path'.",
                            ),
                        )
                    }
                }
                for (imp in file.ktFile.importDirectives) {
                    val impPath = imp.importPath?.pathStr ?: continue
                    if (impPath.contains(".backup.webdav.") || impPath.endsWith(".WebDavBackupSyncClient") || impPath.endsWith(".WebDavBackupSyncCoordinator")) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(imp.textRange.startOffset),
                                message = "Media source package '$path' must not import backup sync symbol '$impPath'.",
                            ),
                        )
                    }
                }
            }

            if (isBackupSyncPkg && path.startsWith("player-core/")) {
                for (imp in file.ktFile.importDirectives) {
                    val impPath = imp.importPath?.pathStr ?: continue
                    val simpleName = impPath.substringAfterLast('.')
                    if (simpleName in FORBIDDEN_BACKUP_SYNC_MEDIA_REFS || impPath.contains(".webdav.WebDavConnection")) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(imp.textRange.startOffset),
                                message = "App backup sync '$path' must stay physically isolated from media-source type '$impPath'.",
                            ),
                        )
                    }
                }
                for (ref in file.ktFile.collectDescendantsOfType<KtNameReferenceExpression>()) {
                    val name = ref.getReferencedName()
                    if (name in FORBIDDEN_BACKUP_SYNC_MEDIA_REFS) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_15,
                                path = path,
                                line = file.lineIndex.lineOfOffset(ref.textRange.startOffset),
                                message = "App backup sync '$path' must not reference media-source symbol '$name'.",
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun checkLockedLintXml(
        absolutePath: java.nio.file.Path,
        relativePath: String,
        violations: MutableList<Violation>,
    ) {
        if (relativePath != "androidApp/lint.xml") {
            violations.add(
                Violation(
                    rule = RuleId.UG_15,
                    path = relativePath,
                    line = 1,
                    message = "lint.xml is allowed ONLY at androidApp/lint.xml for the audited SelectedPhotoAccess anchor.",
                ),
            )
            return
        }
        val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(absolutePath, StandardCharsets.UTF_8))
        if (!XML_AUDIT_COMMENT_REGEX.containsMatchIn(raw)) {
            violations.add(
                Violation(
                    rule = RuleId.UG_15,
                    path = relativePath,
                    line = 1,
                    message = "androidApp/lint.xml must contain an '<!-- AUDIT: ... -->' comment.",
                ),
            )
        }
        val doc = runCatching {
            DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder().parse(absolutePath.toFile())
        }.getOrNull()
        if (doc == null) {
            violations.add(
                Violation(
                    rule = RuleId.UG_15,
                    path = relativePath,
                    line = 1,
                    message = "Failed to parse androidApp/lint.xml as XML.",
                ),
            )
            return
        }
        val rootEl = doc.documentElement
        if (rootEl == null || rootEl.tagName != "lint" || rootEl.attributes.length != 0) {
            violations.add(
                Violation(
                    rule = RuleId.UG_15,
                    path = relativePath,
                    line = 1,
                    message = "androidApp/lint.xml root must be a bare <lint> element with no attributes.",
                ),
            )
            return
        }
        val childElements = (0 until rootEl.childNodes.length)
            .mapNotNull { rootEl.childNodes.item(it) as? Element }
        val issues = doc.getElementsByTagName("issue")
        if (issues.length != 1 || childElements.size != 1 || childElements[0].tagName != "issue") {
            violations.add(
                Violation(
                    rule = RuleId.UG_15,
                    path = relativePath,
                    line = 1,
                    message = "androidApp/lint.xml must contain exactly one <issue id=\"SelectedPhotoAccess\"> element.",
                ),
            )
            return
        }
        for (i in 0 until issues.length) {
            val issue = issues.item(i) as? Element ?: continue
            val id = issue.getAttribute("id")
            val severity = issue.getAttribute("severity")
            if (id != "SelectedPhotoAccess" || severity.isNotEmpty()) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = relativePath,
                        line = 1,
                        message = "androidApp/lint.xml may only path-ignore SelectedPhotoAccess (found id='$id', severity='$severity').",
                    ),
                )
                continue
            }
            val ignores = issue.getElementsByTagName("ignore")
            if (ignores.length != 1) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = relativePath,
                        line = 1,
                        message = "androidApp/lint.xml SelectedPhotoAccess must have exactly one <ignore path=\"src/main/AndroidManifest.xml\" />.",
                    ),
                )
                continue
            }
            val ignoreEl = ignores.item(0) as? Element
            val pathAttr = ignoreEl?.getAttribute("path")
            val regexpAttr = ignoreEl?.getAttribute("regexp")
            if (pathAttr != "src/main/AndroidManifest.xml" || !regexpAttr.isNullOrEmpty()) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = relativePath,
                        line = 1,
                        message = "androidApp/lint.xml SelectedPhotoAccess ignore must strictly target path=\"src/main/AndroidManifest.xml\".",
                    ),
                )
            }
        }
    }

    private fun checkXmlToolsIgnore(
        relativePath: String,
        raw: String,
        violations: MutableList<Violation>,
    ) {
        val lineIndex = LineIndex(raw)
        val masked = maskXmlCommentsPreservingNewlines(raw)

        for (match in XML_TOOLS_IGNORE_REGEX.findAll(masked)) {
            val offset = match.range.first
            val line = lineIndex.lineOfOffset(offset)
            val ids = match.groupValues[1]
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (ids.isEmpty()) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = relativePath,
                        line = line,
                        message = "Empty tools:ignore attribute is forbidden.",
                    ),
                )
                continue
            }

            val hasAudit = hasAdjacentXmlAuditComment(raw, masked, lineIndex, offset, line)
            for (ruleId in ids) {
                val allowedSuffixes = ALLOWED_LINT_ANCHORS[ruleId]
                if (allowedSuffixes == null || !matchesAnySuffix(relativePath, allowedSuffixes)) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_15,
                            path = relativePath,
                            line = line,
                            message = "tools:ignore=\"$ruleId\" is not registered for '$relativePath'.",
                        ),
                    )
                } else if (!hasAudit) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_15,
                            path = relativePath,
                            line = line,
                            message = "tools:ignore=\"$ruleId\" requires an adjacent '<!-- AUDIT: ... -->' comment.",
                        ),
                    )
                }
            }
        }
    }

    private fun hasAdjacentXmlAuditComment(
        raw: String,
        masked: String,
        lineIndex: LineIndex,
        attrOffset: Int,
        attrLine: Int,
    ): Boolean {
        // 1. Same line as tools:ignore
        if (XML_AUDIT_COMMENT_REGEX.containsMatchIn(lineIndex.lineText(attrLine))) return true

        // 2. Preceding comment block immediately above attrLine
        if (hasPrecedingXmlAuditCommentAboveLine(lineIndex, attrLine)) return true

        // 3. Preceding comment block immediately above the opening '<tag' containing tools:ignore
        val tagStartOffset = masked.lastIndexOf('<', attrOffset)
        if (tagStartOffset >= 0) {
            val tagStartLine = lineIndex.lineOfOffset(tagStartOffset)
            if (XML_AUDIT_COMMENT_REGEX.containsMatchIn(lineIndex.lineText(tagStartLine))) return true
            if (hasPrecedingXmlAuditCommentAboveLine(lineIndex, tagStartLine)) return true
            // Also check multi-line comment ending right before tagStartOffset
            val beforeTag = raw.substring(0, tagStartOffset).trimEnd()
            if (beforeTag.endsWith("-->")) {
                val commentStart = beforeTag.lastIndexOf("<!--")
                if (commentStart >= 0) {
                    val commentBody = beforeTag.substring(commentStart)
                    if (XML_AUDIT_COMMENT_REGEX.containsMatchIn(commentBody)) return true
                }
            }
        }
        return false
    }

    private fun hasPrecedingXmlAuditCommentAboveLine(lineIndex: LineIndex, targetLine: Int): Boolean {
        var cursor = targetLine - 1
        var insideComment = false
        while (cursor >= 1) {
            val trimmed = lineIndex.lineText(cursor).trim()
            if (trimmed.isEmpty()) break
            if (XML_AUDIT_COMMENT_REGEX.containsMatchIn(trimmed)) return true
            if (trimmed.endsWith("-->")) {
                insideComment = !trimmed.startsWith("<!--")
                cursor -= 1
                continue
            }
            if (insideComment) {
                if (trimmed.startsWith("<!--")) {
                    insideComment = false
                }
                cursor -= 1
                continue
            }
            if (trimmed.startsWith("<!--")) {
                cursor -= 1
                continue
            }
            break
        }
        return false
    }

    private fun maskXmlCommentsPreservingNewlines(raw: String): String {
        val chars = raw.toCharArray()
        for (match in XML_COMMENT_REGEX.findAll(raw)) {
            for (i in match.range) {
                if (chars[i] != '\n') chars[i] = ' '
            }
        }
        return String(chars)
    }

    private fun matchesAnySuffix(relativePath: String, allowedSuffixes: Set<String>): Boolean =
        allowedSuffixes.any { suffix ->
            relativePath == suffix || relativePath.endsWith("/$suffix")
        }

    private fun hasBundleLanguageEnableSplitFalse(ktFile: org.jetbrains.kotlin.psi.KtFile): Boolean {
        for (bundleCall in ktFile.collectDescendantsOfType<KtCallExpression>()) {
            if (bundleCall.calleeSimpleName() != "bundle") continue
            val bundleBody = extractLambdaBody(bundleCall) ?: continue
            for (langCall in bundleBody.collectDescendantsOfType<KtCallExpression>()) {
                if (langCall.calleeSimpleName() != "language") continue
                val langBody = extractLambdaBody(langCall) ?: continue

                val hasAssignment = langBody.collectDescendantsOfType<KtBinaryExpression>().any { bin ->
                    bin.operationToken == KtTokens.EQ &&
                        bin.left?.text?.trim() == "enableSplit" &&
                        (bin.right as? KtConstantExpression)?.text == "false"
                }
                if (hasAssignment) return true

                val hasSetCall = langBody.collectDescendantsOfType<KtQualifiedExpression>().any { qual ->
                    val recv = (qual.receiverExpression as? KtNameReferenceExpression)?.getReferencedName()
                    val sel = qual.selectorExpression as? KtCallExpression
                    recv == "enableSplit" &&
                        sel?.calleeSimpleName() == "set" &&
                        (sel.valueArguments.firstOrNull()?.getArgumentExpression() as? KtConstantExpression)?.text == "false"
                }
                if (hasSetCall) return true
            }
        }
        return false
    }

    private val FORBIDDEN_GRADLE_LINT_PROPS = setOf("baseline", "lintConfig")

    private fun checkGradleNoLintBypass(
        gradlePath: java.nio.file.Path,
        relativePath: String,
        parser: KotlinPsiParser,
        violations: MutableList<Violation>,
    ) {
        val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(gradlePath, StandardCharsets.UTF_8))
        val ktFile = parser.parseFile(gradlePath.fileName.toString(), raw)
        val lineIndex = LineIndex(raw)

        for (bin in ktFile.collectDescendantsOfType<KtBinaryExpression>()) {
            if (bin.operationToken != KtTokens.EQ) continue
            val lhs = bin.left ?: continue
            val propName = when (lhs) {
                is KtNameReferenceExpression -> lhs.getReferencedName()
                is KtQualifiedExpression -> (lhs.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()
                else -> null
            }
            if (propName != null && propName in FORBIDDEN_GRADLE_LINT_PROPS) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = relativePath,
                        line = lineIndex.lineOfOffset(bin.textRange.startOffset),
                        message = "Configuring '$propName' in '$relativePath' is forbidden; lint baselines and custom lintConfig overrides are disallowed.",
                    ),
                )
            }
        }

        for (call in ktFile.collectDescendantsOfType<KtCallExpression>()) {
            val callee = call.calleeSimpleName()
            if (callee != null && callee in FORBIDDEN_GRADLE_LINT_PROPS) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = relativePath,
                        line = lineIndex.lineOfOffset(call.textRange.startOffset),
                        message = "Calling '$callee(...)' in '$relativePath' is forbidden; lint baselines and custom lintConfig overrides are disallowed.",
                    ),
                )
            }
        }

        for (qual in ktFile.collectDescendantsOfType<KtQualifiedExpression>()) {
            val recvName = when (val recv = qual.receiverExpression) {
                is KtNameReferenceExpression -> recv.getReferencedName()
                is KtQualifiedExpression -> (recv.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()
                else -> null
            }
            val selCall = qual.selectorExpression as? KtCallExpression
            if (recvName != null && recvName in FORBIDDEN_GRADLE_LINT_PROPS && selCall?.calleeSimpleName() == "set") {
                violations.add(
                    Violation(
                        rule = RuleId.UG_15,
                        path = relativePath,
                        line = lineIndex.lineOfOffset(qual.textRange.startOffset),
                        message = "Setting '$recvName' in '$relativePath' is forbidden; lint baselines and custom lintConfig overrides are disallowed.",
                    ),
                )
            }
        }
    }

    private fun extractLambdaBody(call: KtCallExpression) =
        call.lambdaArguments.firstOrNull()?.getLambdaExpression()?.bodyExpression
            ?: call.valueArguments.mapNotNull { it.getArgumentExpression() as? KtLambdaExpression }.lastOrNull()?.bodyExpression
}
