package io.github.beingnoability.uvuplayer.ui.player

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.beingnoability.uvuplayer.core.player.PlaybackEngine

/**
 * 引擎无关视频渲染 SurfaceView（Plane 0，唯一硬件视频层）：
 * - Media3 主核下直连 `MediaCodec -> SurfaceView -> HWC` 零拷贝 HDR10 / HLG / 杜比视界直出；
 * - 瘦身 MPV 兼容核下挂载 OpenGL / Vulkan 渲染窗口；
 * - 调用方在引擎切换时用 `key(activeEngineKind, engineGeneration)` 包裹本组件，确保每次切核拿到全新 SurfaceView，
 *   彻底避免旧 MediaCodec Producer 未完全解绑引起的 `EGL_BAD_ALLOC`。
 */
@Composable
fun PlayerVideoSurface(
    engine: PlaybackEngine?,
    modifier: Modifier = Modifier,
    onSurfaceViewChanged: (SurfaceView?) -> Unit = {},
    onSurfaceViewDestroyed: ((SurfaceView) -> Unit)? = null,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).also { sv ->
                sv.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        onSurfaceViewChanged(sv)
                        engine?.attachSurface(holder.surface)
                        holder.surfaceFrame.let { frame ->
                            if (frame.width() > 0 && frame.height() > 0) {
                                engine?.updateSurfaceSize(frame.width(), frame.height())
                            }
                        }
                    }

                    override fun surfaceChanged(
                        holder: SurfaceHolder,
                        format: Int,
                        width: Int,
                        height: Int,
                    ) {
                        engine?.updateSurfaceSize(width, height)
                    }

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        if (onSurfaceViewDestroyed != null) {
                            onSurfaceViewDestroyed(sv)
                        } else {
                            onSurfaceViewChanged(null)
                        }
                        engine?.detachSurface(holder.surface)
                    }
                })
            }
        },
        update = { surfaceView ->
            if (surfaceView.holder.surface.isValid) onSurfaceViewChanged(surfaceView)
        },
    )
}
