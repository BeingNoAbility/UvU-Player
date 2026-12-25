package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.analysis.SuspendIndex
import io.github.beingnoability.uvuplayer.archguard.model.GuardReport
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import io.github.beingnoability.uvuplayer.archguard.model.Violation
import io.github.beingnoability.uvuplayer.archguard.psi.KotlinPsiParser
import io.github.beingnoability.uvuplayer.archguard.rules.CoroutineAndSafetyRules
import io.github.beingnoability.uvuplayer.archguard.rules.LocalizationAndHygieneRules
import io.github.beingnoability.uvuplayer.archguard.rules.ModuleBoundaryRule
import io.github.beingnoability.uvuplayer.archguard.rules.SizeAndStructureRules
import io.github.beingnoability.uvuplayer.archguard.rules.SpiAndApiRules
import io.github.beingnoability.uvuplayer.archguard.rules.SuppressionAndSecurityRules
import io.github.beingnoability.uvuplayer.archguard.rules.TestHonestyRules
import io.github.beingnoability.uvuplayer.archguard.scan.RepoScanner
import java.nio.file.Path

data class ArchGuardOptions(
    val repoRoot: Path,
    val updateApi: Boolean = false,
    val enabledRules: Set<RuleId> = RuleId.entries.toSet(),
)

/**
 * Two-pass offline PSI architecture guardrail engine.
 * - Pass 1 indexes declared `suspend fun` simple names across `src/main`.
 * - Pass 2 executes selected rules (`UG-01`..`UG-20`) or updates `spec/api/` snapshots.
 */
object ArchGuardEngine {
    fun run(options: ArchGuardOptions): GuardReport {
        val startNanos = System.nanoTime()
        KotlinPsiParser().use { parser ->
            val snapshot = RepoScanner.scan(options.repoRoot, parser)

            if (options.updateApi) {
                val updated = SpiAndApiRules.updateApiSnapshots(snapshot)
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                return GuardReport(
                    violations = emptyList(),
                    updatedApiFiles = updated,
                    scannedKotlinFiles = snapshot.kotlinFiles.size,
                    elapsedMs = elapsedMs,
                )
            }

            // Pass 1: Build suspend function index across src/main
            val needsSuspendIndex = RuleId.UG_09 in options.enabledRules || RuleId.UG_10 in options.enabledRules
            val suspendIndex = if (needsSuspendIndex) {
                SuspendIndex.build(snapshot.mainKotlinFiles)
            } else {
                SuspendIndex(emptySet(), emptyMap(), emptyMap())
            }

            // Pass 2: Execute selected rules
            val violations = ArrayList<Violation>()
            val rules = options.enabledRules

            if (RuleId.UG_01 in rules) violations.addAll(SizeAndStructureRules.checkUg01FileLoc(snapshot))
            if (RuleId.UG_02 in rules) violations.addAll(SizeAndStructureRules.checkUg02FunctionLoc(snapshot))
            if (RuleId.UG_03 in rules) violations.addAll(SizeAndStructureRules.checkUg03FunctionParams(snapshot))
            if (RuleId.UG_04 in rules) violations.addAll(SizeAndStructureRules.checkUg04AntiFakeSplitAndStacking(snapshot))
            if (RuleId.UG_05 in rules) violations.addAll(ModuleBoundaryRule.checkUg05ModuleCoupling(snapshot, parser))
            if (RuleId.UG_06 in rules) violations.addAll(SpiAndApiRules.checkUg06SpiComposableZeroDefaultParams(snapshot))
            if (RuleId.UG_07 in rules) violations.addAll(SpiAndApiRules.checkUg07SpiConsumerRulesCoverage(snapshot))
            if (RuleId.UG_08 in rules) violations.addAll(SpiAndApiRules.checkUg08ExplicitApiAndSnapshots(snapshot, parser))
            if (RuleId.UG_09 in rules) violations.addAll(CoroutineAndSafetyRules.checkUg09RunCatchingSuspendSwallow(snapshot, suspendIndex))
            if (RuleId.UG_10 in rules) violations.addAll(CoroutineAndSafetyRules.checkUg10CatchCancellationRethrow(snapshot, suspendIndex))
            if (RuleId.UG_11 in rules) violations.addAll(CoroutineAndSafetyRules.checkUg11EmptyCatchBangBangForbiddenPrimitives(snapshot))
            if (RuleId.UG_12 in rules) violations.addAll(CoroutineAndSafetyRules.checkUg12RunBlockingRestriction(snapshot))
            if (RuleId.UG_13 in rules) violations.addAll(CoroutineAndSafetyRules.checkUg13Ipv6HostSplit(snapshot))
            if (RuleId.UG_14 in rules) violations.addAll(SuppressionAndSecurityRules.checkUg14SuppressAllowlistAndNoTestImports(snapshot))
            if (RuleId.UG_15 in rules) violations.addAll(SuppressionAndSecurityRules.checkUg15SecurityAndLintInvariants(snapshot, parser))
            if (RuleId.UG_16 in rules) violations.addAll(LocalizationAndHygieneRules.checkUg16L10nSymmetryPlaceholdersDeadKeys(snapshot))
            if (RuleId.UG_17 in rules) violations.addAll(LocalizationAndHygieneRules.checkUg17DualChannelCjkGuard(snapshot))
            if (RuleId.UG_18 in rules) violations.addAll(LocalizationAndHygieneRules.checkUg18ArchaeologyHygiene(snapshot))
            if (RuleId.UG_19 in rules) violations.addAll(TestHonestyRules.checkUg19NoEscapingConditionalAssertions(snapshot))
            if (RuleId.UG_20 in rules) violations.addAll(TestHonestyRules.checkUg20NoAssertionFreeTests(snapshot))

            violations.sort()
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            return GuardReport(
                violations = violations,
                updatedApiFiles = emptyList(),
                scannedKotlinFiles = snapshot.kotlinFiles.size,
                elapsedMs = elapsedMs,
            )
        }
    }
}
