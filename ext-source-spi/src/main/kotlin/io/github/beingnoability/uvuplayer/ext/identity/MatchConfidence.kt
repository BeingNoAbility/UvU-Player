package io.github.beingnoability.uvuplayer.ext.identity

/**
 * 跨弹幕与评论源统一的自动匹配置信度分级：
 * - [HIGH]：确信命中（如精确指纹、外部 ID、强匹配标题与高分差），宿主可自动拉取并广播只读线索；
 * - [LOW]：低置信/歧义命中，宿主必须按未命中静音处理（不拉取、不落盘、不广播总线、不写 `MANUAL_EMPTY`），
 *   仅透传候选供用户在面板/抽屉一键确认。
 */
public enum class MatchConfidence {
    HIGH,
    LOW,
}
