package com.airplay.tv.renderer

import android.opengl.GLES20
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Small OpenGL ES 2.0 helpers. Everything here runs on the render thread and only during
 * initialisation (or when a shader fails to build), never in the per-frame path.
 */
internal object GlUtil {

    /** Attribute index bound to the vertex position (x, y in clip space). */
    const val ATTRIB_POSITION = 0

    /** Attribute index bound to the texture coordinates (u, v). */
    const val ATTRIB_TEX_COORD = 1

    fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        if (program == 0) {
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            throw IllegalStateException("glCreateProgram returned 0")
        }
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glBindAttribLocation(program, ATTRIB_POSITION, "aPosition")
        GLES20.glBindAttribLocation(program, ATTRIB_TEX_COORD, "aTexCoord")
        GLES20.glLinkProgram(program)

        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val infoLog = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            throw IllegalStateException("GL program link failed: $infoLog")
        }
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) {
            throw IllegalStateException("glCreateShader($type) returned 0")
        }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val infoLog = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            val kind = if (type == GLES20.GL_VERTEX_SHADER) "vertex" else "fragment"
            throw IllegalStateException("GL $kind shader compile failed: $infoLog\n$source")
        }
        return shader
    }

    /**
     * Uploads the static quad data into a vertex buffer object and returns its id. The attribute
     * pointers are configured by the renderer while the buffer is bound; a VBO avoids the driver
     * copying (or re-reading) the client array on every `glDrawArrays`, which is measurable on
     * small tile based GPUs.
     */
    fun createVertexBuffer(data: FloatArray): Int {
        val ids = IntArray(1)
        GLES20.glGenBuffers(1, ids, 0)
        if (ids[0] == 0) {
            throw IllegalStateException("glGenBuffers returned 0")
        }
        val buffer = createFloatBuffer(data)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, ids[0])
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            data.size * FLOAT_BYTES,
            buffer,
            GLES20.GL_STATIC_DRAW,
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        return ids[0]
    }

    /** Deletes a buffer created with [createVertexBuffer]. Context must be current. */
    fun deleteVertexBuffer(id: Int) {
        if (id != 0) {
            GLES20.glDeleteBuffers(1, intArrayOf(id), 0)
        }
    }

    /** Allocates a direct (native order) float buffer, used to upload the static quad data. */
    fun createFloatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * FLOAT_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }

    fun identityMatrix(): FloatArray = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    /** Field by field comparison of two 4x4 matrices (no allocation). */
    fun sameMatrix(first: FloatArray, second: FloatArray): Boolean {
        if (first.size != second.size) return false
        for (index in first.indices) {
            if (first[index] != second[index]) return false
        }
        return true
    }

    private const val FLOAT_BYTES = 4
}
