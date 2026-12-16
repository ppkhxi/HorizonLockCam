package com.horizonlock.cam.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import com.horizonlock.cam.sensor.HorizonSensor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Owns the EGL context, the camera SurfaceTexture and the shader that rotates
 * every camera frame by +roll so the horizon stays level. Frames are drawn to
 * the preview surface and, while recording, mirrored to the encoder surface
 * (dual surface, zero-copy on the GPU).
 */
class HorizonGlRenderer(
    private val horizonSensor: HorizonSensor,
    private val onError: (String) -> Unit = {},
    onCameraSurfaceReady: (SurfaceTexture) -> Unit
) {
    private val renderThread = HandlerThread("HorizonGLThread").apply { start() }
    private val handler = Handler(renderThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var lockEnabled: Boolean = true

    /** Portrait aspect (width / height) of the camera frame, set from CameraX resolution. */
    @Volatile
    var cameraAspect: Float = 9f / 16f

    /** Manual output rotation (0/90/180/270) applied to the recorded frames only. */
    @Volatile
    var manualRotationDeg: Int = 0

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var offscreenEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewSurfaceRef: Surface? = null

    private var previewWidth = 0
    private var previewHeight = 0
    private var encoderWidth = 0
    private var encoderHeight = 0

    // Maps camera timestamps (elapsedRealtime base) into the System.nanoTime()
    // base that MediaRecorder uses for the audio track, so A/V stay in sync.
    private var ptsOffsetNs = Long.MIN_VALUE
    private var lastPtsNs = 0L

    private var surfaceTexture: SurfaceTexture? = null
    private var textureId = 0
    private var program = 0
    private var aPositionLoc = 0
    private var uTexMatrixLoc = 0
    private var uRotationLoc = 0
    private var uZoomLoc = 0
    private var uAspectLoc = 0
    private var uImageAspectLoc = 0
    private var uTextureLoc = 0
    private val texMatrix = FloatArray(16)
    private var frameAvailable = false
    private var released = false

    private val vertexBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(QUAD)
            position(0)
        }

    init {
        handler.post {
            try {
                initGl()
                val st = createCameraTexture()
                surfaceTexture = st
                mainHandler.post { onCameraSurfaceReady(st) }
            } catch (t: Throwable) {
                mainHandler.post { onError(t.message ?: "init GL gagal") }
            }
        }
    }

    // ---------------------------------------------------------------- public API

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        handler.post {
            try {
                if (released) return@post
                previewSurfaceRef = surface
                previewWidth = width
                previewHeight = height
                EGL14.eglMakeCurrent(eglDisplay, offscreenEglSurface, offscreenEglSurface, eglContext)
                if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (surface != null && surface.isValid && width > 0 && height > 0) {
                    previewEglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
                    )
                }
            } catch (_: Throwable) {
                previewEglSurface = EGL14.EGL_NO_SURFACE
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun setRecordingSurface(surface: Surface?, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        handler.post {
            try {
                if (released) return@post
                EGL14.eglMakeCurrent(eglDisplay, offscreenEglSurface, offscreenEglSurface, eglContext)
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    GLES20.glFinish()
                    EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (surface != null && surface.isValid && width > 0 && height > 0) {
                    encoderEglSurface = EGL14.eglCreateWindowSurface(
                        eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
                    )
                    encoderWidth = width
                    encoderHeight = height
                }
                ptsOffsetNs = Long.MIN_VALUE
                lastPtsNs = 0L
            } catch (_: Throwable) {
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun release() {
        val latch = CountDownLatch(1)
        handler.post {
            released = true
            try {
                if (surfaceTexture != null || textureId != 0) {
                    EGL14.eglMakeCurrent(eglDisplay, offscreenEglSurface, offscreenEglSurface, eglContext)
                    surfaceTexture?.setOnFrameAvailableListener(null)
                    surfaceTexture?.release()
                    surfaceTexture = null
                    if (textureId != 0) {
                        GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                        textureId = 0
                    }
                    if (program != 0) {
                        GLES20.glDeleteProgram(program)
                        program = 0
                    }
                }
                EGL14.eglMakeCurrent(eglDisplay, offscreenEglSurface, offscreenEglSurface, eglContext)
                if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                    encoderEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                    previewEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (offscreenEglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, offscreenEglSurface)
                    offscreenEglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(
                        eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                    )
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                        eglContext = EGL14.EGL_NO_CONTEXT
                    }
                    EGL14.eglReleaseThread()
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        renderThread.quitSafely()
    }

    // ---------------------------------------------------------------- GL setup

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("eglGetDisplay gagal")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw IllegalStateException("eglInitialize gagal")
        }
        eglConfig = chooseConfig(true) ?: chooseConfig(false)
            ?: throw IllegalStateException("Tidak ada EGL config yang cocok")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext gagal")

        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        offscreenEglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        if (offscreenEglSurface == EGL14.EGL_NO_SURFACE) {
            throw IllegalStateException("eglCreatePbufferSurface gagal")
        }
        EGL14.eglMakeCurrent(eglDisplay, offscreenEglSurface, offscreenEglSurface, eglContext)

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uRotationLoc = GLES20.glGetUniformLocation(program, "uRotation")
        uZoomLoc = GLES20.glGetUniformLocation(program, "uZoom")
        uAspectLoc = GLES20.glGetUniformLocation(program, "uAspect")
        uImageAspectLoc = GLES20.glGetUniformLocation(program, "uImageAspect")
        uTextureLoc = GLES20.glGetUniformLocation(program, "uTexture")
    }

    private fun chooseConfig(recordable: Boolean): EGLConfig? {
        val attrs = if (recordable) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, num, 0)) return null
        return if (num[0] > 0) configs[0] else null
    }

    private fun createCameraTexture(): SurfaceTexture {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        val st = SurfaceTexture(textureId)
        st.setOnFrameAvailableListener({
            frameAvailable = true
            drawFrame()
        }, handler)
        return st
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw IllegalStateException("Link shader gagal: $log")
        }
        return p
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Compile shader gagal: $log")
        }
        return shader
    }

    // ---------------------------------------------------------------- rendering

    private fun drawFrame() {
        if (released) return
        val st = surfaceTexture ?: return
        if (!frameAvailable) return
        frameAvailable = false

        if (!EGL14.eglMakeCurrent(eglDisplay, offscreenEglSurface, offscreenEglSurface, eglContext)) return
        try {
            st.updateTexImage()
        } catch (_: Throwable) {
            return
        }
        val timestampNs = st.timestamp
        st.getTransformMatrix(texMatrix)

        val rawRoll = if (lockEnabled) horizonSensor.getRollForTime(timestampNs) else 0f
        val roll = if (horizonSensor.full360Lock) {
            rawRoll
        } else {
            rawRoll.coerceIn(-LEVEL_LIMIT_RAD, LEVEL_LIMIT_RAD)
        }

        val hasPreview = previewEglSurface != EGL14.EGL_NO_SURFACE && previewWidth > 0 && previewHeight > 0
        val hasEncoder = encoderEglSurface != EGL14.EGL_NO_SURFACE && encoderWidth > 0 && encoderHeight > 0
        if (!hasPreview && !hasEncoder) return

        val manualRad = Math.toRadians(manualRotationDeg.toDouble()).toFloat()

        if (hasPreview) {
            drawTo(previewEglSurface, previewWidth, previewHeight, roll)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
        }
        if (hasEncoder) {
            drawTo(encoderEglSurface, encoderWidth, encoderHeight, roll + manualRad)
            val nowNs = System.nanoTime()
            if (ptsOffsetNs == Long.MIN_VALUE) ptsOffsetNs = nowNs - timestampNs
            var ptsNs = timestampNs + ptsOffsetNs
            if (ptsNs <= lastPtsNs) ptsNs = lastPtsNs + 1_000_000L
            lastPtsNs = ptsNs
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, ptsNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
        EGL14.eglMakeCurrent(eglDisplay, offscreenEglSurface, offscreenEglSurface, eglContext)
    }

    private fun drawTo(surface: EGLSurface, width: Int, height: Int, rotation: Float) {
        if (!EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)) return
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val aspect = width.toFloat() / height.toFloat()
        val imageAspect = cameraAspect.coerceIn(0.1f, 10f)
        val zoomToUse = samplingZoom(rotation, aspect, imageAspect)

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uRotationLoc, rotation)
        GLES20.glUniform1f(uAspectLoc, aspect)
        GLES20.glUniform1f(uImageAspectLoc, imageAspect)
        GLES20.glUniform1f(uZoomLoc, zoomToUse)

        vertexBuffer.position(0)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aPositionLoc)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionLoc)
    }

    /**
     * One zoom value that both center-crops the camera frame to the viewport
     * aspect and keeps the rotated image covering the viewport without stretch.
     */
    private fun samplingZoom(rotation: Float, aspect: Float, imageAspect: Float): Float {
        val c = abs(cos(rotation))
        val s = abs(sin(rotation))
        val z1 = (aspect * c + s) / imageAspect
        val z2 = aspect * s + c
        return max(1f, max(z1, z2))
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val STRIDE_BYTES = 2 * 4
        private val LEVEL_LIMIT_RAD = Math.toRadians(45.0).toFloat()

        // Full-screen quad (x, y) in NDC.
        private val QUAD = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            varying vec2 vNdc;
            void main() {
                vNdc = aPosition.xy;
                gl_Position = aPosition;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vNdc;
            uniform samplerExternalOES uTexture;
            uniform mat4 uTexMatrix;
            uniform float uAspect;
            uniform float uImageAspect;
            uniform float uRotation;
            uniform float uZoom;
            void main() {
                // Physical viewport coordinates: height = 2, width = 2 * uAspect.
                vec2 p = vec2(vNdc.x * uAspect, vNdc.y);
                float c = cos(uRotation);
                float s = sin(uRotation);
                // Sample at -roll so the image turns by +roll.
                vec2 q = vec2(p.x * c + p.y * s, -p.x * s + p.y * c);
                // uZoom already covers both the camera aspect crop and the rotation.
                q /= uZoom;
                vec2 uv = vec2(q.x / (2.0 * uImageAspect) + 0.5, q.y * 0.5 + 0.5);
                gl_FragColor = texture2D(uTexture, (uTexMatrix * vec4(uv, 0.0, 1.0)).xy);
            }
        """
    }
}
