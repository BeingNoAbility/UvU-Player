# Pure-JVM ServiceLoader source factories and SPI models (packaged inside JAR META-INF/proguard so R8 always picks them up)
-keep interface io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceFactory
-keep class * implements io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceFactory {
    public <init>();
}

-keep interface io.github.beingnoability.uvuplayer.ext.comment.CommentSourceFactory
-keep class * implements io.github.beingnoability.uvuplayer.ext.comment.CommentSourceFactory {
    public <init>();
}

-keep class io.github.beingnoability.uvuplayer.ext.identity.** { *; }
-keep class io.github.beingnoability.uvuplayer.ext.runtime.** { *; }
-keep class io.github.beingnoability.uvuplayer.ext.settings.** { *; }
-keep class io.github.beingnoability.uvuplayer.ext.danmaku.** { *; }
-keep class io.github.beingnoability.uvuplayer.ext.comment.** { *; }
