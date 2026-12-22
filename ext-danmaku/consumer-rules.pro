# Keep ServiceLoader-discovered DanmakuPlayerExtension and all DanmakuSourceFactory implementations for R8 release builds
-keep class io.github.beingnoability.uvuplayer.ext.danmaku.android.DanmakuPlayerExtension {
    public <init>();
}
-keep class * implements io.github.beingnoability.uvuplayer.ext.danmaku.DanmakuSourceFactory {
    public <init>();
}
