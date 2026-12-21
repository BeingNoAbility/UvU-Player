package io.github.beingnoability.uvuplayer.ui.player

internal fun videoScreenshotCommand(outputPath: String): Array<String> {
    require(outputPath.isNotBlank()) { "截图输出路径不能为空" }
    return arrayOf("screenshot-to-file", outputPath, "video")
}
