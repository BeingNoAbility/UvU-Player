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
        // 本地 maven 仓库: 预编译的 libmpv-android v1.0.0 AAR 布局在此
        // 见 tools/libmpv/maven/dev/jdtech/mpv/libmpv/1.0.0/
        maven { url = uri(rootDir.resolve("tools/libmpv/maven")) }
        google()
        mavenCentral()
    }
}

rootProject.name = "UvU-Player"

// 注: :androidApp 目录沿用 androidApp/（与 BUILD.md、build-libmpv.sh 及计划 2.1 一致）；
// 说明：计划文档 Phase 1.1 中记为 :app-android，为保持既有一方 Gradle 模块路径与既有签名/CI 配置零破坏，保留目录与模块名为 :androidApp。
// :composeApp 与 :desktopApp 已在 Phase 2.4 收尾后彻底剥离删除。
include(":plugin-anime-core")
include(":player-core")
include(":plugin-anime")
include(":androidApp")
