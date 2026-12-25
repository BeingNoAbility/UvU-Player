package io.github.beingnoability.uvuplayer.archguard.rules

import io.github.beingnoability.uvuplayer.archguard.model.LineIndex
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.KotlinPsiParser
import io.github.beingnoability.uvuplayer.archguard.psi.codeStartOffset
import io.github.beingnoability.uvuplayer.archguard.psi.isComposable
import io.github.beingnoability.uvuplayer.archguard.scan.RepoSnapshot
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import java.nio.charset.StandardCharsets
import java.nio.file.Files

object SizeAndStructureRules {
    private const val MAX_KT_FILE_LINES = 900
    private const val MAX_C_FILE_LINES = 800
    private const val MAX_COMPOSABLE_FUNCTION_LINES = 160
    private const val MAX_REGULAR_FUNCTION_LINES = 120
    private const val MAX_COMPOSABLE_PARAMS = 12
    private const val MAX_REGULAR_PARAMS = 8

    private val FORBIDDEN_FAKE_SPLIT_FILENAME =
        Regex(".*(Base|Part\\d+|Misc|Helpers|Impl\\d+|Utils\\d+)\\.kt$")
    private val STACKED_DECL_NAME =
        Regex(".*(Screen|ViewModel|PlayerEngine|EngineActor)$")

    fun checkUg01FileLoc(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            val lineCount = file.lineIndex.physicalLineCount
            if (lineCount > MAX_KT_FILE_LINES) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_01,
                        path = file.relativePath,
                        line = 1,
                        message = "Kotlin file has $lineCount physical lines (limit: <= $MAX_KT_FILE_LINES).",
                    ),
                )
            }
        }
        for (cFile in snapshot.cFilesInPlayerCoreCpp) {
            val raw = Files.readString(cFile.absolutePath, StandardCharsets.UTF_8)
            val lineCount = LineIndex(KotlinPsiParser.normalizeLineEndings(raw)).physicalLineCount
            if (lineCount > MAX_C_FILE_LINES) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_01,
                        path = cFile.relativePath,
                        line = 1,
                        message = "C source file has $lineCount physical lines (limit: <= $MAX_C_FILE_LINES).",
                    ),
                )
            }
        }
        return violations
    }

    fun checkUg02FunctionLoc(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            for (fn in file.ktFile.collectDescendantsOfType<KtNamedFunction>()) {
                val body = fn.bodyBlockExpression ?: continue
                val startOffset = fn.codeStartOffset()
                val endOffset = (body.textRange.endOffset - 1).coerceAtLeast(startOffset)
                val startLine = file.lineIndex.lineOfOffset(startOffset)
                val endLine = file.lineIndex.lineOfOffset(endOffset)
                val loc = endLine - startLine + 1
                val composable = fn.isComposable()
                val limit = if (composable) MAX_COMPOSABLE_FUNCTION_LINES else MAX_REGULAR_FUNCTION_LINES
                if (loc > limit) {
                    val fnName = fn.name ?: "<anonymous>"
                    val kind = if (composable) "@Composable function" else "Function"
                    violations.add(
                        Violation(
                            rule = RuleId.UG_02,
                            path = file.relativePath,
                            line = startLine,
                            message = "$kind '$fnName' spans $loc lines (limit: <= $limit).",
                        ),
                    )
                }
            }
        }
        return violations
    }

    fun checkUg03FunctionParams(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            for (fn in file.ktFile.collectDescendantsOfType<KtNamedFunction>()) {
                if (fn.hasModifier(KtTokens.OVERRIDE_KEYWORD)) continue
                if (fn.hasModifier(KtTokens.EXTERNAL_KEYWORD)) continue
                val fnName = fn.name ?: continue
                if (fnName == "copy") continue

                val paramCount = fn.valueParameters.size
                val composable = fn.isComposable()
                val limit = if (composable) MAX_COMPOSABLE_PARAMS else MAX_REGULAR_PARAMS
                if (paramCount > limit) {
                    val line = file.lineIndex.lineOfOffset(fn.codeStartOffset())
                    val kind = if (composable) "@Composable function" else "Function"
                    violations.add(
                        Violation(
                            rule = RuleId.UG_03,
                            path = file.relativePath,
                            line = line,
                            message = "$kind '$fnName' declares $paramCount parameters (limit: <= $limit).",
                        ),
                    )
                }
            }
        }
        return violations
    }

    fun checkUg04AntiFakeSplitAndStacking(snapshot: RepoSnapshot): List<Violation> {
        val violations = ArrayList<Violation>()
        for (file in snapshot.mainKotlinFiles) {
            if (FORBIDDEN_FAKE_SPLIT_FILENAME.matches(file.fileName)) {
                violations.add(
                    Violation(
                        rule = RuleId.UG_04,
                        path = file.relativePath,
                        line = 1,
                        message = "Filename '${file.fileName}' violates anti-fake-split naming rule.",
                    ),
                )
            }

            val stacked = ArrayList<Pair<String, Int>>()
            for (decl in file.ktFile.declarations) {
                if (decl !is KtClassOrObject && decl !is KtNamedFunction) continue
                if (decl.hasModifier(KtTokens.PRIVATE_KEYWORD)) continue
                val name = decl.name ?: continue
                if (STACKED_DECL_NAME.matches(name)) {
                    stacked.add(name to file.lineIndex.lineOfOffset(decl.codeStartOffset()))
                }
            }
            if (stacked.size > 1) {
                val names = stacked.joinToString(", ") { it.first }
                violations.add(
                    Violation(
                        rule = RuleId.UG_04,
                        path = file.relativePath,
                        line = stacked[1].second,
                        message = "File stacks ${stacked.size} top-level non-private Screen/ViewModel/PlayerEngine/EngineActor declarations ($names); limit is <= 1.",
                    ),
                )
            }
        }
        return violations
    }
}
