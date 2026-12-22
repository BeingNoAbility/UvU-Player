# Keep ServiceLoader-discovered CommentPlayerExtension and all CommentSourceFactory implementations for R8 release builds
-keep class io.github.beingnoability.uvuplayer.ext.comment.android.CommentPlayerExtension {
    public <init>();
}
-keep class * implements io.github.beingnoability.uvuplayer.ext.comment.CommentSourceFactory {
    public <init>();
}
