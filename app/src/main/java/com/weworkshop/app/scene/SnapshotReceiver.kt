package com.weworkshop.app.scene

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WE-ANDROID: a test aid. Renders the current scene's first frame at any size, with no parallax and
 * no finger, into files/snapshots/<name>_<w>x<h>.png, so a layout can be compared at other screens.
 *
 *   adb shell am broadcast -n com.weworkshop.app/.scene.SnapshotReceiver --ei w 1920 --ei h 1080 [--es project <dir>]
 */
class SnapshotReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val w = intent.getIntExtra("w", 1080).coerceIn(16, 4096)
        val h = intent.getIntExtra("h", 1920).coerceIn(16, 4096)
        val app = context.applicationContext
        val project = intent.getStringExtra("project")
            ?: SceneWallpaper.prefs(app).getString(SceneWallpaper.KEY_PROJECT, null)
        val pending = goAsync()
        Thread {
            try {
                if (project == null) Log.e(TAG, "no project") else {
                    val out = render(app, project, w, h, intent)
                    Log.i(TAG, "saved $out")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "snapshot failed: ${t.message}", t)
            } finally { pending.finish() }
        }.start()
    }

    private fun render(ctx: Context, project: String, w: Int, h: Int, intent: Intent): File {
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(dpy, ver, 0, ver, 1)) { "egl init" }
        val cfgAttr = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE,
        )
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, n, 0) && n[0] > 0) { "egl config" }
        val egl = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        val surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(dpy, surf, surf, egl)) { "egl current" }
        var scene: NativeScene? = null
        val fbo = IntArray(1); val tex = IntArray(1)
        try {
            val assets = SceneWallpaper.assetsDir(ctx).takeIf { it.isDirectory }?.absolutePath
            scene = NativeScene.create(project, assets, SceneWallpaper.props(ctx, project))
            val names = NativeScene.layerNames(project, assets)
            val fr = SceneWallpaper.framing(ctx, project)
            // `only` is a list of layer numbers (as in files/snapshots/layers.txt): every other layer is hidden.
            File(ctx.getExternalFilesDir(null), "snapshots").apply { mkdirs() }.let { File(it, "layers.txt").writeText(names.mapIndexed { i, n -> "$i $n" }.joinToString("\n")) }
            val only = intent.getStringExtra("only")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }?.toSet()
            val hide = if (only == null) fr.hidden.filter { it in names } else names.filterIndexed { i, _ -> i !in only }
            scene.setView(fr.dx / 100f, fr.zoom / 100f, fr.clamp, hide)
            GLES30.glGenTextures(1, tex, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glGenFramebuffers(1, fbo, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[0], 0)
            check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "fbo incomplete" }
            GLES30.glViewport(0, 0, w, h)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            scene.setCursor(0.5f, 0.5f, false)
            val at = intent.getFloatExtra("t", 0f)
            repeat(3) { scene.draw(w, h, at, 0.016f, 0f, 0f) }
            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            val px = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val i = ((h - 1 - y) * w + x) * 4
                px[y * w + x] = (0xff shl 24) or ((buf.get(i).toInt() and 0xff) shl 16) or
                    ((buf.get(i + 1).toInt() and 0xff) shl 8) or (buf.get(i + 2).toInt() and 0xff)
            }
            val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            val dir = File(ctx.getExternalFilesDir(null), "snapshots").apply { mkdirs() }
            val out = File(dir, "${File(project).name}_${w}x$h${if (intent.hasExtra("t")) "_t" + intent.getFloatExtra("t", 0f) else ""}${intent.getStringExtra("only")?.let { "_only" + it.replace(",", "-") } ?: ""}.png")
            out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return out
        } finally {
            scene?.destroy()
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(dpy, surf)
            EGL14.eglDestroyContext(dpy, egl)
        }
    }

    private companion object { const val TAG = "SnapshotReceiver" }
}
