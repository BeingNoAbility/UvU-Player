plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "io.github.beingnoability.uvuplayer.plugin.anime"
    // 对齐 :player-core 传递依赖 dev.jdtech.mpv:libmpv:1.1.0 的 minCompileSdk=37 要求（无代码与 SPI 改动）
    compileSdk = 37

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }

    lint {
        error += listOf("MissingTranslation", "StringFormatInvalid")
        abortOnError = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    api(project(":plugin-anime-core"))
    implementation(project(":player-core-spi"))
    implementation(project(":player-core-ui-kit"))

    implementation(libs.kotlin.stdlib)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.lifecycle.runtime.compose)

    // 排除 coil3 传递拉入的 org.jetbrains.compose.*，统一消费本项目 Jetpack Compose BOM 产物
    implementation(libs.coil3) {
        exclude(group = "org.jetbrains.compose.foundation")
        exclude(group = "org.jetbrains.compose.ui")
        exclude(group = "org.jetbrains.compose.runtime")
        exclude(group = "org.jetbrains.compose.animation")
    }
    implementation(libs.coil3.gif) {
        exclude(group = "org.jetbrains.compose.foundation")
        exclude(group = "org.jetbrains.compose.ui")
        exclude(group = "org.jetbrains.compose.runtime")
        exclude(group = "org.jetbrains.compose.animation")
    }
    implementation(libs.ktor.core)

    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.ktor.okhttp)
}

tasks.withType<Test>().configureEach {
    outputs.file(layout.buildDirectory.file("spec-parity/canonical-settings-android.json"))
    outputs.file(layout.buildDirectory.file("spec-parity/canonical-spi-android.json"))
    outputs.file(layout.buildDirectory.file("spec-parity/canonical-anime-plugin-android.json"))
}
