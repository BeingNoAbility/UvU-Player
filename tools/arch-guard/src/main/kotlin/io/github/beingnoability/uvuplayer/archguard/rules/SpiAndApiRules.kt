package io.github.beingnoability.uvuplayer.archguard.rules

import io.github.beingnoability.uvuplayer.archguard.api.PublicApiSnapshotGenerator
import io.github.beingnoability.uvuplayer.archguard.model.ParsedKotlinFile
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.KotlinPsiParser
import io.github.beingnoability.uvuplayer.archguard.psi.codeStartOffset
import io.github.beingnoability.uvuplayer.archguard.psi.isComposable
import io.github.beingnoability.uvuplayer.archguard.psi.isEffectivelyPublic
import io.github.beingnoability.uvuplayer.archguard.psi.normalizeWithoutComments
import io.github.beingnoability.uvuplayer.archguard.scan.RepoSnapshot
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

object SpiAndApiRules {
    val EXPLICIT_API_MODULES: List<String> = listOf(
        "player-core-spi",
        "ext-source-spi",
        "player-core-ui-kit",
    )

    val NON_EXPLICIT_API_MODULES: List<String> = listOf(
        "player-core",
        "ext-danmaku",
        "ext-comment",
        "source-dandanplay",
        "source-bangumi",
        "androidApp",
    )

    private val EXPLICIT_API_CALL_REGEX = Regex("\\bexplicitApi(?:Strict)?\\s*\\(\\s*\\)")

    fun checkUg06SpiComposableZeroDefaultParams(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        val spiFiles = snapshot.mainKotlinFiles.filter { it.moduleName == "player-core-spi" }
        for (file in spiFiles) {
            for (ktClass in file.ktFile.collectDescendantsOfType<KtClass>()) {
                if (!ktClass.isInterface()) continue
                val ifaceName = ktClass.name ?: "<anonymous>"
                val functions = ktClass.body?.functions.orEmpty()
                for (fn in functions) {
                    if (!fn.isComposable()) continue
                    for (param in fn.valueParameters) {
                        if (param.defaultValue != null) {
                            violations.add(
                                Violation(
                                    rule = RuleId.UG_06,
                                    path = file.relativePath,
                                    line = file.lineIndex.lineOfOffset(param.textRange.startOffset),
                                    message = ":player-core-spi interface '$ifaceName' @Composable method '${fn.name}' must not declare default value on parameter '${param.name}'.",
                                ),
                            )
                        }
                    }
                }
            }
        }
        return violations
    }

