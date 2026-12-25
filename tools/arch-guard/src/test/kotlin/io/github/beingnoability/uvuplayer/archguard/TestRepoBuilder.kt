package io.github.beingnoability.uvuplayer.archguard

import io.github.beingnoability.uvuplayer.archguard.model.GuardReport
import io.github.beingnoability.uvuplayer.archguard.model.RuleId
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class TestRepoBuilder(val root: Path) {
    fun file(relativePath: String, content: String): TestRepoBuilder {
        val target = root.resolve(relativePath)
        Files.createDirectories(target.parent)
        Files.writeString(target, content, StandardCharsets.UTF_8)
        return this
    }

    fun dir(relativePath: String): TestRepoBuilder {
        Files.createDirectories(root.resolve(relativePath))
        return this
    }

    fun runRules(vararg rules: RuleId): GuardReport =
        ArchGuardEngine.run(
            ArchGuardOptions(
                repoRoot = root,
                enabledRules = rules.toSet(),
            ),
        )

    fun updateApi(): GuardReport =
        ArchGuardEngine.run(
            ArchGuardOptions(
                repoRoot = root,
                updateApi = true,
            ),
        )
}

inline fun <T> withTempRepo(block: (TestRepoBuilder) -> T): T {
    val root = Files.createTempDirectory("arch-guard-test-")
    return try {
        block(TestRepoBuilder(root))
    } finally {
        root.toFile().deleteRecursively()
    }
}
