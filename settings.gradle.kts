// UvU-Player 项目设置

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "UvU-Player"

// 注: :androidApp 目录沿用 androidApp/（与 BUILD.md 及既有签名/CI 配置一致）；
// 说明：计划文档 Phase 1.1 中记为 :app-android，为保持既有一方 Gradle 模块路径与既有签名/CI 配置零破坏，保留目录与模块名为 :androidApp。
// :composeApp 与 :desktopApp 已在 Phase 2.4 收尾后彻底剥离删除。
include(":player-core-spi")
include(":player-core-ui-kit")
include(":ext-source-spi")
include(":ext-danmaku")
include(":ext-comment")
include(":source-dandanplay")
include(":source-bangumi")
include(":player-core")
include(":androidApp")
