# UvU-Player 宿主 ProGuard 规则
# :player-core 与 :plugin-anime 已通过各自 consumer-rules.pro 声明 libmpv JNI、SMBJ、
# kotlinx.serialization 及 PlayerExtension SPI 的 R8 保留规则。
# 此处仅保留宿主级属性保险。
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, Exceptions
