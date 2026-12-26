import java.net.URI
import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(21)
}

val localProps: Properties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use(::load)
    }
}

fun readGatewayProp(gradleKey: String, envKey: String): String =
    providers.gradleProperty(gradleKey).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: localProps.getProperty(gradleKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: providers.environmentVariable(envKey).orNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: ""

fun sanitizeGatewayUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    if (trimmed.isEmpty() || '\n' in trimmed || '\r' in trimmed) return ""
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return ""
    if (!uri.rawUserInfo.isNullOrEmpty() || !uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) return ""
    val scheme = uri.scheme?.lowercase() ?: return ""
    val host = uri.host?.lowercase() ?: return ""
    val allowed = scheme == "https" ||
        (scheme == "http" && host in setOf("localhost", "127.0.0.1", "[::1]", "::1"))
    return if (allowed) trimmed else ""
}

fun escapeKotlinLiteral(value: String): String = value
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("$", "\\$")
    .replace("\r", "")
    .replace("\n", "")

val builtinDandanUrl: String = sanitizeGatewayUrl(
    readGatewayProp("uvu.gateway.dandanUrl", "UVU_GATEWAY_DANDAN_URL").ifBlank {
        val shared = sanitizeGatewayUrl(readGatewayProp("uvu.gateway.baseUrl", "UVU_GATEWAY_BASE_URL"))
        if (shared.isNotEmpty()) "$shared/dandan" else ""
    },
)
val builtinDandanKey: String = readGatewayProp("uvu.gateway.dandanApiKey", "UVU_GATEWAY_DANDAN_API_KEY")
    .ifBlank { readGatewayProp("uvu.gateway.apiKey", "UVU_GATEWAY_API_KEY") }
val builtinDandanConfigured: Boolean = builtinDandanUrl.isNotEmpty() && builtinDandanKey.isNotEmpty()

val generatedGatewayDir = layout.buildDirectory.dir("generated/sources/builtinGateway/kotlin")

val generateBuiltinGatewayConfig by tasks.registering {
    inputs.property("baseUrl", builtinDandanUrl)
    inputs.property("apiKey", builtinDandanKey)
    inputs.property("isConfigured", builtinDandanConfigured)
    outputs.dir(generatedGatewayDir)
    outputs.cacheIf { false }
    doLast {
        val outDir = generatedGatewayDir.get().asFile
            .resolve("io/github/beingnoability/uvuplayer/source/dandanplay")
        outDir.mkdirs()
        val urlEsc = escapeKotlinLiteral(if (builtinDandanConfigured) builtinDandanUrl else "")
        val keyEsc = escapeKotlinLiteral(if (builtinDandanConfigured) builtinDandanKey else "")
        outDir.resolve("BuiltinDandanGatewayConfig.kt").writeText(
            """
            package io.github.beingnoability.uvuplayer.source.dandanplay

            internal object BuiltinDandanGatewayConfig {
                val baseUrl: String = "$urlEsc"
                val apiKey: String = "$keyEsc"
                val isConfigured: Boolean = $builtinDandanConfigured
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
    }
}

sourceSets {
    main {
        kotlin.srcDir(generateBuiltinGatewayConfig.map { it.outputs.files.singleFile })
    }
}

dependencies {
    implementation(project(":ext-source-spi"))
    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(libs.ktor.core)

    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.ktor.okhttp)
}
