package io.github.beingnoability.uvuplayer.archguard.rules

import io.github.beingnoability.uvuplayer.archguard.model.LineIndex
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.KotlinPsiParser
import io.github.beingnoability.uvuplayer.archguard.psi.calleeSimpleName
import io.github.beingnoability.uvuplayer.archguard.psi.normalizeWithoutComments
import io.github.beingnoability.uvuplayer.archguard.psi.staticStringLiteralOrNull
import io.github.beingnoability.uvuplayer.archguard.psi.stripKotlinCommentsPreservingLines
import io.github.beingnoability.uvuplayer.archguard.scan.RepoScanner
import io.github.beingnoability.uvuplayer.archguard.scan.RepoSnapshot
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * UG-05: 9-module compile-time zero-coupling boundary enforcement.
 * Preserves 100% of `scripts/check-contracts.sh` Step 1 plus `:player-core-spi` and `:source-*` purity invariants.
 */
object ModuleBoundaryRule {
    private val CORE_MODULES = listOf("player-core-spi", "player-core-ui-kit", "player-core")
    private val CORE_FORBIDDEN_GRADLE_DEPS = listOf(":ext-", ":source-", ":plugin-anime")

    private val PLAYER_CORE_SPI_FORBIDDEN_GRADLE_TOKENS = listOf(
        "media3",
        "libmpv",
        "smbj",
        "sqldelight",
        "ktor.okhttp",
        "ktor-okhttp",
        "ktor_okhttp",
    )

    private val PLAYER_CORE_SPI_FORBIDDEN_SOURCE_PATTERNS = listOf(
        Regex("\\bandroidx\\.media3\\b"),
        Regex("\\bdev\\.jdtech\\.mpv\\b"),
        Regex("\\bcom\\.hierynomus\\.smbj\\b"),
        Regex("\\bapp\\.cash\\.sqldelight\\b"),
        Regex("\\bio\\.ktor\\.client\\.engine\\.okhttp\\b"),
    )

    private val EXT_SOURCE_SPI_FORBIDDEN_GRADLE_TOKENS = listOf(
        "android",
        "compose",
        "ktor.okhttp",
        "ktor-okhttp",
        "dandanplay",
        "bangumi",
    )

    private val EXT_SOURCE_SPI_FORBIDDEN_SOURCE_PATTERNS = listOf(
        Regex("\\bdandanplay\\b"),
        Regex("\\bBangumi[A-Z_]"),
        Regex("bgm\\.tv"),
        Regex("source\\.bangumi"),
        Regex("source\\.dandanplay"),
        Regex("\\bandroid\\."),
        Regex("\\bandroidx\\."),
        Regex("ktor\\.client\\.engine\\.okhttp"),
    )

    private val HOST_EXTENSION_SIBLINGS = listOf(
        "ext-danmaku" to ":ext-comment",
        "ext-comment" to ":ext-danmaku",
    )

    private val HOST_FORBIDDEN_SOURCE_PATTERNS = listOf(
        Regex("dandanplay", RegexOption.IGNORE_CASE),
        Regex("bangumi", RegexOption.IGNORE_CASE),
    )

    private val SOURCE_FORBIDDEN_ANDROID_PLUGIN_TOKENS = listOf(
        "com.android",
        "android.library",
        "android.application",
    )

    private val SOURCE_FORBIDDEN_IMPORT_PREFIXES = listOf(
        "android.",
        "androidx.",
        "io.ktor.client.engine.okhttp",
    )

    private val SOURCE_FORBIDDEN_OKHTTP_TOKENS = listOf(
        "ktor.okhttp",
        "ktor-okhttp",
        "ktor_okhttp",
    )

    private val SCANNABLE_EXTENSIONS = setOf(".kt", ".java", ".xml", ".kts", ".pro")

    fun checkUg05ModuleCoupling(snapshot: RepoSnapshot, parser: KotlinPsiParser): List<Violation> {
        val violations = ArrayList<Violation>()
        val root = snapshot.repoRoot

        checkNoLegacyMonolithDirs(root, violations)
        checkCoreModuleGradleBoundaries(root, parser, violations)
        checkPlayerCoreSpiPurity(root, parser, violations)
        checkExtSourceSpiPurity(root, parser, violations)
        checkHostExtensionIsolation(root, parser, violations)
        checkSourceModulesPurity(root, parser, violations)

        return violations
    }

