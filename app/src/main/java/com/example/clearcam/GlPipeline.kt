package com.example.clearcam

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GlPipeline(
    private val frameW: Int,
    private val frameH: Int,
    private val sensorOrientation: Int,
) {
    private val thread = HandlerThread("gl").also { it.start() }
    private val handler = Handler(thread.looper)
    @Volatile private var released = false

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewSurface: Surface? = null

    @Volatile private var previewW = 0
    @Volatile private var previewH = 0

    private var texId = 0
    private var program = 0
    private var aPos = 0
    private var aUv = 0
    private var uTex = 0
    private var cameraTex: SurfaceTexture? = null
    @Volatile private var cameraSurface: Surface? = null

    private val stMat = FloatArray(16)
    private val rotMat = FloatArray(16)
    private val outMat = FloatArray(16)

    private val posBuf = floatBuf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uvBuf = floatBuf(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    fun setPreviewSize(w: Int, h: Int) { previewW = w; previewH = h }

    fun start(preview: Surface, w: Int, h: Int): Surface {
        previewW = w; previewH = h
        var failure: Throwable? = null
        val ok = postAndWait(5000) {
            try { initGl(preview) } catch (t: Throwable) { failure = t }
        }
        val surf = cameraSurface
        if (!ok || surf == null) {
            release()
            throw IllegalStateException("Inisialisasi GL gagal: ${failure?.message ?: "timeout"}")
        }
        return surf
    }

    fun setRecorder(surface: Surface?) {
        postAndWait(2000) {
            try {
                if (recEgl != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(display, previewEgl, previewEgl, context)
                    EGL14.eglDestroySurface(display, recEgl)
                    recEgl = EGL14.EGL_NO_SURFACE
                }
                if (surface != null) recEgl = createWindowSurface(surface)
            } catch (t: Throwable) {
                Log.e(TAG, "setRecorder gagal", t)
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        postAndWait(2000) { releaseGl() }
        thread.quitSafely()
    }

    private fun postAndWait(timeoutMs: Long, block: () -> Unit): Boolean {
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try { block() } finally { latch.countDown() }
        }
        if (!posted) return false
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun initGl(preview: Surface) {
        previewSurface = preview
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "EGL display tidak ada" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize gagal" }

        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, n, 0)
        config = configs[0] ?: throw IllegalStateException("EGLConfig tidak ditemukan")

        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "EGL context gagal" }
        previewEgl = createWindowSurface(preview)
        check(previewEgl != EGL14.EGL_NO_SURFACE) { "EGL surface pratinjau gagal" }
        check(EGL14.eglMakeCurrent(display, previewEgl, previewEgl, context)) { "eglMakeCurrent gagal" }

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        program = buildProgram(VERTEX, FRAGMENT)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aUv = GLES20.glGetAttribLocation(program, "aUv")
        uTex = GLES20.glGetUniformLocation(program, "uTex")

        val st = SurfaceTexture(texId)
        st.setDefaultBufferSize(frameW, frameH)
        st.setOnFrameAvailableListener({ drawFrame() }, handler)
        cameraTex = st
        cameraSurface = Surface(st)
    }

    private fun drawFrame() {
        if (released) return
        val st = cameraTex ?: return
        if (previewEgl == EGL14.EGL_NO_SURFACE) return
        try {
            EGL14.eglMakeCurrent(display, previewEgl, previewEgl, context)
            st.updateTexImage()
            st.getTransformMatrix(stMat)
            val ts = st.timestamp
            if (previewW > 0 && previewH > 0) drawTo(previewEgl, previewW, previewH, true, ts, false)
            if (recEgl != EGL14.EGL_NO_SURFACE) drawTo(recEgl, frameW, frameH, false, ts, true)
        } catch (t: Throwable) {
            Log.e(TAG, "drawFrame gagal", t)
        }
    }

    private fun drawTo(surf: EGLSurface, sw: Int, sh: Int, rotate: Boolean, ts: Long, stamp: Boolean) {
        EGL14.eglMakeCurrent(display, surf, surf, context)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        var vx = 0; var vy = 0; var vw = sw; var vh = sh
        if (rotate) {
            val portrait = sensorOrientation % 180 != 0
            val a = if (portrait) frameH.toFloat() / frameW else frameW.toFloat() / frameH
            if (sw.toFloat() / sh > a) { vh = sh; vw = (sh * a).toInt() } else { vw = sw; vh = (sw / a).toInt() }
            vx = (sw - vw) / 2; vy = (sh - vh) / 2
            Matrix.setIdentityM(rotMat, 0)
            Matrix.translateM(rotMat, 0, 0.5f, 0.5f, 0f)
            Matrix.rotateM(rotMat, 0, sensorOrientation.toFloat(), 0f, 0f, 1f)
            Matrix.translateM(rotMat, 0, -0.5f, -0.5f, 0f)
            Matrix.multiplyMM(outMat, 0, stMat, 0, rotMat, 0)
        } else {
            System.arraycopy(stMat, 0, outMat, 0, 16)
        }
        GLES20.glViewport(vx, vy, vw, vh)

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(uTex, 1, false, outMat, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, posBuf)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uvBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)

        if (stamp) EGLExt.eglPresentationTimeANDROID(display, surf, ts)
        EGL14.eglSwapBuffers(display, surf)
    }

    private fun createWindowSurface(s: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, s, intArrayOf(EGL14.EGL_NONE), 0)

    private fun releaseGl() {
        try {
            cameraTex?.setOnFrameAvailableListener(null)
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (recEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, recEgl)
                if (previewEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewEgl)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "releaseGl gagal", t)
        } finally {
            recEgl = EGL14.EGL_NO_SURFACE; previewEgl = EGL14.EGL_NO_SURFACE
            context = EGL14.EGL_NO_CONTEXT; display = EGL14.EGL_NO_DISPLAY
            cameraSurface?.release(); cameraTex?.release(); previewSurface?.release()
            cameraSurface = null; cameraTex = null; previewSurface = null
        }
    }

    companion object {
        private const val TAG = "GlPipeline"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private const val VERTEX = """
            attribute vec4 aPos;
            attribute vec2 aUv;
            uniform mat4 uTex;
            varying vec2 vTc;
            void main() {
                gl_Position = aPos;
                vTc = (uTex * vec4(aUv, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTc;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTc);
            }
        """

        private fun floatBuf(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .apply { put(a); position(0) }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src.trimIndent())
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("Shader gagal: " + GLES20.glGetShaderInfoLog(s))
            return s
        }

        private fun buildProgram(v: String, f: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, v))
            GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, f))
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("Link gagal: " + GLES20.glGetProgramInfoLog(p))
            return p
        }
    }
}
