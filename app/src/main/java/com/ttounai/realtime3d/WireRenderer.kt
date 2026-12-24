package com.ttounai.realtime3d

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import java.nio.ByteBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** 3Dの面と線を画面に描く。 */
class WireRenderer(private val density: Float) : GLSurfaceView.Renderer {
    companion object {
        const val SURFACE_AND_LINES = 0
        const val LINES_ONLY = 1
        const val OUTLINE_ONLY = 2
        const val OBLIQUE_YAW = 0.42f
        const val OBLIQUE_PITCH = 0.30f
        const val OBLIQUE_ZOOM = 0.85f
    }

    @Volatile var style = SURFACE_AND_LINES
    @Volatile var cameraColor = false
    @Volatile var yaw = OBLIQUE_YAW
    @Volatile var pitch = OBLIQUE_PITCH
    @Volatile var zoom = OBLIQUE_ZOOM
    /** 操作ボタンに隠れる、画面下側の高さ(px) */
    @Volatile var bottomSpace = 0

    private val lock = Any()
    private val mesh = DepthMesh()
    private val picture = ByteBuffer.allocateDirect(DepthEngine.SIZE * DepthEngine.SIZE * 3)
    private var meshChanged = false
    private var pictureChanged = false

    private var program = 0
    private var pictureProgram = 0
    private val buffers = IntArray(3)
    private val texture = IntArray(1)
    private var viewWidth = 1
    private var viewHeight = 1
    private var triangleCount = 0
    private var lineCount = 0

    fun setMesh(map: FloatArray, width: Int, height: Int, depthRange: Float, spacing: Int) {
        synchronized(lock) {
            mesh.build(map, width, height, depthRange, spacing)
            meshChanged = true
        }
    }

    fun setPicture(rgb: ByteArray) {
        synchronized(lock) {
            picture.clear()
            picture.put(rgb)
            picture.flip()
            pictureChanged = true
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = createProgram(MESH_VERTEX, MESH_FRAGMENT)
        pictureProgram = createProgram(PICTURE_VERTEX, PICTURE_FRAGMENT)
        GLES30.glGenBuffers(3, buffers, 0)
        GLES30.glGenTextures(1, texture, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        // 画面が作り直されたときは、手元のデータをもう一度送る
        synchronized(lock) {
            meshChanged = mesh.width > 0
            pictureChanged = picture.limit() > 0 && mesh.width > 0
        }
        triangleCount = 0
        lineCount = 0
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glClearColor(0.035f, 0.05f, 0.07f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val bottom = bottomSpace.coerceIn(0, viewHeight * 2 / 3)
        val drawHeight = viewHeight - bottom
        GLES30.glViewport(0, bottom, viewWidth, drawHeight)
        val matrix: FloatArray
        val imageWidth: Int
        val imageHeight: Int
        synchronized(lock) {
            upload()
            matrix = viewMatrix(viewWidth.toFloat() / drawHeight)
            imageWidth = mesh.width
            imageHeight = mesh.height
        }
        if (triangleCount == 0) return

        drawMesh(matrix)
        drawPicture(imageWidth, imageHeight)
    }

    private fun upload() {
        if (meshChanged) {
            meshChanged = false
            GLES30.glBindVertexArray(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, mesh.points.limit() * 4, mesh.points, GLES30.GL_STREAM_DRAW)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[1])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, mesh.triangles.limit() * 2, mesh.triangles, GLES30.GL_STREAM_DRAW)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[2])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, mesh.lines.limit() * 2, mesh.lines, GLES30.GL_STREAM_DRAW)
            triangleCount = mesh.triangleCount
            lineCount = mesh.lineCount
        }
        if (pictureChanged) {
            pictureChanged = false
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture[0])
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGB8, DepthEngine.SIZE, DepthEngine.SIZE, 0,
                GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, picture
            )
        }
    }

    /** 正面のとき、カメラ映像と同じ見え方になる視点を基準に回す。 */
    private fun viewMatrix(aspect: Float): FloatArray {
        if (mesh.width == 0) return FloatArray(16)
        val longSide = maxOf(mesh.width, mesh.height).toFloat()
        val halfW = mesh.width / longSide / 2f / DepthMesh.FOCAL
        val halfH = mesh.height / longSide / 2f / DepthMesh.FOCAL
        // 映像全体が画面に収まる大きさにする
        val top = maxOf(halfH, halfW / aspect)
        val projection = FloatArray(16)
        val n = 0.05f
        Matrix.frustumM(projection, 0, -top * aspect * n, top * aspect * n, -top * n, top * n, n, 200f)

        val view = FloatArray(16)
        val center = mesh.centerZ
        Matrix.setIdentityM(view, 0)
        Matrix.translateM(view, 0, 0f, 0f, -center / zoom)
        Matrix.rotateM(view, 0, Math.toDegrees(pitch.toDouble()).toFloat(), 1f, 0f, 0f)
        Matrix.rotateM(view, 0, Math.toDegrees(yaw.toDouble()).toFloat(), 0f, 1f, 0f)
        Matrix.translateM(view, 0, 0f, 0f, center)

        val result = FloatArray(16)
        Matrix.multiplyMM(result, 0, projection, 0, view, 0)
        return result
    }

    private fun drawMesh(matrix: FloatArray) {
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "matrix"), 1, false, matrix, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "cameraColor"), if (cameraColor) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "picture"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture[0])

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0])
        attribute(0, 3, 0)
        attribute(1, 3, 3)
        attribute(2, 2, 6)
        attribute(3, 1, 8)
        attribute(4, 1, 9)
        val part = GLES30.glGetUniformLocation(program, "part")

        // 面。「線だけ」でも奥の線を隠すために、黒い面として描く
        val currentStyle = style
        GLES30.glUniform1i(part, if (currentStyle == SURFACE_AND_LINES) 0 else if (currentStyle == LINES_ONLY) 1 else 2)
        GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL)
        GLES30.glPolygonOffset(2f, 4f)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[1])
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, triangleCount, GLES30.GL_UNSIGNED_SHORT, 0)
        GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL)

        if (currentStyle != OUTLINE_ONLY) {
            GLES30.glUniform1i(part, if (currentStyle == SURFACE_AND_LINES) 3 else 4)
            GLES30.glLineWidth(if (currentStyle == SURFACE_AND_LINES) 0.6f * density else 0.9f * density)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[2])
            GLES30.glDrawElements(GLES30.GL_LINES, lineCount, GLES30.GL_UNSIGNED_SHORT, 0)
        }
    }

    /** 右上に、元のカメラ映像を小さく出す。 */
    private fun drawPicture(imageWidth: Int, imageHeight: Int) {
        val longSide = 130 * density
        val w = (longSide * imageWidth / maxOf(imageWidth, imageHeight)).toInt()
        val h = (longSide * imageHeight / maxOf(imageWidth, imageHeight)).toInt()
        val margin = (10 * density).toInt()
        GLES30.glViewport(viewWidth - w - margin, viewHeight - h - margin, w, h)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(pictureProgram)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun attribute(index: Int, size: Int, offset: Int) {
        GLES30.glEnableVertexAttribArray(index)
        GLES30.glVertexAttribPointer(index, size, GLES30.GL_FLOAT, false, DepthMesh.FLOATS * 4, offset * 4)
    }

    private fun createProgram(vertex: String, fragment: String): Int {
        val id = GLES30.glCreateProgram()
        for ((type, source) in listOf(GLES30.GL_VERTEX_SHADER to vertex, GLES30.GL_FRAGMENT_SHADER to fragment)) {
            val shader = GLES30.glCreateShader(type)
            GLES30.glShaderSource(shader, source)
            GLES30.glCompileShader(shader)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException(GLES30.glGetShaderInfoLog(shader))
            GLES30.glAttachShader(id, shader)
        }
        GLES30.glLinkProgram(id)
        return id
    }
}

