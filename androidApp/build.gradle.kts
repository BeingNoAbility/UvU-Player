// androidApp: Android / Android TV 壳工程, 生成 APK / AAB
// 依赖 :player-core；play flavor 独占干净主包名（Google Play 纯净版 AAB），full/pure flavor 使用 .github 后缀（GitHub Releases），debug 构建自动附加 .debug 后缀隔离调试。
//
// 注: AGP 9.0+ 内置 Kotlin 支持, 不再需要 org.jetbrains.kotlin.android 插件。
// 见 https://kotl.in/gradle/agp-built-in-kotlin

import com.android.build.api.variant.FilterConfiguration

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// 正式发布签名: 从 ~/.gradle/gradle.properties 读路径/密码(不入库)。
// 本地 R8 烟测如确需 debug 证书，必须显式传 -Puvu.allowDebugReleaseSigning=true。
val uvuStoreFile = findProperty("uvu.storeFile") as String? ?: ""
val uvuStorePass = findProperty("uvu.storePassword") as String? ?: ""
val uvuKeyAlias = findProperty("uvu.keyAlias") as String? ?: ""
val uvuKeyPass = findProperty("uvu.keyPassword") as String? ?: ""
val uvuAllowDebugReleaseSigning =
    (findProperty("uvu.allowDebugReleaseSigning") as String?)?.toBooleanStrictOrNull() == true
// Google Play AAB 模式开关：AGP 中 splits.abi 与 bundle 互斥；默认关闭以保持 GitHub 双 ABI 分包 APK 构建。
val uvuPlayBundle =
    (findProperty("uvu.playBundle") as String?)?.toBooleanStrictOrNull() == true
val releaseStoreFile = uvuStoreFile.takeIf { it.isNotBlank() }?.let { file(it) }
val releaseSigningConfigurationIssues = buildList {
    if (uvuStoreFile.isBlank()) add("uvu.storeFile")
    else if (releaseStoreFile?.isFile != true) add("uvu.storeFile(文件不存在)")
    if (uvuStorePass.isBlank()) add("uvu.storePassword")
    if (uvuKeyAlias.isBlank()) add("uvu.keyAlias")
    if (uvuKeyPass.isBlank()) add("uvu.keyPassword")
}
val hasFormalReleaseSigning = releaseSigningConfigurationIssues.isEmpty()

android {
    namespace = "io.github.beingnoability.uvuplayer.app"
    // dev.jdtech.mpv:libmpv:1.1.0 AAR metadata 要求 minCompileSdk=37（targetSdk=36，minSdk=26）
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "io.github.beingnoability.uvuplayer"
        minSdk = 26
        targetSdk = 36
        versionCode = 19
        versionName = "1.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        if (uvuPlayBundle) {
            // Google Play AAB 严格限定为已通过 16 KB 页对齐与 libdovi 配套校验的双 ARM ABI
            ndk {
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    androidResources {
        localeFilters += listOf("en", "zh")
    }

    lint {
        error += listOf("MissingTranslation", "StringFormatInvalid")
        abortOnError = true
    }

    if (!uvuPlayBundle) {
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk = false
            }
        }
    }

    bundle {
        abi {
            enableSplit = true
        }
        density {
            enableSplit = true
        }
        // 保留完整中/英资源（不足 20 KB），确保 Play AAB 安装后应用内语言切换生效
        language {
            enableSplit = false
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
            isDefault = true
            applicationIdSuffix = ".github"
            buildConfigField("boolean", "PURE_PLAYER", "false")
        }
        create("pure") {
            dimension = "distribution"
            applicationIdSuffix = ".github"
            versionNameSuffix = "-pure"
            buildConfigField("boolean", "PURE_PLAYER", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "PURE_PLAYER", "true")
        }
    }

    signingConfigs {
        create("release") {
            if (hasFormalReleaseSigning) {
                storeFile = releaseStoreFile
                storePassword = uvuStorePass
                keyAlias = uvuKeyAlias
                keyPassword = uvuKeyPass
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true    // R8: 缩减+优化+混淆, 减包体+略快启动(对播放功耗无影响, native 在 libmpv)
            isShrinkResources = true  // 配合 minify, 移除未引用资源
            signingConfig = when {
                hasFormalReleaseSigning -> signingConfigs.getByName("release")
                uvuAllowDebugReleaseSigning -> signingConfigs.getByName("debug")
                else -> null
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (uvuPlayBundle) {
                ndk {
                    debugSymbolLevel = "SYMBOL_TABLE"
                }
            }
        }
        getByName("debug") {
            isDebuggable = true
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

val abiVersionCodeOffsets = mapOf(
    "armeabi-v7a" to 1,
    "arm64-v8a" to 2,
)

if (!uvuPlayBundle) {
    androidComponents {
        onVariants { variant ->
            variant.outputs.forEach { output ->
                val abi = output.filters
                    .find { it.filterType == FilterConfiguration.FilterType.ABI }
                    ?.identifier
                val offset = abi?.let(abiVersionCodeOffsets::get) ?: 0
                val base = output.versionCode.orNull ?: 19
                output.versionCode.set(base * 10 + offset)
            }
        }
    }
}

val verifyPlayBundleMode by tasks.registering {
    group = "verification"
    description = "验证构建 Google Play AAB 时已显式传入 -Puvu.playBundle=true"
    doLast {
        if (!uvuPlayBundle) {
            throw GradleException(
                "构建 Google Play AAB 需显式传入 -Puvu.playBundle=true（关闭 splits.abi 并启用双 ARM AAB 与符号表配置）。",
            )
        }
    }
}

tasks.matching { it.name == "bundlePlayDebug" || it.name == "bundlePlayRelease" }.configureEach {
    dependsOn(verifyPlayBundleMode)
}

val verifyReleaseSigning by tasks.registering {
    group = "verification"
    description = "验证 Android release 使用完整正式签名，或显式启用本地 debug 签名烟测"
    doLast {
        if (!hasFormalReleaseSigning && !uvuAllowDebugReleaseSigning) {
            throw GradleException(
                "Android release 正式签名配置缺失或无效: ${releaseSigningConfigurationIssues.joinToString()}。" +
                    "完整配置四项属性，或仅为本地 R8 烟测显式传 " +
                    "-Puvu.allowDebugReleaseSigning=true。",
            )
        }
    }
}

// 挂在所有 release 编译/打包共用的前置任务上，避免缺签名时先白跑 R8，也覆盖 APK 与 AAB。
tasks.matching { it.name.startsWith("pre") && it.name.endsWith("ReleaseBuild") }.configureEach {
    dependsOn(verifyReleaseSigning)
}

tasks.register("lintDebug") {
    group = "verification"
    description = "Runs Android Lint on full, pure, and play debug variants."
    dependsOn("lintFullDebug", "lintPureDebug", "lintPlayDebug")
}

dependencies {
    implementation(project(":player-core"))
    "fullImplementation"(project(":ext-danmaku"))
    "fullImplementation"(project(":ext-comment"))
    "fullImplementation"(project(":source-dandanplay"))
    "fullImplementation"(project(":source-bangumi"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)
    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))

    androidTestImplementation(kotlin("test"))
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
