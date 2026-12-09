package com.weworkshop.app.scene

import android.opengl.GLES30 as GL

/**
 * Off-screen canvas for drawing a scene turned by 90 degree steps: the scene is drawn into
 * this target at the turned size and then copied onto the screen rotated clockwise by [blit]'s
 * `rot`. GL thread only.
 */
class RotatedTarget {
    private var fbo = 0
    private var tex = 0
    private var prog = 0
    private var w = 0
    private var h = 0

    /** Binds the target at [width] x [height] (made or resized as needed) and clears it. */
    fun bind(width: Int, height: Int) {
        if (fbo == 0 || width != w || height != h) {
            free()
            val t = IntArray(1)
            GL.glGenTextures(1, t, 0)
            tex = t[0]
            GL.glBindTexture(GL.GL_TEXTURE_2D, tex)
            GL.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL.GL_RGBA, width, height, 0, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, null)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
            val f = IntArray(1)
            GL.glGenFramebuffers(1, f, 0)
            fbo = f[0]
            GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, fbo)
            GL.glFramebufferTexture2D(GL.GL_FRAMEBUFFER, GL.GL_COLOR_ATTACHMENT0, GL.GL_TEXTURE_2D, tex, 0)
            w = width; h = height
        }
        GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, fbo)
        GL.glViewport(0, 0, w, h)
        GL.glClearColor(0f, 0f, 0f, 1f)
        GL.glClear(GL.GL_COLOR_BUFFER_BIT)
    }

    /** Copies the target onto the default framebuffer ([screenW] x [screenH]) turned clockwise by [rot] degrees. */
    fun blit(rot: Int, screenW: Int, screenH: Int, gain: Float = 1f) {
        if (prog == 0) prog = link(VERTEX, FRAGMENT)
        GL.glBindFramebuffer(GL.GL_FRAMEBUFFER, 0)
        GL.glViewport(0, 0, screenW, screenH)
        GL.glDisable(GL.GL_BLEND)
        GL.glDisable(GL.GL_SCISSOR_TEST)
        GL.glDisable(GL.GL_DEPTH_TEST)
        GL.glDisable(GL.GL_CULL_FACE)
        GL.glUseProgram(prog)
        GL.glActiveTexture(GL.GL_TEXTURE0)
        GL.glBindTexture(GL.GL_TEXTURE_2D, tex)
        GL.glUniform1i(GL.glGetUniformLocation(prog, "tex"), 0)
        GL.glUniform1i(GL.glGetUniformLocation(prog, "rot"), rot)
        GL.glUniform1f(GL.glGetUniformLocation(prog, "gain"), gain)
        GL.glDrawArrays(GL.GL_TRIANGLES, 0, 3)
    }

    /** Forgets the GL objects without deleting them, for a context that is already gone. */
    fun forget() { fbo = 0; tex = 0; prog = 0; w = 0; h = 0 }

    fun release() { free(); if (prog != 0) GL.glDeleteProgram(prog); prog = 0 }

    private fun free() {
        if (fbo != 0) GL.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (tex != 0) GL.glDeleteTextures(1, intArrayOf(tex), 0)
        fbo = 0; tex = 0; w = 0; h = 0
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GL.glCreateShader(type)
            GL.glShaderSource(s, src)
            GL.glCompileShader(s)
            val ok = IntArray(1)
            GL.glGetShaderiv(s, GL.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "rotate shader: " + GL.glGetShaderInfoLog(s) }
            return s
        }
        val p = GL.glCreateProgram()
        GL.glAttachShader(p, compile(GL.GL_VERTEX_SHADER, vs))
        GL.glAttachShader(p, compile(GL.GL_FRAGMENT_SHADER, fs))
        GL.glLinkProgram(p)
        val ok = IntArray(1)
        GL.glGetProgramiv(p, GL.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "rotate program: " + GL.glGetProgramInfoLog(p) }
        return p
    }

    private companion object {
        const val VERTEX = """#version 300 es
out vec2 p;
void main() {
    vec2 v = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    p = v * 2.0 - 1.0;
    gl_Position = vec4(p, 0.0, 1.0);
}"""
        // Screen point p (y up) -> canvas point c for a canvas turned clockwise by rot.
        const val FRAGMENT = """#version 300 es
precision mediump float;
uniform sampler2D tex;
uniform int rot;
uniform float gain;
in vec2 p;
out vec4 o;
void main() {
    vec2 c = p;
    if (rot == 90) c = vec2(-p.y, p.x);
    else if (rot == 180) c = -p;
    else if (rot == 270) c = vec2(p.y, -p.x);
    o = vec4(clamp(texture(tex, c * 0.5 + 0.5).rgb * gain, 0.0, 1.0), 1.0);
}"""
    }
}
