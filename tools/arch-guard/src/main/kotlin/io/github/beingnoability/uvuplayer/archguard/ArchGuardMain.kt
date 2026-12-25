package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val exitCode = executeCli(args, System.out, System.err)
    if (exitCode != 0) {
        exitProcess(exitCode)
    }
}

internal fun executeCli(
    args: Array<String>,
    stdout: PrintStream,
    stderr: PrintStream,
): Int {
    val options = parseCliArgs(args, stderr) ?: return 2
    val report = ArchGuardEngine.run(options)

    if (options.updateApi) {
        stdout.println("Updated ${report.updatedApiFiles.size} API snapshot(s) in ${report.elapsedMs} ms:")
        for (apiFile in report.updatedApiFiles) {
            stdout.println("  - $apiFile")
        }
        return 0
    }

    if (report.violations.isEmpty()) {
        stdout.println(
            "arch-guard PASSED: 0 violations across ${report.scannedKotlinFiles} Kotlin files " +
                "(${options.enabledRules.size} rules in ${report.elapsedMs} ms).",
        )
        return 0
    }

    for (violation in report.violations) {
        stderr.println(violation.format())
    }
    stderr.println(
        "arch-guard FAILED: ${report.violations.size} violation(s) across ${report.scannedKotlinFiles} Kotlin files " +
            "(${options.enabledRules.size} rules in ${report.elapsedMs} ms).",
    )
    return 1
}

internal fun parseCliArgs(args: Array<String>, stderr: PrintStream): ArchGuardOptions? {
    var repoRootRaw: String? = null
    var updateApi = false
    var rulesRaw: String? = null

    var i = 0
    while (i < args.size) {
        val arg = args[i]
        when {
            arg == "--repo-root" -> {
                if (i + 1 >= args.size) {
                    stderr.println("Missing value for --repo-root")
                    return null
                }
                repoRootRaw = args[++i]
            }
            arg.startsWith("--repo-root=") -> {
                repoRootRaw = arg.substringAfter('=')
            }
            arg == "--update-api" -> {
                updateApi = true
            }
            arg == "--rules" -> {
                if (i + 1 >= args.size) {
                    stderr.println("Missing value for --rules")
                    return null
                }
                rulesRaw = args[++i]
            }
            arg.startsWith("--rules=") -> {
                rulesRaw = arg.substringAfter('=')
            }
            arg == "-h" || arg == "--help" -> {
                stderr.println("Usage: arch-guard --repo-root <dir> [--update-api] [--rules UG-01,UG-02,...]")
                return null
            }
            else -> {
                stderr.println("Unknown CLI argument: $arg")
                return null
            }
        }
        i++
    }

    val repoRootPath = if (repoRootRaw.isNullOrBlank()) {
        Path.of(".").toAbsolutePath().normalize()
    } else {
        Path.of(repoRootRaw).toAbsolutePath().normalize()
    }
    if (!Files.isDirectory(repoRootPath)) {
        stderr.println("Repository root does not exist or is not a directory: $repoRootPath")
        return null
    }

    val enabledRules = if (rulesRaw == null) {
        RuleId.entries.toSet()
    } else {
        val parsed = LinkedHashSet<RuleId>()
        for (token in rulesRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val rule = RuleId.fromCode(token)
            if (rule == null) {
                stderr.println("Unknown rule code: '$token'")
                return null
            }
            parsed.add(rule)
        }
        if (parsed.isEmpty()) {
            stderr.println("--rules must specify at least one valid rule code (e.g. UG-01,UG-02)")
            return null
        }
        parsed
    }

    return ArchGuardOptions(
        repoRoot = repoRootPath,
        updateApi = updateApi,
        enabledRules = enabledRules,
    )
}