    private fun checkNoLegacyMonolithDirs(root: Path, violations: MutableList<Violation>) {
        Files.list(root).use { stream ->
            stream.sorted().forEach { entry ->
                val name = entry.fileName?.toString().orEmpty()
                if (name.startsWith("plugin-anime")) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_05,
                            path = name,
                            line = 1,
                            message = "Legacy monolith directory '$name' must not exist.",
                        ),
                    )
                }
            }
        }
    }

    private fun checkCoreModuleGradleBoundaries(
        root: Path,
        parser: KotlinPsiParser,
        violations: MutableList<Violation>,
    ) {
        for (coreMod in CORE_MODULES) {
            val gradlePath = root.resolve("$coreMod/build.gradle.kts")
            if (!Files.isRegularFile(gradlePath)) continue
            val rel = "$coreMod/build.gradle.kts"
            val codeOnly = readCommentStrippedKts(gradlePath, parser)
            val lines = codeOnly.split('\n')
            for (forbidden in CORE_FORBIDDEN_GRADLE_DEPS) {
                val matchLine = lines.indexOfFirst { it.contains(forbidden) }
                if (matchLine >= 0) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_05,
                            path = rel,
                            line = matchLine + 1,
                            message = ":$coreMod must not depend on '$forbidden'.",
                        ),
                    )
                }
            }
        }
    }

    private fun checkPlayerCoreSpiPurity(
        root: Path,
        parser: KotlinPsiParser,
        violations: MutableList<Violation>,
    ) {
        val gradlePath = root.resolve("player-core-spi/build.gradle.kts")
        if (Files.isRegularFile(gradlePath)) {
            val rel = "player-core-spi/build.gradle.kts"
            val codeOnly = readCommentStrippedKts(gradlePath, parser)
            val lines = codeOnly.split('\n')
            for (token in PLAYER_CORE_SPI_FORBIDDEN_GRADLE_TOKENS) {
                val matchLine = lines.indexOfFirst { it.lowercase().contains(token) }
                if (matchLine >= 0) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_05,
                            path = rel,
                            line = matchLine + 1,
                            message = ":player-core-spi must not depend on '$token'.",
                        ),
                    )
                }
            }
        }

        val spiSrcDir = root.resolve("player-core-spi/src/main")
        for (file in scanFiles(spiSrcDir)) {
            val rel = RepoScanner.toPosixRelative(root, file)
            val content = readFileForPurityCheck(file, parser, stripKotlinComments = true)
            val lineIndex = LineIndex(content)
            for (pattern in PLAYER_CORE_SPI_FORBIDDEN_SOURCE_PATTERNS) {
                val match = pattern.find(content)
                if (match != null) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_05,
                            path = rel,
                            line = lineIndex.lineOfOffset(match.range.first),
                            message = ":player-core-spi violates runtime purity (matched '${pattern.pattern}').",
                        ),
                    )
                }
            }
        }
    }

    private fun checkExtSourceSpiPurity(
        root: Path,
        parser: KotlinPsiParser,
        violations: MutableList<Violation>,
    ) {
        val gradlePath = root.resolve("ext-source-spi/build.gradle.kts")
        if (Files.isRegularFile(gradlePath)) {
            val rel = "ext-source-spi/build.gradle.kts"
            val codeOnly = readCommentStrippedKts(gradlePath, parser)
            val lines = codeOnly.split('\n')
            for (forbidden in EXT_SOURCE_SPI_FORBIDDEN_GRADLE_TOKENS) {
                val matchLine = lines.indexOfFirst { it.lowercase().contains(forbidden) }
                if (matchLine >= 0) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_05,
                            path = rel,
                            line = matchLine + 1,
                            message = ":ext-source-spi must remain pure JVM and platform-agnostic (forbidden token '$forbidden').",
                        ),
                    )
                }
            }
        }

        val spiSrcDir = root.resolve("ext-source-spi/src/main")
        for (file in scanFiles(spiSrcDir)) {
            val rel = RepoScanner.toPosixRelative(root, file)
            val content = KotlinPsiParser.normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8))
            val lineIndex = LineIndex(content)
            for (pattern in EXT_SOURCE_SPI_FORBIDDEN_SOURCE_PATTERNS) {
                val match = pattern.find(content)
                if (match != null) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_05,
                            path = rel,
                            line = lineIndex.lineOfOffset(match.range.first),
                            message = ":ext-source-spi violates purity boundary (matched '${pattern.pattern}').",
                        ),
                    )
                }
            }
        }
    }

    private fun checkHostExtensionIsolation(
        root: Path,
        parser: KotlinPsiParser,
        violations: MutableList<Violation>,
    ) {
        for ((hostMod, sibling) in HOST_EXTENSION_SIBLINGS) {
            val gradlePath = root.resolve("$hostMod/build.gradle.kts")
            if (Files.isRegularFile(gradlePath)) {
                val rel = "$hostMod/build.gradle.kts"
                val codeOnly = readCommentStrippedKts(gradlePath, parser)
                val lines = codeOnly.split('\n')
                for (forbidden in listOf(":source-", sibling, ":plugin-anime")) {
                    val matchLine = lines.indexOfFirst { it.contains(forbidden) }
                    if (matchLine >= 0) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_05,
                                path = rel,
                                line = matchLine + 1,
                                message = ":$hostMod must not depend on '$forbidden'.",
                            ),
                        )
                    }
                }
            }

            val hostSrcDir = root.resolve("$hostMod/src/main")
            for (file in scanFiles(hostSrcDir)) {
                val rel = RepoScanner.toPosixRelative(root, file)
                val content = KotlinPsiParser.normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8))
                val lineIndex = LineIndex(content)
                for (pattern in HOST_FORBIDDEN_SOURCE_PATTERNS) {
                    val match = pattern.find(content)
                    if (match != null) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_05,
                                path = rel,
                                line = lineIndex.lineOfOffset(match.range.first),
                                message = ":$hostMod violates zero-coupling boundary (matched '${pattern.pattern}').",
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun checkSourceModulesPurity(
        root: Path,
        parser: KotlinPsiParser,
        violations: MutableList<Violation>,
    ) {
        val sourceModules = linkedSetOf("source-dandanplay", "source-bangumi")
        Files.list(root).use { stream ->
            stream.sorted().forEach { entry ->
                val name = entry.fileName?.toString().orEmpty()
                if (Files.isDirectory(entry) && name.startsWith("source-")) {
                    sourceModules.add(name)
                }
            }
        }

        for (srcMod in sourceModules) {
            val gradlePath = root.resolve("$srcMod/build.gradle.kts")
            if (Files.isRegularFile(gradlePath)) {
                val rel = "$srcMod/build.gradle.kts"
                val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(gradlePath, StandardCharsets.UTF_8))
                val ktFile = parser.parseFile(gradlePath.fileName.toString(), raw)
                val lineIndex = LineIndex(raw)
                val codeOnly = stripKotlinCommentsPreservingLines(ktFile)
                val lines = codeOnly.split('\n')

                for (token in SOURCE_FORBIDDEN_ANDROID_PLUGIN_TOKENS) {
                    val idx = lines.indexOfFirst { it.contains(token) }
                    if (idx >= 0) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_05,
                                path = rel,
                                line = idx + 1,
                                message = ":$srcMod must be pure JVM (forbidden Android plugin '$token').",
                            ),
                        )
                    }
                }

                checkSourceGradleOkHttpDeps(ktFile, lineIndex, srcMod, rel, violations)
            }

            val srcDir = root.resolve("$srcMod/src/main")
            for (file in scanFiles(srcDir)) {
                val fileName = file.fileName?.toString().orEmpty()
                val rel = RepoScanner.toPosixRelative(root, file)
                if (fileName.endsWith(".kt")) {
                    val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8))
                    val ktFile = parser.parseFile(fileName, raw)
                    val lineIndex = LineIndex(raw)
                    for (imp in ktFile.importDirectives) {
                        val pathStr = imp.importPath?.pathStr ?: continue
                        if (SOURCE_FORBIDDEN_IMPORT_PREFIXES.any { pathStr.startsWith(it) }) {
                            violations.add(
                                Violation(
                                    rule = RuleId.UG_05,
                                    path = rel,
                                    line = lineIndex.lineOfOffset(imp.textRange.startOffset),
                                    message = ":$srcMod must be pure JVM (forbidden import '$pathStr').",
                                ),
                            )
                        }
                    }
                    val stripped = stripKotlinCommentsPreservingLines(ktFile)
                    val strippedLines = stripped.split('\n')
                    strippedLines.forEachIndexed { idx, line ->
                        if (!line.trimStart().startsWith("import ") &&
                            (Regex("\\bandroid\\.").containsMatchIn(line) ||
                                Regex("\\bandroidx\\.").containsMatchIn(line) ||
                                line.contains("ktor.client.engine.okhttp"))
                        ) {
                            violations.add(
                                Violation(
                                    rule = RuleId.UG_05,
                                    path = rel,
                                    line = idx + 1,
                                    message = ":$srcMod must be pure JVM (forbidden Android/ktor-okhttp reference).",
                                ),
                            )
                        }
                    }
                } else if (fileName.endsWith(".java")) {
                    val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8))
                    val lines = raw.split('\n')
                    lines.forEachIndexed { idx, line ->
                        if (Regex("\\b(android|androidx)\\.|ktor\\.client\\.engine\\.okhttp").containsMatchIn(line)) {
                            violations.add(
                                Violation(
                                    rule = RuleId.UG_05,
                                    path = rel,
                                    line = idx + 1,
                                    message = ":$srcMod must be pure JVM (forbidden Android/ktor-okhttp reference).",
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun checkSourceGradleOkHttpDeps(
        ktFile: org.jetbrains.kotlin.psi.KtFile,
        lineIndex: LineIndex,
        srcMod: String,
        rel: String,
        violations: MutableList<Violation>,
    ) {
        for (depsCall in ktFile.collectDescendantsOfType<KtCallExpression>()) {
            if (depsCall.calleeSimpleName() != "dependencies") continue
            val body = depsCall.lambdaArguments.firstOrNull()?.getLambdaExpression()?.bodyExpression
                ?: depsCall.valueArguments
                    .mapNotNull { it.getArgumentExpression() as? KtLambdaExpression }
                    .lastOrNull()
                    ?.bodyExpression
                ?: continue

            for (call in body.collectDescendantsOfType<KtCallExpression>()) {
                val hasEnclosingDepCall = call.parents
                    .takeWhile { it != body }
                    .any { it is KtCallExpression }
                if (hasEnclosingDepCall) continue

                val configName = resolveDependencyConfigName(call) ?: continue
                if (isTestDependencyConfig(configName)) continue

                val argsText = call.valueArgumentList?.let { normalizeWithoutComments(it) }.orEmpty()
                if (SOURCE_FORBIDDEN_OKHTTP_TOKENS.any { argsText.contains(it) }) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_05,
                            path = rel,
                            line = lineIndex.lineOfOffset(call.textRange.startOffset),
                            message = ":$srcMod must not declare production ktor-okhttp dependency (config '$configName').",
                        ),
                    )
                }
            }
        }
    }

    private fun resolveDependencyConfigName(call: KtCallExpression): String? {
        val rawName = call.calleeSimpleName()
            ?: call.calleeExpression?.staticStringLiteralOrNull()
            ?: return null
        if (rawName == "add") {
            return call.valueArguments.firstOrNull()?.getArgumentExpression()?.staticStringLiteralOrNull() ?: "add"
        }
        return rawName
    }

    private fun isTestDependencyConfig(configName: String): Boolean =
        configName.startsWith("test") || configName.startsWith("androidTest")

    internal fun readCommentStrippedKts(gradlePath: Path, parser: KotlinPsiParser): String {
        val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(gradlePath, StandardCharsets.UTF_8))
        val ktFile = parser.parseFile(gradlePath.fileName.toString(), raw)
        return stripKotlinCommentsPreservingLines(ktFile)
    }

    private fun readFileForPurityCheck(file: Path, parser: KotlinPsiParser, stripKotlinComments: Boolean): String {
        val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(file, StandardCharsets.UTF_8))
        if (stripKotlinComments && (file.fileName.toString().endsWith(".kt") || file.fileName.toString().endsWith(".kts"))) {
            return stripKotlinCommentsPreservingLines(parser.parseFile(file.fileName.toString(), raw))
        }
        return raw
    }

    private fun scanFiles(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        val out = ArrayList<Path>()
        Files.walkFileTree(
            dir,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (d.fileName?.toString() == "build") return FileVisitResult.SKIP_SUBTREE
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) {
                        val name = file.fileName?.toString().orEmpty()
                        if (SCANNABLE_EXTENSIONS.any { name.endsWith(it) }) {
                            out.add(file)
                        }
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        out.sort()
        return out
    }
}
