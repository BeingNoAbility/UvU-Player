import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        allWarningsAsErrors.set(true)
        progressiveMode.set(true)
        extraWarnings.set(true)
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")

    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit"))
}

val repoRootPath: String = rootProject.projectDir.resolve("../..").canonicalPath

val verifyRepo = tasks.register<JavaExec>("verifyRepo") {
    group = "verification"
    description = "Runs all 20 PSI AST architecture guardrail rules (UG-01..UG-20) against the repository."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("io.github.beingnoability.uvuplayer.archguard.ArchGuardMainKt")
    val rulesProp = providers.gradleProperty("archGuard.rules").orNull
    if (!rulesProp.isNullOrBlank()) {
        args("--repo-root", repoRootPath, "--rules", rulesProp)
    } else {
        args("--repo-root", repoRootPath)
    }
}

val updateApiSnapshots = tasks.register<JavaExec>("updateApiSnapshots") {
    group = "verification"
    description = "Regenerates deterministic PSI public API snapshots under spec/api/ for the 3 explicitApi modules."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("io.github.beingnoability.uvuplayer.archguard.ArchGuardMainKt")
    args("--repo-root", repoRootPath, "--update-api")
}

tasks.named("check") {
    dependsOn(tasks.named("test"), verifyRepo)
}
