package io.github.beingnoability.uvuplayer.archguard.psi

import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiFactory
import java.io.Closeable

/**
 * Offline pure-JVM Kotlin PSI parser backed by [KotlinCoreEnvironment.createForProduction].
 * Requires zero classpath resolution and disposes its IntelliJ [Disposable] cleanly on [close].
 */
@OptIn(K1Deprecation::class)
class KotlinPsiParser : Closeable {
    private val disposable: Disposable = Disposer.newDisposable("uvu-arch-guard")
    private val environment: KotlinCoreEnvironment
    private val psiFactory: KtPsiFactory

    init {
        val configuration = CompilerConfiguration().apply {
            put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
        }
        environment = KotlinCoreEnvironment.createForProduction(
            disposable,
            configuration,
            EnvironmentConfigFiles.JVM_CONFIG_FILES,
        )
        psiFactory = KtPsiFactory(environment.project, markGenerated = false)
    }

    fun parseFile(fileName: String, content: String): KtFile {
        val normalized = normalizeLineEndings(content)
        return psiFactory.createFile(fileName, normalized)
    }

    override fun close() {
        Disposer.dispose(disposable)
    }

    companion object {
        fun normalizeLineEndings(raw: String): String =
            if ('\r' in raw) raw.replace("\r\n", "\n").replace('\r', '\n') else raw
    }
}
