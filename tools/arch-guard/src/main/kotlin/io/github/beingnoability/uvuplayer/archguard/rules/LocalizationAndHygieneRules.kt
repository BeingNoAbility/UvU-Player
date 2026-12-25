package io.github.beingnoability.uvuplayer.archguard.rules

import io.github.beingnoability.uvuplayer.archguard.model.LineIndex
import io.github.beingnoability.uvuplayer.archguard.model.ParsedKotlinFile
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.KotlinPsiParser
import io.github.beingnoability.uvuplayer.archguard.psi.calleeSimpleName
import io.github.beingnoability.uvuplayer.archguard.psi.isComposable
import io.github.beingnoability.uvuplayer.archguard.psi.staticStringLiteralOrNull
import io.github.beingnoability.uvuplayer.archguard.scan.RepoSnapshot
import io.github.beingnoability.uvuplayer.archguard.scan.SourceFileEntry
import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtEscapeStringTemplateEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtValueArgumentList
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.w3c.dom.Element
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

object LocalizationAndHygieneRules {
    private val STRINGS_XML_PATH_REGEX =
        Regex("^([^/]+)/src/([^/]+)/res/(values|values-zh)/(strings[^/]*)\\.xml$")
    private val PLACEHOLDER_OR_ESCAPED_PERCENT_REGEX =
        Regex("%%|%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[bBhHsScCdoxXeEfgGaAtT]")
    private val MILESTONE_KEY_PREFIX_REGEX = Regex("^(?:p\\d+|phase\\d+)_")
    private val XML_STRING_REF_REGEX = Regex("@string/([A-Za-z0-9_]+)")
    private val XML_COMMENT_REGEX = Regex("<!--[\\s\\S]*?-->")

    private val CJK_REGEX = Regex("[\\u4E00-\\u9FFF\\u3400-\\u4DBF]")
    private val UNICODE_ESCAPE_REGEX = Regex("\\\\u([0-9a-fA-F]{4})")
    private val CJK_LEXICON_FILENAME_REGEX = Regex(".*CjkLexicon\\.kt$")
    private val FORBIDDEN_CJK_LEXICON_IMPORT_PREFIXES = listOf(
        "android.app",
        "android.content",
        "android.view",
        "android.widget",
        "androidx.compose",
    )

    private val ARCHAEOLOGY_PATH_REGEX = Regex("(?i)(?:^|[/._-])phase\\d")
    private val ARCHAEOLOGY_STRINGS_XML_REGEX = Regex("(?i)(?:^|/)strings_phase\\d+\\.xml$")
    private val ARCHAEOLOGY_COMMENT_REGEX =
        Regex("\\b(Phase\\s*[0-9A-Za-z]+|CR-\\d{2,}|v0\\.\\d+(?:\\.\\d+)?|E?-?P[1-5]-\\d+[A-Za-z]?)\\b")

    private data class StringResourceDef(
        val key: String,
        val value: String,
        val translatable: Boolean,
        val formatted: Boolean,
        val relativePath: String,
        val line: Int,
    )

    private data class ModuleSourceSetKey(
        val module: String,
        val sourceSet: String,
    ) : Comparable<ModuleSourceSetKey> {
        override fun compareTo(other: ModuleSourceSetKey): Int =
            compareValuesBy(this, other, { it.module }, { it.sourceSet })
    }

