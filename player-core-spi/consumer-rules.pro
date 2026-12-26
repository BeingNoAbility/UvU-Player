# Keep PlayerExtension SPI v1 interfaces, ServiceLoader implementations & DTOs across R8 optimization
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
-keep class io.github.beingnoability.uvuplayer.extension.ExternalIdKeys { *; }
-keep class io.github.beingnoability.uvuplayer.extension.PlaybackStatusSnapshot { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExtensionMediaInfo { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExtensionSubtitleText { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExtensionControlAction { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExtensionCacheBucket { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExtensionBackupData { *; }
-keep interface io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon { *; }
-keep class * implements io.github.beingnoability.uvuplayer.extension.ExtensionActionIcon { *; }
-keep enum io.github.beingnoability.uvuplayer.extension.ExtensionActionPlacement { *; }
-keep enum io.github.beingnoability.uvuplayer.extension.ExtensionPortraitCompanionHint { *; }
-keep enum io.github.beingnoability.uvuplayer.extension.ExtensionSourceKind { *; }
-keep enum io.github.beingnoability.uvuplayer.extension.MediaMetadataPriorityTier { *; }
-keep class io.github.beingnoability.uvuplayer.extension.SidecarFile { *; }
-keep class io.github.beingnoability.uvuplayer.extension.MediaWindowReadResult { *; }
-keep class io.github.beingnoability.uvuplayer.extension.MediaFingerprintResult { *; }
-keep interface io.github.beingnoability.uvuplayer.extension.MediaWindowStreamer { *; }
-keep interface io.github.beingnoability.uvuplayer.extension.SessionSignalBus { *; }
-keep class io.github.beingnoability.uvuplayer.extension.DefaultSessionSignalBus { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ValidatedPluginProxy { *; }
-keep class io.github.beingnoability.uvuplayer.extension.ExternalMediaAttachment { *; }

# Keep MediaSourceProvider SPI v1 interfaces, ServiceLoader implementations & DTOs across R8 optimization
-keep interface io.github.beingnoability.uvuplayer.core.media.MediaSource { *; }
-keep interface io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider { *; }
-keep class * implements io.github.beingnoability.uvuplayer.core.media.MediaSourceProvider {
    public <init>();
}
-keep interface io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult { *; }
-keep class * implements io.github.beingnoability.uvuplayer.core.media.ConnectionTestResult { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.MediaEntry { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.MediaKeys { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.PlayableMedia { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.PlaybackQueue { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.PlaybackPrepareRequest { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.PreparedPlaybackTarget { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.MediaSourceEntryItem { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.AddSourceChoice { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.SiblingMediaContext { *; }
-keep class io.github.beingnoability.uvuplayer.core.media.SiblingSubtitleCandidate { *; }
-keep enum io.github.beingnoability.uvuplayer.core.media.MediaSourceKind { *; }
-keep interface io.github.beingnoability.uvuplayer.core.io.MediaByteSource { *; }
-keep interface io.github.beingnoability.uvuplayer.core.io.PlaybackByteSession { *; }
-keep interface io.github.beingnoability.uvuplayer.core.io.PlaybackByteSessionFactory { *; }
-keep class io.github.beingnoability.uvuplayer.core.io.OrderedChapterSibling { *; }
-keep enum io.github.beingnoability.uvuplayer.core.player.HttpRedirectPolicy { *; }
-keep enum io.github.beingnoability.uvuplayer.core.platform.AppLanguage { *; }
-keep class io.github.beingnoability.uvuplayer.core.platform.AppLocaleStore { *; }
-keep interface io.github.beingnoability.uvuplayer.core.platform.StorageBatchValue { *; }
-keep class * implements io.github.beingnoability.uvuplayer.core.platform.StorageBatchValue { *; }
-keep class io.github.beingnoability.uvuplayer.core.platform.StorageBatch { *; }
-keep class io.github.beingnoability.uvuplayer.core.platform.StorageSnapshot { *; }
-keep interface io.github.beingnoability.uvuplayer.core.platform.Storage { *; }
-keep class io.github.beingnoability.uvuplayer.core.platform.NamespacedStorage { *; }
-keep class io.github.beingnoability.uvuplayer.core.security.CredentialProtectionException { *; }
-keep interface io.github.beingnoability.uvuplayer.core.security.CredentialCipher { *; }
-keep interface io.github.beingnoability.uvuplayer.core.security.SecretStorage { *; }
-keep class io.github.beingnoability.uvuplayer.core.security.NamespacedSecretStorage { *; }
