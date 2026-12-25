package io.github.beingnoability.uvuplayer.ui.player

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.view.TextureView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * API 29+ 64 位设备专用 GLES2 `ALPHA_8` 纹理图集 `TextureView`（零软件混合 CPU 开销）；
 * 任意 EGL / Shader 异常时自动通知容器无缝回退至 [SubtitleCanvasView]。
 */
// AUDIT: 仅由 SubtitleOverlayContainer 动态实例化，绝不经 XML 反射创建
@android.annotation.SuppressLint("ViewConstructor")
internal class AssGlTextureView(
    context: Context,
    private val onGlReady: () -> Unit,
    private val onGlFailure: () -> Unit,
    private val onGlSizeChanged: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var textureId = 0
    private var aPosLoc = -1
    private var aUvLoc = -1
    private var aColorLoc = -1
    private var uTexLoc = -1

    private var surfaceW = 0
    private var surfaceH = 0
    private var assFrameW = 1920
    private var assFrameH = 1080
    private var vertexBuf: FloatBuffer? = null

    @Volatile var isGlReady = false
        private set

    init {
        isOpaque = false
        isClickable = false
        isFocusable = false
        surfaceTextureListener = this
    }

    fun updateFrameSize(frameW: Int, frameH: Int) {
        assFrameW = frameW.coerceAtLeast(1)
        assFrameH = frameH.coerceAtLeast(1)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceW = width
        surfaceH = height
        if (!initEglAndGl(surface)) {
            releaseGl()
            onGlFailure()
        } else {
            clearFrame()
            onGlReady()
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        surfaceW = width
        surfaceH = height
        onGlSizeChanged()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        releaseGl()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    fun clearFrame() {
        if (!isGlReady || eglSurface == EGL14.EGL_NO_SURFACE) return
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return
        try {
            GLES20.glViewport(0, 0, surfaceW.coerceAtLeast(1), surfaceH.coerceAtLeast(1))
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } finally {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        }
    }

    fun drawAtlasFrame(
        quadCount: Int,
        quads: IntArray,
        atlasW: Int,
        atlasH: Int,
        atlasBuf: ByteBuffer,
    ): Boolean {
        if (!isGlReady || eglSurface == EGL14.EGL_NO_SURFACE || quadCount <= 0) return false
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

        var glErrorHit = false
        try {
            GLES20.glViewport(0, 0, surfaceW.coerceAtLeast(1), surfaceH.coerceAtLeast(1))
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            atlasBuf.position(0)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_ALPHA,
                atlasW,
                atlasH,
                0,
                GLES20.GL_ALPHA,
                GLES20.GL_UNSIGNED_BYTE,
                atlasBuf,
            )
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                glErrorHit = true
                return false
            }

            // 6 vertices per quad, 8 floats per vertex: (x, y, u, v, r, g, b, a)
            val floatsNeeded = quadCount * 6 * 8
            var vb = vertexBuf
            if (vb == null || vb.capacity() < floatsNeeded) {
                vb = ByteBuffer.allocateDirect(floatsNeeded * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                vertexBuf = vb
            }
            vb.clear()

            val invFw = 2.0f / assFrameW.toFloat()
            val invFh = 2.0f / assFrameH.toFloat()
            val invAw = 1.0f / atlasW.toFloat()
            val invAh = 1.0f / atlasH.toFloat()

            for (i in 0 until quadCount) {
                val base = i * 7
                val x0 = quads[base].toFloat() * invFw - 1.0f
                val y0 = 1.0f - quads[base + 1].toFloat() * invFh
                val x1 = (quads[base] + quads[base + 2]).toFloat() * invFw - 1.0f
                val y1 = 1.0f - (quads[base + 1] + quads[base + 3]).toFloat() * invFh

                val u0 = quads[base + 4].toFloat() * invAw
                val v0 = quads[base + 5].toFloat() * invAh
                val u1 = (quads[base + 4] + quads[base + 2]).toFloat() * invAw
                val v1 = (quads[base + 5] + quads[base + 3]).toFloat() * invAh

                val rgba = quads[base + 6]

                // Triangle 1: (x0,y0) (x0,y1) (x1,y0)
                putVertex(vb, x0, y0, u0, v0, rgba)
                putVertex(vb, x0, y1, u0, v1, rgba)
                putVertex(vb, x1, y0, u1, v0, rgba)
                // Triangle 2: (x1,y0) (x0,y1) (x1,y1)
                putVertex(vb, x1, y0, u1, v0, rgba)
                putVertex(vb, x0, y1, u0, v1, rgba)
                putVertex(vb, x1, y1, u1, v1, rgba)
            }
            vb.flip()

            GLES20.glUseProgram(program)
            GLES20.glUniform1i(uTexLoc, 0)
            GLES20.glEnable(GLES20.GL_BLEND)
            // Fragment outputs premultiplied (rgb * effA, effA) -> SRC_OVER blend
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            val strideBytes = 8 * 4
            val posBuf = vb.duplicate().apply { position(0) }
            val uvBuf = vb.duplicate().apply { position(2) }
            val colBuf = vb.duplicate().apply { position(4) }

            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, strideBytes, posBuf)

            GLES20.glEnableVertexAttribArray(aUvLoc)
            GLES20.glVertexAttribPointer(aUvLoc, 2, GLES20.GL_FLOAT, false, strideBytes, uvBuf)

            GLES20.glEnableVertexAttribArray(aColorLoc)
            GLES20.glVertexAttribPointer(aColorLoc, 4, GLES20.GL_FLOAT, false, strideBytes, colBuf)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, quadCount * 6)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            return true
        } finally {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (glErrorHit) {
                onGlFailure()
            }
        }
    }

    private fun putVertex(
        vb: FloatBuffer,
        x: Float,
        y: Float,
        u: Float,
        v: Float,
        rgba: Int,
    ) {
        val r = ((rgba ushr 24) and 0xFF) * INV_255
        val g = ((rgba ushr 16) and 0xFF) * INV_255
        val b = ((rgba ushr 8) and 0xFF) * INV_255
        val a = (rgba and 0xFF) * INV_255
        vb.put(x)
            .put(y)
            .put(u)
            .put(v)
            .put(r)
            .put(g)
            .put(b)
            .put(a)
    }

    private fun initEglAndGl(surface: SurfaceTexture): Boolean {
        return runCatching {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) return false

            val cfgAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || configs[0] == null
            ) {
                return false
            }

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) return false

            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                configs[0],
                surface,
                intArrayOf(EGL14.EGL_NONE),
                0,
            )
            if (eglSurface == EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false

            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (program == 0) return false
            aPosLoc = GLES20.glGetAttribLocation(program, "aPos")
            aUvLoc = GLES20.glGetAttribLocation(program, "aUv")
            aColorLoc = GLES20.glGetAttribLocation(program, "aColor")
            uTexLoc = GLES20.glGetUniformLocation(program, "uTex")

            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            textureId = tex[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            isGlReady = true
            true
        }.getOrDefault(false)
    }

    fun releaseGl() {
        isGlReady = false
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglSurface != EGL14.EGL_NO_SURFACE && eglContext != EGL14.EGL_NO_CONTEXT &&
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            ) {
                if (textureId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                    textureId = 0
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program)
                    program = 0
                }
            } else {
                textureId = 0
                program = 0
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            // NEVER call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY): HWUI/Compose shares the default display.
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        if (v == 0 || f == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val status = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
        return s
    }

    private companion object {
        const val INV_255 = 1f / 255f
        const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aUv;
            attribute vec4 aColor;
            varying vec2 vUv;
            varying vec4 vColor;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aUv;
                vColor = aColor;
            }
        """

        const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vUv;
            varying vec4 vColor;
            void main() {
                float mask = texture2D(uTex, vUv).a;
                float effA = vColor.a * mask;
                gl_FragColor = vec4(vColor.rgb * effA, effA);
            }
        """
    }
}