    fun checkUg16L10nSymmetryPlaceholdersDeadKeys(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()

        val enByGroup = sortedMapOf<ModuleSourceSetKey, MutableMap<String, StringResourceDef>>()
        val zhByGroup = sortedMapOf<ModuleSourceSetKey, MutableMap<String, StringResourceDef>>()
        val allDefinedKeys = LinkedHashMap<String, MutableList<StringResourceDef>>()

        val nonTestXmlFiles = snapshot.xmlFiles.filter { entry ->
            entry.sourceSet != null && entry.sourceSet != "test" && entry.sourceSet != "androidTest"
        }

        for (xmlEntry in nonTestXmlFiles) {
            val match = STRINGS_XML_PATH_REGEX.matchEntire(xmlEntry.relativePath) ?: continue
            val module = match.groupValues[1]
            val sourceSet = match.groupValues[2]
            val valuesDir = match.groupValues[3]
            val groupKey = ModuleSourceSetKey(module, sourceSet)

            val defs = parseStringsXml(xmlEntry, violations)
            val targetMap = if (valuesDir == "values") {
                enByGroup.getOrPut(groupKey) { LinkedHashMap() }
            } else {
                zhByGroup.getOrPut(groupKey) { LinkedHashMap() }
            }
            for (def in defs) {
                targetMap[def.key] = def
                allDefinedKeys.getOrPut(def.key) { ArrayList() }.add(def)

                if (MILESTONE_KEY_PREFIX_REGEX.containsMatchIn(def.key)) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_16,
                            path = def.relativePath,
                            line = def.line,
                            message = "String key '${def.key}' must not use milestone prefix (p<N>_ / phase<N>_).",
                        ),
                    )
                }
            }
        }

        val allGroups = (enByGroup.keys + zhByGroup.keys).toSortedSet()
        for (group in allGroups) {
            val enMap = enByGroup[group].orEmpty()
            val zhMap = zhByGroup[group].orEmpty()

            val enTranslatable = enMap.filterValues { it.translatable }
            val enNonTranslatable = enMap.filterValues { !it.translatable }

            for ((key, zhDef) in zhMap) {
                if (!zhDef.translatable) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_16,
                            path = zhDef.relativePath,
                            line = zhDef.line,
                            message = "translatable=\"false\" string '$key' must not appear in values-zh.",
                        ),
                    )
                } else if (key in enNonTranslatable) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_16,
                            path = zhDef.relativePath,
                            line = zhDef.line,
                            message = "Key '$key' is marked translatable=\"false\" in default values/ and must not appear in values-zh.",
                        ),
                    )
                } else if (key !in enTranslatable) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_16,
                            path = zhDef.relativePath,
                            line = zhDef.line,
                            message = "Chinese string key '$key' in (${group.module}, ${group.sourceSet}) has no matching default EN key.",
                        ),
                    )
                }
            }

            for ((key, enDef) in enTranslatable) {
                val zhDef = zhMap[key]
                if (zhDef == null) {
                    violations.add(
                        Violation(
                            rule = RuleId.UG_16,
                            path = enDef.relativePath,
                            line = enDef.line,
                            message = "Default string key '$key' in (${group.module}, ${group.sourceSet}) is missing Chinese translation in values-zh.",
                        ),
                    )
                    continue
                }

                if (enDef.formatted || zhDef.formatted) {
                    val enPlaceholders = extractPlaceholderMultiset(enDef.value)
                    val zhPlaceholders = extractPlaceholderMultiset(zhDef.value)
                    if (enPlaceholders != zhPlaceholders) {
                        violations.add(
                            Violation(
                                rule = RuleId.UG_16,
                                path = zhDef.relativePath,
                                line = zhDef.line,
                                message = "Format placeholders for '$key' differ between EN $enPlaceholders and ZH $zhPlaceholders.",
                            ),
                        )
                    }
                }
            }
        }

        // Global reference union across all non-test .kt and XML files
        if (allDefinedKeys.isNotEmpty()) {
            val referencedKeys = collectGlobalStringReferences(snapshot, nonTestXmlFiles)
            for ((key, defs) in allDefinedKeys) {
                if (key !in referencedKeys) {
                    val primaryDef = defs.first()
                    violations.add(
                        Violation(
                            rule = RuleId.UG_16,
                            path = primaryDef.relativePath,
                            line = primaryDef.line,
                            message = "Dead string resource key '$key' is never referenced in any non-test Kotlin or XML file.",
                        ),
                    )
                }
            }
        }

        return violations
    }

    fun checkUg17DualChannelCjkGuard(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()

        for (file in snapshot.nonTestProductionKotlinFiles) {
            val isCjkLexicon = CJK_LEXICON_FILENAME_REGEX.matches(file.fileName)
            if (isCjkLexicon) {
                checkCjkLexiconInvariants(file, violations)
                continue
            }

            for (template in file.ktFile.collectDescendantsOfType<KtStringTemplateExpression>()) {
                if (!containsDirectCjkLiteral(template)) continue
                if (isAllowedCjkContext(template)) continue
                violations.add(
                    Violation(
                        rule = RuleId.UG_17,
                        path = file.relativePath,
                        line = file.lineIndex.lineOfOffset(template.textRange.startOffset),
                        message = "Hardcoded CJK string literal in production source is allowed only in LocalizedText(en, zh), Regex(...)/.toRegex(), or *CjkLexicon.kt.",
                    ),
                )
            }

            for (constExpr in file.ktFile.collectDescendantsOfType<KtConstantExpression>()) {
                if (constExpr.node.elementType != KtNodeTypes.CHARACTER_CONSTANT) continue
                if (!containsCjkCharLiteral(constExpr.text)) continue
                if (isAllowedCjkContext(constExpr)) continue
                violations.add(
                    Violation(
                        rule = RuleId.UG_17,
                        path = file.relativePath,
                        line = file.lineIndex.lineOfOffset(constExpr.textRange.startOffset),
                        message = "Hardcoded CJK char literal in production source is allowed only in LocalizedText(en, zh), Regex(...)/.toRegex(), or *CjkLexicon.kt.",
                    ),
                )
            }
        }

        return violations
    }

    fun checkUg18ArchaeologyHygiene(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()

        // 1. Filenames & paths across src/main, src/test, res/
        for (relPath in snapshot.allSourceAndResRelativePaths) {
            if (ARCHAEOLOGY_PATH_REGEX.containsMatchIn(relPath) ||
                ARCHAEOLOGY_STRINGS_XML_REGEX.containsMatchIn(relPath)
            ) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_18,
                        path = relPath,
                        line = 1,
                        message = "Path '$relPath' contains forbidden milestone/phase archaeology marker.",
                    ),
                )
            }
        }

        // 2. Comments across src/main/**/*.kt and src/test/**/*.kt
        val targetFiles = snapshot.mainKotlinFiles + snapshot.testKotlinFiles
        for (file in targetFiles) {
            for (comment in file.ktFile.collectDescendantsOfType<PsiComment>()) {
                val commentText = comment.text
                for (match in ARCHAEOLOGY_COMMENT_REGEX.findAll(commentText)) {
                    val absOffset = comment.textRange.startOffset + match.range.first
                    violations.add(
                        Violation(
                            rule = RuleId.UG_18,
                            path = file.relativePath,
                            line = file.lineIndex.lineOfOffset(absOffset),
                            message = "Comment contains forbidden archaeology tag '${match.value}'.",
                        ),
                    )
                }
            }
        }

        return violations
    }

    private fun parseStringsXml(
        entry: SourceFileEntry,
        violations: MutableList<Violation>,
    ): List<StringResourceDef> {
        val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(entry.absolutePath, StandardCharsets.UTF_8))
        val lineIndex = LineIndex(raw)
        val doc = try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            factory.newDocumentBuilder().parse(InputSource(StringReader(raw)))
        } catch (ex: Exception) {
            violations.add(
                Violation(
                    rule = RuleId.UG_16,
                    path = entry.relativePath,
                    line = 1,
                    message = "Failed to parse strings XML: ${ex.message}",
                ),
            )
            return emptyList()
        }

        val nodes = doc.getElementsByTagName("string")
        val defs = ArrayList<StringResourceDef>(nodes.length)
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as? Element ?: continue
            val name = elem.getAttribute("name").trim()
            if (name.isEmpty()) continue
            val translatable = elem.getAttribute("translatable").trim().lowercase() != "false"
            val formatted = elem.getAttribute("formatted").trim().lowercase() != "false"
            val value = elem.textContent.orEmpty()
            val line = findXmlStringKeyLine(raw, lineIndex, name)
            defs.add(
                StringResourceDef(
                    key = name,
                    value = value,
                    translatable = translatable,
                    formatted = formatted,
                    relativePath = entry.relativePath,
                    line = line,
                ),
            )
        }
        return defs
    }

    private fun findXmlStringKeyLine(raw: String, lineIndex: LineIndex, key: String): Int {
        val pat = Regex("""<string\b[^>]*\bname\s*=\s*"${Regex.escape(key)}"""")
        val match = pat.find(raw) ?: return 1
        return lineIndex.lineOfOffset(match.range.first)
    }

    internal fun extractPlaceholderMultiset(text: String): Map<String, Int> {
        val counts = sortedMapOf<String, Int>()
        for (match in PLACEHOLDER_OR_ESCAPED_PERCENT_REGEX.findAll(text)) {
            if (match.value == "%%") continue
            counts[match.value] = (counts[match.value] ?: 0) + 1
        }
        return counts
    }

    private fun collectGlobalStringReferences(
        snapshot: RepoSnapshot,
        nonTestXmlFiles: List<SourceFileEntry>,
    ): Set<String> {
        val refs = HashSet<String>()

        // 1. Kotlin PSI R.string.<name> references across all non-test production Kotlin files
        for (file in snapshot.nonTestProductionKotlinFiles) {
            val rAliases = HashSet<String>()
            rAliases.add("R")
            for (imp in file.ktFile.importDirectives) {
                val path = imp.importPath?.pathStr ?: continue
                if (path == "R" || path.endsWith(".R")) {
                    rAliases.add(imp.aliasName ?: "R")
                } else {
                    val marker = ".R.string."
                    val idx = path.indexOf(marker)
                    if (idx >= 0) {
                        val keyName = path.substring(idx + marker.length)
                        if (keyName.isNotEmpty() && keyName != "*") {
                            refs.add(keyName)
                        }
                    }
                }
            }

            for (dot in file.ktFile.collectDescendantsOfType<KtDotQualifiedExpression>()) {
                val keyName = (dot.selectorExpression as? KtNameReferenceExpression)?.getReferencedName() ?: continue
                val recv = dot.receiverExpression as? KtDotQualifiedExpression ?: continue
                val recvSel = (recv.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()
                if (recvSel != "string") continue
                val rExpr = recv.receiverExpression
                val rName = when (rExpr) {
                    is KtNameReferenceExpression -> rExpr.getReferencedName()
                    is KtDotQualifiedExpression -> (rExpr.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()
                    else -> null
                }
                if (rName != null && rName in rAliases) {
                    refs.add(keyName)
                }
            }
        }

        // 2. XML @string/<name> references across all non-test XML files (ignoring XML comments)
        for (xmlEntry in nonTestXmlFiles) {
            val raw = KotlinPsiParser.normalizeLineEndings(Files.readString(xmlEntry.absolutePath, StandardCharsets.UTF_8))
            val noComments = XML_COMMENT_REGEX.replace(raw, " ")
            for (match in XML_STRING_REF_REGEX.findAll(noComments)) {
                refs.add(match.groupValues[1])
            }
        }

        return refs
    }

    private fun checkCjkLexiconInvariants(file: ParsedKotlinFile, violations: MutableList<Violation>) {
        for (entry in file.ktFile.collectDescendantsOfType<org.jetbrains.kotlin.psi.KtAnnotationEntry>()) {
            if (entry.shortName?.asString() == "Composable") {
                violations.add(
                    Violation(
                        rule = RuleId.UG_17,
                        path = file.relativePath,
                        line = file.lineIndex.lineOfOffset(entry.textRange.startOffset),
                        message = "*CjkLexicon.kt must not contain @Composable declarations.",
                    ),
                )
            }
        }
        for (imp in file.ktFile.importDirectives) {
            val path = imp.importPath?.pathStr ?: continue
            if (FORBIDDEN_CJK_LEXICON_IMPORT_PREFIXES.any { path == it || path.startsWith("$it.") }) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_17,
                        path = file.relativePath,
                        line = file.lineIndex.lineOfOffset(imp.textRange.startOffset),
                        message = "*CjkLexicon.kt must not import Android/Compose UI package '$path'.",
                    ),
                )
            }
        }
        for (throwExpr in file.ktFile.collectDescendantsOfType<KtThrowExpression>()) {
            violations.add(
                Violation(
                    rule = RuleId.UG_17,
                    path = file.relativePath,
                    line = file.lineIndex.lineOfOffset(throwExpr.textRange.startOffset),
                    message = "*CjkLexicon.kt must not contain throw expressions.",
                ),
            )
        }
    }

    private fun containsDirectCjkLiteral(template: KtStringTemplateExpression): Boolean {
        for (entry in template.entries) {
            val text = when (entry) {
                is KtLiteralStringTemplateEntry -> entry.text
                is KtEscapeStringTemplateEntry -> entry.unescapedValue
                else -> continue
            }
            if (CJK_REGEX.containsMatchIn(text)) return true
        }
        return false
    }

    private fun containsCjkCharLiteral(rawText: String): Boolean {
        if (CJK_REGEX.containsMatchIn(rawText)) return true
        for (m in UNICODE_ESCAPE_REGEX.findAll(rawText)) {
            val codePoint = m.groupValues[1].toIntOrNull(16) ?: continue
            if (CJK_REGEX.containsMatchIn(codePoint.toChar().toString())) return true
        }
        return false
    }

    private fun isAllowedCjkContext(literal: PsiElement): Boolean =
        isInsideValidLocalizedTextCall(literal) || isInsideRegexConstruction(literal)

    private fun isInsideValidLocalizedTextCall(literal: PsiElement): Boolean {
        for (parent in literal.parents) {
            if (parent is KtCallExpression && parent.calleeSimpleName() == "LocalizedText") {
                return hasNonBlankEnAndZhArgs(parent)
            }
        }
        return false
    }

    private fun hasNonBlankEnAndZhArgs(call: KtCallExpression): Boolean {
        val args = call.valueArguments
        if (args.size < 2) return false

        var enExpr: KtExpression? = null
        var zhExpr: KtExpression? = null
        var positionalIdx = 0

        for (arg in args) {
            val expr = arg.getArgumentExpression() ?: continue
            val argName = arg.getArgumentName()?.asName?.asString()
            when (argName) {
                "en" -> enExpr = expr
                "zh" -> zhExpr = expr
                null -> {
                    when (positionalIdx) {
                        0 -> if (enExpr == null) enExpr = expr
                        1 -> if (zhExpr == null) zhExpr = expr
                    }
                    positionalIdx++
                }
            }
        }

        if (enExpr == null || zhExpr == null) return false
        val enLiteral = enExpr.staticStringLiteralOrNull()
        if (enLiteral != null && enLiteral.isBlank()) return false
        val zhLiteral = zhExpr.staticStringLiteralOrNull()
        if (zhLiteral != null && zhLiteral.isBlank()) return false
        return true
    }

    private fun isInsideRegexConstruction(literal: PsiElement): Boolean {
        var current: PsiElement = literal
        while (true) {
            val parent = current.parent ?: return false
            when (parent) {
                is KtParenthesizedExpression -> current = parent
                is KtBinaryExpression -> {
                    if (parent.operationToken == KtTokens.PLUS) {
                        current = parent
                    } else {
                        return false
                    }
                }
                is KtQualifiedExpression -> {
                    val sel = parent.selectorExpression as? KtCallExpression
                    if (parent.receiverExpression == current && sel?.calleeSimpleName() == "toRegex") {
                        return true
                    }
                    return false
                }
                is KtValueArgument -> {
                    val argList = parent.parent as? KtValueArgumentList ?: return false
                    val call = argList.parent as? KtCallExpression ?: return false
                    return call.calleeSimpleName() == "Regex"
                }
                else -> return false
            }
        }
    }
}