    fun checkUg07SpiConsumerRulesCoverage(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        val spiFiles = snapshot.mainKotlinFiles.filter { it.moduleName == "player-core-spi" }
        if (spiFiles.isEmpty()) return violations

        val proPath = snapshot.repoRoot.resolve("player-core-spi/consumer-rules.pro")
        if (!Files.isRegularFile(proPath)) {
            violations.add(
                Violation(
                    rule = RuleId.UG_07,
                    path = "player-core-spi/consumer-rules.pro",
                    line = 1,
                    message = "Missing player-core-spi/consumer-rules.pro required to cover :player-core-spi public types.",
                ),
            )
            return violations
        }

        val keepRules = parseProguardKeepRules(
            KotlinPsiParser.normalizeLineEndings(Files.readString(proPath, StandardCharsets.UTF_8)),
        )
        val publicTypes = extractPublicTypes(spiFiles)
        val directSupersByFqcn = publicTypes.associate { it.binaryFqcn to it.directSuperFqcns }

        for (type in publicTypes) {
            val transitiveSupers = computeTransitiveSupertypes(type.binaryFqcn, directSupersByFqcn)
            val covered = keepRules.any { rule -> rule.matchesType(type, transitiveSupers) }
            if (!covered) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_07,
                        path = type.relativePath,
                        line = type.line,
                        message = ":player-core-spi public type '${type.binaryFqcn}' is not covered by any -keep rule in player-core-spi/consumer-rules.pro.",
                    ),
                )
            }

            if (type.isSealed) {
                val hasSubclassKeep = keepRules.any { rule -> rule.matchesSealedSubclasses(type.binaryFqcn) }
                if (!hasSubclassKeep) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_07,
                            path = type.relativePath,
                            line = type.line,
                            message = ":player-core-spi sealed type '${type.binaryFqcn}' requires a subclass -keep rule (implements/extends ${type.binaryFqcn} or ${type.binaryFqcn}\$*) in player-core-spi/consumer-rules.pro.",
                        ),
                    )
                }
            }
        }

        return violations
    }

    fun checkUg08ExplicitApiAndSnapshots(snapshot: RepoSnapshot, parser: KotlinPsiParser): List<Violation> {
        val violations = ArrayList<Violation>()

        // 1. Verify explicitApi() placement across the 9 modules
        for (mod in EXPLICIT_API_MODULES) {
            val gradlePath = snapshot.repoRoot.resolve("$mod/build.gradle.kts")
            val rel = "$mod/build.gradle.kts"
            if (!Files.isRegularFile(gradlePath)) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_08,
                        path = rel,
                        line = 1,
                        message = "Missing $rel; :$mod must declare explicitApi().",
                    ),
                )
                continue
            }
            val codeOnly = ModuleBoundaryRule.readCommentStrippedKts(gradlePath, parser)
            if (!EXPLICIT_API_CALL_REGEX.containsMatchIn(codeOnly)) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_08,
                        path = rel,
                        line = 1,
                        message = ":$mod must declare explicitApi() in build.gradle.kts.",
                    ),
                )
            }
        }

        for (mod in NON_EXPLICIT_API_MODULES) {
            val gradlePath = snapshot.repoRoot.resolve("$mod/build.gradle.kts")
            if (!Files.isRegularFile(gradlePath)) continue
            val rel = "$mod/build.gradle.kts"
            val codeOnly = ModuleBoundaryRule.readCommentStrippedKts(gradlePath, parser)
            val match = EXPLICIT_API_CALL_REGEX.find(codeOnly)
            if (match != null) {
                val line = codeOnly.substring(0, match.range.first).count { it == '\n' } + 1
                violations.add(
                    Violation(
                        rule = RuleId.UG_08,
                        path = rel,
                        line = line,
                        message = ":$mod must NOT declare explicitApi() (only :player-core-spi, :ext-source-spi, and :player-core-ui-kit may declare it).",
                    ),
                )
            }
        }

        // 2. Verify 3-module PSI public API snapshots under spec/api/
        for (mod in EXPLICIT_API_MODULES) {
            val moduleFiles = snapshot.mainKotlinFiles.filter { it.moduleName == mod }
            val generated = PublicApiSnapshotGenerator.generate(moduleFiles)
            val apiRel = "spec/api/$mod.api"
            val apiPath = snapshot.repoRoot.resolve(apiRel)
            if (!Files.isRegularFile(apiPath)) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_08,
                        path = apiRel,
                        line = 1,
                        message = "Missing public API snapshot '$apiRel' for :$mod. Run './gradlew -p tools/arch-guard updateApiSnapshots'.",
                    ),
                )
                continue
            }
            val existing = KotlinPsiParser.normalizeLineEndings(Files.readString(apiPath, StandardCharsets.UTF_8))
            if (existing != generated) {
                val diff = PublicApiSnapshotGenerator.summarizeDiff(expected = generated, actual = existing)
                violations.add(
                    Violation(
                        rule = RuleId.UG_08,
                        path = apiRel,
                        line = 1,
                        message = "Public API snapshot '$apiRel' is out of date for :$mod. Run './gradlew -p tools/arch-guard updateApiSnapshots'. $diff",
                    ),
                )
            }
        }

        return violations
    }

    fun updateApiSnapshots(snapshot: RepoSnapshot): List<String> {
        val written = ArrayList<String>()
        val apiDir: Path = snapshot.repoRoot.resolve("spec/api")
        Files.createDirectories(apiDir)
        for (mod in EXPLICIT_API_MODULES) {
            val moduleFiles = snapshot.mainKotlinFiles.filter { it.moduleName == mod }
            val generated = PublicApiSnapshotGenerator.generate(moduleFiles)
            val apiRel = "spec/api/$mod.api"
            val apiPath = snapshot.repoRoot.resolve(apiRel)
            Files.writeString(apiPath, generated, StandardCharsets.UTF_8)
            written.add(apiRel)
        }
        return written
    }

    private enum class SpiTypeKind {
        INTERFACE,
        ENUM,
        ANNOTATION,
        CLASS_OR_OBJECT,
    }

    private data class SpiPublicType(
        val binaryFqcn: String,
        val dotFqcn: String,
        val kind: SpiTypeKind,
        val isSealed: Boolean,
        val directSuperFqcns: Set<String>,
        val relativePath: String,
        val line: Int,
    )

    private fun extractPublicTypes(files: List<ParsedKotlinFile>): List<SpiPublicType> {
        val result = ArrayList<SpiPublicType>()
        for (file in files) {
            val pkg = file.ktFile.packageFqName.asString()
            val explicitImports = file.ktFile.importDirectives.mapNotNull { imp ->
                val path = imp.importPath?.pathStr ?: return@mapNotNull null
                if (path.endsWith(".*")) return@mapNotNull null
                val alias = imp.aliasName ?: path.substringAfterLast('.')
                alias to path
            }.toMap()
            val wildcardImports = file.ktFile.importDirectives.mapNotNull { imp ->
                val path = imp.importPath?.pathStr ?: return@mapNotNull null
                if (path.endsWith(".*")) path.removeSuffix(".*") else null
            }

            for (typeDecl in file.ktFile.collectDescendantsOfType<KtClassOrObject>()) {
                if (typeDecl is KtEnumEntry) continue
                if (typeDecl.parent is KtObjectLiteralExpression) continue
                if (typeDecl is KtObjectDeclaration && typeDecl.isCompanion()) continue
                if (!typeDecl.isEffectivelyPublic()) continue
                val simpleName = typeDecl.name ?: continue

                val enclosingNames = typeDecl.parents
                    .filterIsInstance<KtClassOrObject>()
                    .mapNotNull { it.name }
                    .toList()
                    .asReversed()
                val chain = enclosingNames + simpleName
                val binaryNested = chain.joinToString("$")
                val dotNested = chain.joinToString(".")
                val binaryFqcn = if (pkg.isEmpty()) binaryNested else "$pkg.$binaryNested"
                val dotFqcn = if (pkg.isEmpty()) dotNested else "$pkg.$dotNested"

                val directSupers = LinkedHashSet<String>()
                for (entry in typeDecl.superTypeListEntries) {
                    val ref = entry.typeReference ?: continue
                    val raw = normalizeWithoutComments(ref).substringBefore('<').removeSuffix("?").trim()
                    if (raw.isEmpty()) continue
                    resolveSuperCandidates(raw, pkg, enclosingNames, explicitImports, wildcardImports, directSupers)
                }

                val kind = when {
                    typeDecl is KtClass && typeDecl.isAnnotation() -> SpiTypeKind.ANNOTATION
                    typeDecl is KtClass && typeDecl.isInterface() -> SpiTypeKind.INTERFACE
                    typeDecl is KtClass && typeDecl.isEnum() -> SpiTypeKind.ENUM
                    else -> SpiTypeKind.CLASS_OR_OBJECT
                }

                result.add(
                    SpiPublicType(
                        binaryFqcn = binaryFqcn,
                        dotFqcn = dotFqcn,
                        kind = kind,
                        isSealed = typeDecl.hasModifier(KtTokens.SEALED_KEYWORD),
                        directSuperFqcns = directSupers,
                        relativePath = file.relativePath,
                        line = file.lineIndex.lineOfOffset(typeDecl.codeStartOffset()),
                    ),
                )
            }
        }
        return result
    }

    private fun resolveSuperCandidates(
        raw: String,
        pkg: String,
        enclosingNames: List<String>,
        explicitImports: Map<String, String>,
        wildcardImports: List<String>,
        out: MutableSet<String>,
    ) {
        if ('.' in raw) {
            val firstSeg = raw.substringBefore('.')
            val rest = raw.substringAfter('.')
            val importedBase = explicitImports[firstSeg]
            if (importedBase != null) {
                out.add("$importedBase$${rest.replace('.', '$')}")
                out.add("$importedBase.$rest")
            } else if (pkg.isNotEmpty() && firstSeg.firstOrNull()?.isUpperCase() == true) {
                out.add("$pkg.${raw.replace('.', '$')}")
                out.add("$pkg.$raw")
            } else {
                out.add(raw)
            }
            return
        }

        // Exact enclosing class match (common for nested sealed subclasses)
        if (raw in enclosingNames) {
            val idx = enclosingNames.indexOf(raw)
            val nested = enclosingNames.subList(0, idx + 1).joinToString("$")
            out.add(if (pkg.isEmpty()) nested else "$pkg.$nested")
        }

        explicitImports[raw]?.let { out.add(it) }
        out.add(if (pkg.isEmpty()) raw else "$pkg.$raw")
        for (wild in wildcardImports) {
            out.add("$wild.$raw")
        }
    }

    private fun computeTransitiveSupertypes(
        startFqcn: String,
        directMap: Map<String, Set<String>>,
    ): Set<String> {
        val visited = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        directMap[startFqcn].orEmpty().forEach {
            if (visited.add(it)) queue.add(it)
        }
        while (queue.isNotEmpty()) {
            val curr = queue.removeFirst()
            directMap[curr].orEmpty().forEach { next ->
                if (visited.add(next)) queue.add(next)
            }
        }
        return visited
    }

    private data class ProguardKeepRule(
        val typeKeyword: String,
        val classPattern: String,
        val superPattern: String?,
    ) {
        private val classRegex: Regex = proguardPatternToRegex(classPattern)
        private val superRegex: Regex? = superPattern?.let { proguardPatternToRegex(it) }

        fun matchesType(type: SpiPublicType, transitiveSupers: Set<String>): Boolean {
            val kindMatches = when (typeKeyword) {
                "interface" -> type.kind == SpiTypeKind.INTERFACE
                "enum" -> type.kind == SpiTypeKind.ENUM
                "@interface" -> type.kind == SpiTypeKind.ANNOTATION
                "class" -> true
                else -> false
            }
            if (!kindMatches) return false
            val classMatches = classRegex.matches(type.binaryFqcn) || classRegex.matches(type.dotFqcn)
            if (!classMatches) return false
            val sRegex = superRegex ?: return true
            return transitiveSupers.any { sRegex.matches(it) }
        }

        fun matchesSealedSubclasses(sealedFqcn: String): Boolean {
            if (typeKeyword != "class") return false
            val sRegex = superRegex
            if (sRegex != null && sRegex.matches(sealedFqcn)) {
                return true
            }
            if ('$' in classPattern && classRegex.matches("$sealedFqcn\$__Sub__")) {
                return true
            }
            return false
        }
    }

    private val KEEP_HEADER_REGEX = Regex(
        """-keep(?:,[A-Za-z0-9_,]+)?\s+[^-]*?((?<!\S)@interface\b|(?<!\S)(?:interface|class|enum)\b)\s+([^\s{;]+)(?:\s+(?:extends|implements)\s+([^\s{;]+))?""",
    )

    private fun parseProguardKeepRules(content: String): List<ProguardKeepRule> {
        // 1. Strip # comments
        val noComments = content.split('\n').joinToString("\n") { line ->
            val hashIdx = line.indexOf('#')
            if (hashIdx >= 0) line.substring(0, hashIdx) else line
        }

        // 2. Strip { ... } member specification blocks so rule headers stay flat
        val stripped = StringBuilder(noComments.length)
        var braceDepth = 0
        for (ch in noComments) {
            when (ch) {
                '{' -> {
                    if (braceDepth == 0) stripped.append(' ')
                    braceDepth++
                }
                '}' -> {
                    if (braceDepth > 0) braceDepth--
                }
                else -> {
                    if (braceDepth == 0) stripped.append(ch)
                }
            }
        }

        val flat = stripped.toString().replace(Regex("\\s+"), " ")
        val rules = ArrayList<ProguardKeepRule>()
        for (match in KEEP_HEADER_REGEX.findAll(flat)) {
            val typeKw = match.groupValues[1].trim()
            val classPat = match.groupValues[2].trim()
            val superPat = match.groupValues[3].trim().takeIf { it.isNotEmpty() }
            if (typeKw.isNotEmpty() && classPat.isNotEmpty()) {
                rules.add(
                    ProguardKeepRule(
                        typeKeyword = typeKw,
                        classPattern = classPat,
                        superPattern = superPat,
                    ),
                )
            }
        }
        return rules
    }

    private fun proguardPatternToRegex(pattern: String): Regex {
        // In ProGuard/R8, bare "*" as the entire class specification matches any class in any package.
        if (pattern == "*" || pattern == "**") {
            return Regex(".*")
        }
        val sb = StringBuilder("^")
        var i = 0
        while (i < pattern.length) {
            when {
                pattern.startsWith("**", i) -> {
                    sb.append(".*")
                    i += 2
                }
                pattern[i] == '*' -> {
                    sb.append("[^.]*")
                    i += 1
                }
                pattern[i] == '?' -> {
                    sb.append("[^.]")
                    i += 1
                }
                else -> {
                    sb.append(Regex.escape(pattern[i].toString()))
                    i += 1
                }
            }
        }
        sb.append('$')
        return Regex(sb.toString())
    }
}