private const val MESH_VERTEX = """#version 300 es
layout(location = 0) in vec3 position;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec2 uv;
layout(location = 3) in float edge;
layout(location = 4) in float nearness;
uniform mat4 matrix;
out vec3 vNormal;
out vec2 vUv;
out float vEdge;
out float vNear;
void main() {
  gl_Position = matrix * vec4(position, 1.0);
  vNormal = normal;
  vUv = uv;
  vEdge = edge;
  vNear = nearness;
}
"""

// part 0:面(色つき) 1:面(黒) 2:輪郭 3:面の上の線 4:線だけ
private const val MESH_FRAGMENT = """#version 300 es
precision highp float;
in vec3 vNormal;
in vec2 vUv;
in float vEdge;
in float vNear;
uniform int part;
uniform bool cameraColor;
uniform sampler2D picture;
out vec4 color;

// 近い:赤 → 黄 → 緑 → 水色 → 遠い:青紫
vec3 distanceColor(float n) {
  vec3 c0 = vec3(0.42, 0.42, 1.00);
  vec3 c1 = vec3(0.16, 0.76, 1.00);
  vec3 c2 = vec3(0.29, 0.88, 0.48);
  vec3 c3 = vec3(1.00, 0.79, 0.24);
  vec3 c4 = vec3(1.00, 0.35, 0.21);
  float t = clamp(n, 0.0, 1.0) * 4.0;
  vec3 c = mix(c0, c1, clamp(t, 0.0, 1.0));
  c = mix(c, c2, clamp(t - 1.0, 0.0, 1.0));
  c = mix(c, c3, clamp(t - 2.0, 0.0, 1.0));
  return mix(c, c4, clamp(t - 3.0, 0.0, 1.0));
}

void main() {
  vec3 back = vec3(0.035, 0.05, 0.07);
  vec3 base = cameraColor ? texture(picture, vUv).rgb : distanceColor(vNear);
  float light = 0.35 + 0.65 * max(dot(normalize(vNormal), normalize(vec3(-0.35, 0.65, 0.68))), 0.0);
  if (part == 0) {
    color = vec4(cameraColor ? base * (0.55 + 0.45 * light) : base * light * 0.62, 1.0);
  } else if (part == 1) {
    color = vec4(back, 1.0);
  } else if (part == 2) {
    vec3 line = cameraColor ? base * 0.6 + 0.4 : base;
    vec3 body = cameraColor ? base * 0.22 : back + base * light * 0.07;
    color = vec4(mix(body, line, vEdge), 1.0);
  } else if (part == 3) {
    color = vec4(cameraColor ? base * 0.7 + 0.3 : base * (0.55 + 0.45 * light) + 0.08, 1.0);
  } else {
    color = vec4(cameraColor ? base * 0.8 + 0.2 : base * (0.45 + 0.55 * light), 1.0);
  }
}
"""

private const val PICTURE_VERTEX = """#version 300 es
out vec2 uv;
void main() {
  vec2 p = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
  uv = vec2(p.x, 1.0 - p.y);
  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

private const val PICTURE_FRAGMENT = """#version 300 es
precision mediump float;
in vec2 uv;
uniform sampler2D picture;
out vec4 color;
void main() { color = vec4(texture(picture, uv).rgb, 1.0); }
"""
