package io.github.beingnoability.uvuplayer.archguard.scan

import io.github.beingnoability.uvuplayer.archguard.model.LineIndex
import io.github.beingnoability.uvuplayer.archguard.model.ParsedKotlinFile
import io.github.beingnoability.uvuplayer.archguard.psi.KotlinPsiParser
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

data class SourceFileEntry(
    val relativePath: String,
    val absolutePath: Path,
    val moduleName: String?,
    val sourceSet: String?,
)

data class RepoSnapshot(
    val repoRoot: Path,
    val kotlinFiles: List<ParsedKotlinFile>,
    val cFilesInPlayerCoreCpp: List<SourceFileEntry>,
    val xmlFiles: List<SourceFileEntry>,
    val allSourceAndResRelativePaths: List<String>,
    val lintBaselinePaths: List<String>,
    val lintXmlPaths: List<String> = emptyList(),
    val gradleBuildFiles: List<SourceFileEntry> = emptyList(),
) {
    val mainKotlinFiles: List<ParsedKotlinFile> by lazy {
        kotlinFiles.filter { it.isMainSource }
    }

    val testKotlinFiles: List<ParsedKotlinFile> by lazy {
        kotlinFiles.filter { it.isTestSource }
    }

    val nonTestProductionKotlinFiles: List<ParsedKotlinFile> by lazy {
        kotlinFiles.filter { it.isNonTestProductionSource }
    }
}

object RepoScanner {
    private val SKIPPED_DIRS = setOf(
        ".git",
        ".gradle",
        ".idea",
        ".kotlin",
        "build",
        "node_modules",
        "out",
    )

    private val MODULE_SRC_REGEX = Regex("^([^/]+)/src/([^/]+)/(.+)$")

    fun scan(repoRoot: Path, parser: KotlinPsiParser): RepoSnapshot {
        val normalizedRoot = repoRoot.toAbsolutePath().normalize()
        val kotlinFiles = ArrayList<ParsedKotlinFile>()
        val cFiles = ArrayList<SourceFileEntry>()
        val xmlFiles = ArrayList<SourceFileEntry>()
        val allSourceAndResPaths = ArrayList<String>()
        val lintBaselines = ArrayList<String>()
        val lintXmls = ArrayList<String>()
        val gradleBuildFiles = ArrayList<SourceFileEntry>()

        Files.walkFileTree(
            normalizedRoot,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir == normalizedRoot) return FileVisitResult.CONTINUE
                    val dirName = dir.fileName?.toString().orEmpty()
                    if (dirName in SKIPPED_DIRS) return FileVisitResult.SKIP_SUBTREE
                    val rel = toPosixRelative(normalizedRoot, dir)
                    // Exclude tooling directories (including tools/arch-guard itself) from target repo scans.
                    if (rel == "tools" || rel.startsWith("tools/")) return FileVisitResult.SKIP_SUBTREE
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    val rel = toPosixRelative(normalizedRoot, file)
                    val fileName = file.fileName?.toString().orEmpty()

                    if (fileName == "lint-baseline.xml") {
                        lintBaselines.add(rel)
                    } else if (fileName == "lint.xml") {
                        lintXmls.add(rel)
                    } else if (fileName == "build.gradle.kts") {
                        val mod = rel.substringBefore('/', "").takeIf { it.isNotEmpty() && rel.contains('/') }
                        gradleBuildFiles.add(SourceFileEntry(rel, file, mod, null))
                    }

                    val match = MODULE_SRC_REGEX.matchEntire(rel)
                    val moduleName = match?.groupValues?.get(1)
                    val sourceSet = match?.groupValues?.get(2)
                    val underSourceSet = match?.groupValues?.get(3)

                    if (sourceSet == "main" || sourceSet == "test" || sourceSet == "androidTest" ||
                        (underSourceSet != null && (underSourceSet == "res" || underSourceSet.startsWith("res/"))) ||
                        rel.contains("/res/")
                    ) {
                        allSourceAndResPaths.add(rel)
                    }

                    when {
                        fileName.endsWith(".kt") && sourceSet != null -> {
                            val raw = Files.readString(file, StandardCharsets.UTF_8)
                            val normalized = KotlinPsiParser.normalizeLineEndings(raw)
                            val ktFile = parser.parseFile(fileName, normalized)
                            kotlinFiles.add(
                                ParsedKotlinFile(
                                    relativePath = rel,
                                    absolutePath = file,
                                    moduleName = moduleName,
                                    sourceSet = sourceSet,
                                    text = normalized,
                                    lineIndex = LineIndex(normalized),
                                    ktFile = ktFile,
                                ),
                            )
                        }

                        fileName.endsWith(".c") &&
                            rel.startsWith("player-core/src/main/cpp/") &&
                            !rel.startsWith("player-core/src/main/cpp/include/") &&
                            !rel.contains("/include/") -> {
                            cFiles.add(SourceFileEntry(rel, file, moduleName, sourceSet))
                        }

                        fileName.endsWith(".xml") && sourceSet != null -> {
                            xmlFiles.add(SourceFileEntry(rel, file, moduleName, sourceSet))
                        }
                    }

                    return FileVisitResult.CONTINUE
                }
            },
        )

        kotlinFiles.sortBy { it.relativePath }
        cFiles.sortBy { it.relativePath }
        xmlFiles.sortBy { it.relativePath }
        allSourceAndResPaths.sort()
        lintBaselines.sort()
        lintXmls.sort()
        gradleBuildFiles.sortBy { it.relativePath }

        return RepoSnapshot(
            repoRoot = normalizedRoot,
            kotlinFiles = kotlinFiles,
            cFilesInPlayerCoreCpp = cFiles,
            xmlFiles = xmlFiles,
            allSourceAndResRelativePaths = allSourceAndResPaths,
            lintBaselinePaths = lintBaselines,
            lintXmlPaths = lintXmls,
            gradleBuildFiles = gradleBuildFiles,
        )
    }

    fun toPosixRelative(root: Path, path: Path): String =
        root.relativize(path).toString().replace('\\', '/')
}
