import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
}

abstract class VerifyLibmpvArtifactSha256Task : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val aarFile: RegularFileProperty

    @get:Input
    abstract val expectedSha256: Property<String>

    @get:OutputFile
    abstract val stampFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val file = aarFile.get().asFile
        require(file.isFile) { "Resolved libmpv AAR does not exist: ${file.absolutePath}" }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        val expected = expectedSha256.get().lowercase()
        if (actual != expected) {
            error("libmpv AAR SHA-256 mismatch!\n  file:     ${file.absolutePath}\n  expected: $expected\n  actual:   $actual")
        }
        val stamp = stampFile.get().asFile
        stamp.parentFile.mkdirs()
        stamp.writeText("$actual  ${file.name}\n")
    }
}

val libmpvAarVerification by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

android {
    namespace = "io.github.beingnoability.uvuplayer.core"
    // dev.jdtech.mpv:libmpv:1.1.0 AAR metadata 要求 minCompileSdk=37（minSdk=26）
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add("../tools/libdovi")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    api(project(":player-core-spi"))
    api(project(":player-core-ui-kit"))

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
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)

    implementation(libs.ktor.core)
    implementation(libs.ktor.okhttp)
    implementation(libs.ktor.logging)
    implementation(libs.re2j)
    implementation(libs.smbj)
    implementation(libs.slf4j.nop)

    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.common)
    implementation(libs.media3.extractor)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.libmpv)
    libmpvAarVerification(libs.libmpv)

    implementation(libs.sqldelight.android.driver)
    implementation(libs.sqldelight.coroutines)

    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kxml2)
    testImplementation(libs.sqldelight.sqlite.driver)

    androidTestImplementation(kotlin("test"))
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

sqldelight {
    databases {
        create("UvuPureDatabase") {
            packageName.set("io.github.beingnoability.uvuplayer.playback")
            schemaOutputDirectory.set(file("src/main/sqldelight/databases"))
            verifyMigrations.set(true)
        }
    }
}

val verifyLibmpvArtifactSha256 = tasks.register<VerifyLibmpvArtifactSha256Task>("verifyLibmpvArtifactSha256") {
    group = "verification"
    description = "Verifies exact SHA-256 of resolved Maven Central dev.jdtech.mpv:libmpv:1.1.0 AAR."
    aarFile.set(
        project.layout.file(
            libmpvAarVerification.elements.map { it.single().asFile },
        ),
    )
    expectedSha256.set("20fd972e70d8e73bf8900d911f3ae0eeae354606baeb0fe58caa1a6380e196aa")
    stampFile.set(layout.buildDirectory.file("verification/libmpv-1.1.0.sha256"))
}

tasks.register("printLibmpvAarPath") {
    group = "verification"
    description = "Prints the resolved path of the dev.jdtech.mpv:libmpv AAR for scripts/verify-libmpv-aar.sh."
    val aarProvider = libmpvAarVerification.elements.map { it.single().asFile.absolutePath }
    doLast {
        println(aarProvider.get())
    }
}

tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyLibmpvArtifactSha256)
}

// SQLDelight 2.3.2 生成代码会触发 extraWarnings 中的 REDUNDANT_VISIBILITY_MODIFIER 与 ASSIGNED_VALUE_IS_NEVER_READ；
// 仅对 :player-core 主源码编译任务精准屏蔽这两个生成诊断，其余全部警告与其余 8 模块保持 100% 严苛。
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>()
    .matching { !it.name.contains("Test") }
    .configureEach {
        compilerOptions {
            freeCompilerArgs.addAll(
                "-Xwarning-level=REDUNDANT_VISIBILITY_MODIFIER:disabled",
                "-Xwarning-level=ASSIGNED_VALUE_IS_NEVER_READ:disabled",
            )
        }
    }
