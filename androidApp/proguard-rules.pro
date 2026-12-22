# UvU-Player 宿主 ProGuard 规则
# :player-core、:ext-source-spi、:ext-danmaku 与 :ext-comment 已通过各自 consumer-rules.pro /
# META-INF/proguard/*.pro 声明 libmpv JNI、SMBJ、kotlinx.serialization 及 SPI ServiceLoader 保留规则。
# 此处仅保留宿主级属性保险。
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, Exceptions
