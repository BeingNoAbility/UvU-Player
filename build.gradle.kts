// UvU-Player 根构建脚本
// 插件声明在子模块按需 apply, 这里只声明版本

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.dsl.Lint
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.sqldelight) apply false
}

fun Lint.configureStrictUvuLint() {
    warningsAsErrors = true
    abortOnError = true
    error += listOf("MissingTranslation", "StringFormatInvalid")
    disable += listOf(
        "GradleDependency",
        "AndroidGradlePluginVersion",
        "NewerVersionAvailable",
        "OldTargetApi",
        "PluralsCandidate",
        "ChromeOsAbiSupport",
    )
}

subprojects {
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions {
            allWarningsAsErrors.set(true)
            progressiveMode.set(true)
            extraWarnings.set(true)
        }
    }
    plugins.withId("com.android.application") {
        extensions.configure<ApplicationExtension> {
            lint.configureStrictUvuLint()
        }
    }
    plugins.withId("com.android.library") {
        extensions.configure<LibraryExtension> {
            lint.configureStrictUvuLint()
        }
    }
}
