# Keep ServiceLoader-discovered PlayerExtension implementation and its no-arg constructor for R8 release builds
-keep class io.github.beingnoability.uvuplayer.plugin.AnimePlayerExtension {
    public <init>();
}
