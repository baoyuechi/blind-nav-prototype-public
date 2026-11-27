package com.example.yolo26n.probe

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.util.Log

/**
 * 最小 EGL 环境：一个 pbuffer + GLES3 上下文。
 *
 * 为什么要 pbuffer 而不是 GLSurfaceView：`Session.update()` 会做 off-screen 的 GL 操作，
 * 没有 current 上下文时抛 `MissingGlContextException`；但我们并不需要把相机背景画出来。
 * pbuffer 让这一切不需要任何 shader / 纹理坐标代码。
 *
 * 尺寸取 16×16 而非 1×1：部分 Adreno 驱动对 1×1 的 pbuffer 行为不一致。
 */
class EglCore(private val tag: String = "ArProbe") {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null

    var glVersion: String = ""
        private set

    fun init(): Boolean {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            Log.e(tag, "eglGetDisplay 失败")
            return false
        }
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) {
            Log.e(tag, "eglInitialize 失败 err=0x${Integer.toHexString(EGL14.eglGetError())}")
            return false
        }
        Log.i(tag, "EGL ${ver[0]}.${ver[1]}")

        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val num = IntArray(1)
        val cfgs = arrayOfNulls<EGLConfig>(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, cfgs, 0, 1, num, 0) || num[0] == 0) {
            Log.e(tag, "eglChooseConfig 无可用配置")
            return false
        }
        config = cfgs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            Log.e(tag, "eglCreateContext 失败")
            return false
        }

        val surfAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 16,
            EGL14.EGL_HEIGHT, 16,
            EGL14.EGL_NONE
        )
        surface = EGL14.eglCreatePbufferSurface(display, config, surfAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            Log.e(tag, "eglCreatePbufferSurface 失败")
            return false
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            Log.e(tag, "eglMakeCurrent 失败")
            return false
        }
        glVersion = GLES20.glGetString(GLES20.GL_VERSION) ?: ""
        if (glVersion.isEmpty()) {
            Log.e(tag, "拿不到 GL_VERSION，上下文可能无效")
            return false
        }
        Log.i(tag, "GL = $glVersion / ${GLES20.glGetString(GLES20.GL_RENDERER)}")
        return true
    }

    fun release() {
        runCatching {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            if (display != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(display)
        }.onFailure { Log.w(tag, "EGL 释放异常：${it.javaClass.simpleName}") }
        surface = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
    }
}
