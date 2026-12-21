# Keep PlayerExtension SPI interfaces and ServiceLoader implementations across R8 optimization
-keep interface io.github.beingnoability.uvuplayer.extension.PlayerExtension { *; }
-keep class * implements io.github.beingnoability.uvuplayer.extension.PlayerExtension {
    public <init>();
}
-keep interface io.github.beingnoability.uvuplayer.extension.ExtensionPlayerSession { *; }
-keep interface io.github.beingnoability.uvuplayer.extension.ExtensionSessionController { *; }
-keep interface io.github.beingnoability.uvuplayer.extension.ExtensionHttpClientProvider { *; }
-keep class io.github.beingnoability.uvuplayer.extension.PlayerExtensionHost { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExtensionHostServices { *; }
-keep class io.github.beingnoability.uvuplayer.extension.MediaPlaybackContext { *; }
-keep class io.github.beingnoability.uvuplayer.extension.PlaybackMetadataBag { *; }
-keep class io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExtensionControlAction { *; }
-keep enum io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon { *; }
-keep enum io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind { *; }

# Keep MediaSourceProvider SPI implementations across R8 optimization
-keep interface io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider { *; }
-keep class * implements io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistry { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.MediaSourceRegistryStore { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.PlayableMedia { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.AddSourceChoice { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.MediaPrefixHash { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate { *; }

# Keep zero-duplication C11 JNI bridges & Media3 FFmpeg audio renderer across R8 optimization
-keep class io.github.beingnoability.uvuplayer.core.nativebridge.UvuFfmpegAudioBridge { *; }
-keep class io.github.beingnoability.uvuplayer.core.nativebridge.UvuLibAssBridge { *; }
-keep class io.github.beingnoability.uvuplayer.core.nativebridge.UvuDoviBridge { *; }
-keep class io.github.beingnoability.uvuplayer.core.media3.UvuFfmpegAudioRenderer { *; }

# Android X509TrustManagerExtensions 通过反射查找 3 参 hostname-aware checkServerTrusted
-keepclassmembers class * extends javax.net.ssl.X509ExtendedTrustManager {
    public java.util.List checkServerTrusted(java.security.cert.X509Certificate[], java.lang.String, java.lang.String);
}

# libmpv-android: native 通过 JNI 按名引用类/方法/常量, 整包 keep。
# 覆盖 MPVLib + 嵌套 MpvFormat/MpvEvent/MpvLogLevel + EventObserver/LogObserver 接口。
-keep class dev.jdtech.mpv.** { *; }

# MPVLib.EventObserver / LogObserver 的实现类(native 回调入口), keep 防 JNI 方法名被混淆失效。
-keep class io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine$MpvEventBridge { *; }
-keep class io.github.beingnoability.uvuplayer.core.player.MpvPlayerEngine$MpvLogBridge { *; }

# Kotlin 元数据(枚举 name 等) + 注解 + 内部类/签名信息, 保险保留。
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, Exceptions

# === kotlinx.serialization(R8 保险) ===
-dontwarn kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
# 项目内 @Serializable 类: 保住生成的 $$serializer 与 Companion.serializer()。
-keep,includedescriptorclasses class io.github.beingnoability.uvuplayer.**$$serializer { *; }
-keepclassmembers class io.github.beingnoability.uvuplayer.** { *** Companion; }
-keepclasseswithmembers class io.github.beingnoability.uvuplayer.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# navigation-compose 类型安全路由显式保活（含 data object INSTANCE 与 @Serializable 字段）
-keep @kotlinx.serialization.Serializable class io.github.beingnoability.uvuplayer.ui.navigation.** { *; }
-keepclassmembers class io.github.beingnoability.uvuplayer.ui.navigation.** {
    public static final ** INSTANCE;
}

# === SMBJ(Android 可选依赖) ===
# 当前 SMB 登录使用 AuthenticationContext(NTLM)，不走桌面 JGSS/Kerberos；MBassador 也未启用 EL 过滤。
# 两组 API 均不在 Android SDK 中，仅忽略对应不可达可选路径的缺失类告警。
-dontwarn javax.el.**
-dontwarn org.ietf.jgss.**
