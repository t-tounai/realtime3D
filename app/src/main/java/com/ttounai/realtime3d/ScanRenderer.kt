package com.ttounai.realtime3d

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.atan2
import kotlin.math.sqrt

/** 記録中はカメラ映像を、合成後は3Dを描く。 */
class ScanRenderer(private val onFrame: (Frame) -> Unit, private val onError: (Throwable) -> Unit) :
    GLSurfaceView.Renderer {

    /** 位置合わせ中に使うARCore。null のときは映像を更新しない */
    private var session: Session? = null
    private val sessionLock = Any()
    @Volatile var displayRotation = 0

    @Volatile var linesOnly = false
    @Volatile var cameraColor = true
    @Volatile var yaw = 0f
    @Volatile var pitch = 0.5f
    @Volatile var zoom = 1f
    @Volatile var shiftX = 0f
    @Volatile var shiftY = 0f
    @Volatile var bottomSpace = 0

    private val meshLock = Any()
    private var mesh: ScanMesh? = null
    private var meshChanged = false
    private val center = FloatArray(3)
    private var radius = 1f
    private var startYaw = 0f

    private var cameraProgram = 0
    private var meshProgram = 0
    private val texture = IntArray(1)
    private val buffers = IntArray(4)
    private var indexCount = 0
    private var viewWidth = 1
    private var viewHeight = 1
    private val screenCorners = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val imageCorners = floats(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

    fun setSession(value: Session?) {
        synchronized(sessionLock) { session = value }
    }

    /** null を渡すと、カメラ映像の表示に戻る。 */
    fun setMesh(value: ScanMesh?) {
        synchronized(meshLock) {
            mesh = value
            meshChanged = true
            if (value != null) measure(value)
        }
        resetView()
    }

    fun resetView() {
        yaw = startYaw
        pitch = 0.5f
        zoom = 1f
        shiftX = 0f
        shiftY = 0f
    }

    /** 全体の中心と大きさ。はずれた点に引っぱられないよう、両端を除いて測る。 */
    private fun measure(value: ScanMesh) {
        val extent = FloatArray(3)
        for (c in 0..2) {
            val list = FloatArray(value.pointCount) { value.positions[it * 3 + c] }
            list.sort()
            val low = list[list.size * 3 / 100]
            val high = list[list.size * 97 / 100]
            center[c] = (low + high) / 2
            extent[c] = (high - low) / 2
        }
        radius = maxOf(0.1f, sqrt(extent[0] * extent[0] + extent[1] * extent[1] + extent[2] * extent[2]))
        val x = value.viewFrom[0] - center[0]
        val z = value.viewFrom[2] - center[2]
        // 記録した側から見る。ぐるりと回って撮ったときは、向きにこだわらない
        startYaw = if (sqrt(x * x + z * z) < radius * 0.15f) 0.4f else -atan2(x, z)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        cameraProgram = createGlProgram(CAMERA_VERTEX, CAMERA_FRAGMENT)
        meshProgram = createGlProgram(SCAN_VERTEX, SCAN_FRAGMENT)
        GLES30.glGenTextures(1, texture, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture[0])
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glGenBuffers(4, buffers, 0)
        synchronized(meshLock) { meshChanged = true }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glDepthMask(true)
        GLES30.glClearColor(0.035f, 0.05f, 0.07f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val showMesh: Boolean
        synchronized(meshLock) {
            uploadMesh()
            showMesh = mesh != null
        }
        if (showMesh) drawMesh() else drawCamera()
    }

    private fun drawCamera() {
        try {
            synchronized(sessionLock) {
                val current = session ?: return
                current.setCameraTextureName(texture[0])
                current.setDisplayGeometry(displayRotation, viewWidth, viewHeight)
                val frame = current.update()
                if (frame.timestamp == 0L) return
                screenCorners.rewind()
                imageCorners.rewind()
                frame.transformCoordinates2d(
                    Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, screenCorners,
                    Coordinates2d.TEXTURE_NORMALIZED, imageCorners
                )
                GLES30.glDisable(GLES30.GL_DEPTH_TEST)
                GLES30.glDisable(GLES30.GL_CULL_FACE)
                GLES30.glUseProgram(cameraProgram)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture[0])
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
                for (i in 0..7) GLES30.glDisableVertexAttribArray(i)
                screenCorners.rewind()
                imageCorners.rewind()
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, screenCorners)
                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, imageCorners)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                onFrame(frame)
            }
        } catch (e: Throwable) {
            onError(e)
        }
    }

    private fun uploadMesh() {
        if (!meshChanged) return
        meshChanged = false
        val value = mesh
        if (value == null) {
            indexCount = 0
            return
        }
        send(GLES30.GL_ARRAY_BUFFER, buffers[0], value.positions.size * 4) { it.asFloatBuffer().put(value.positions) }
        send(GLES30.GL_ARRAY_BUFFER, buffers[1], value.normals.size * 4) { it.asFloatBuffer().put(value.normals) }
        send(GLES30.GL_ARRAY_BUFFER, buffers[2], value.colors.size) { it.put(value.colors) }
        send(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[3], value.triangles.size * 4) { it.asIntBuffer().put(value.triangles) }
        indexCount = value.triangles.size
    }

    private fun send(target: Int, id: Int, size: Int, fill: (ByteBuffer) -> Unit) {
        val data = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        fill(data)
        data.rewind()
        GLES30.glBindBuffer(target, id)
        GLES30.glBufferData(target, size, data, GLES30.GL_STATIC_DRAW)
    }

    private fun drawMesh() {
        val bottom = bottomSpace.coerceIn(0, viewHeight * 2 / 3)
        val height = viewHeight - bottom
        GLES30.glViewport(0, bottom, viewWidth, height)

        val aspect = viewWidth.toFloat() / height
        val projection = FloatArray(16)
        val narrow = minOf(1f, aspect)
        val far = radius * 2.1f / narrow / zoom
        val top = 0.5f
        val n = radius * 0.02f
        Matrix.frustumM(projection, 0, -top * aspect * n, top * aspect * n, -top * n, top * n, n, far + radius * 6)
        val view = FloatArray(16)
        Matrix.setIdentityM(view, 0)
        Matrix.translateM(view, 0, shiftX * far, shiftY * far, -far)
        Matrix.rotateM(view, 0, Math.toDegrees(pitch.toDouble()).toFloat(), 1f, 0f, 0f)
        Matrix.rotateM(view, 0, Math.toDegrees(yaw.toDouble()).toFloat(), 0f, 1f, 0f)
        Matrix.translateM(view, 0, -center[0], -center[1], -center[2])
        val matrix = FloatArray(16)
        Matrix.multiplyMM(matrix, 0, projection, 0, view, 0)

        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        // 裏側の面を描かないと、部屋を外から見ても中が見える
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glUseProgram(meshProgram)
        GLES30.glUniformMatrix4fv(uniform("matrix"), 1, false, matrix, 0)
        GLES30.glUniformMatrix4fv(uniform("view"), 1, false, view, 0)
        GLES30.glUniform1f(uniform("spacing"), synchronized(meshLock) { mesh?.lineSpacing ?: 0.1f })
        GLES30.glUniform1f(uniform("nearest"), far - radius)
        GLES30.glUniform1f(uniform("farthest"), far + radius)
        GLES30.glUniform1i(uniform("linesOnly"), if (linesOnly) 1 else 0)
        GLES30.glUniform1i(uniform("cameraColor"), if (cameraColor) 1 else 0)
        for (i in 0..7) GLES30.glDisableVertexAttribArray(i)
        attribute(0, buffers[0], GLES30.GL_FLOAT, false)
        attribute(1, buffers[1], GLES30.GL_FLOAT, false)
        attribute(2, buffers[2], GLES30.GL_UNSIGNED_BYTE, true)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[3])
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, 0)
    }

    private fun uniform(name: String): Int = GLES30.glGetUniformLocation(meshProgram, name)

    private fun attribute(index: Int, buffer: Int, type: Int, normalized: Boolean) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer)
        GLES30.glEnableVertexAttribArray(index)
        GLES30.glVertexAttribPointer(index, 3, type, normalized, 0, 0)
    }

    private fun floats(vararg values: Float): FloatBuffer {
        val buffer = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buffer.put(values)
        buffer.rewind()
        return buffer
    }
}

private const val CAMERA_VERTEX = """#version 300 es
layout(location = 0) in vec2 position;
layout(location = 1) in vec2 uv;
out vec2 vUv;
void main() {
  vUv = uv;
  gl_Position = vec4(position, 0.0, 1.0);
}
"""

private const val CAMERA_FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
in vec2 vUv;
uniform samplerExternalOES picture;
out vec4 color;
void main() { color = vec4(texture(picture, vUv).rgb, 1.0); }
"""

private const val SCAN_VERTEX = """#version 300 es
layout(location = 0) in vec3 position;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec3 rgb;
uniform mat4 matrix;
uniform mat4 view;
out vec3 vPosition;
out vec3 vNormal;
out vec3 vColor;
out float vDistance;
void main() {
  gl_Position = matrix * vec4(position, 1.0);
  vPosition = position;
  vNormal = normal;
  vColor = rgb;
  vDistance = -(view * vec4(position, 1.0)).z;
}
"""

private const val SCAN_FRAGMENT = """#version 300 es
precision highp float;
in vec3 vPosition;
in vec3 vNormal;
in vec3 vColor;
in float vDistance;
uniform float spacing;
uniform float nearest;
uniform float farthest;
uniform bool linesOnly;
uniform bool cameraColor;
out vec4 color;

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
  vec3 n = normalize(vNormal);
  // 部屋の縦・横・高さの等間隔の位置に線を引く。面とほぼ平行な線は引かない
  vec3 p = vPosition / spacing;
  vec3 width = max(fwidth(p), vec3(1e-5));
  vec3 gap = abs(fract(p - 0.5) - 0.5) / width;
  vec3 lines = (1.0 - smoothstep(0.7, 1.8, gap)) * (1.0 - smoothstep(0.75, 0.92, abs(n)));
  // 線が細かくつぶれるほど遠い所では、線を薄くする
  lines *= 1.0 - smoothstep(0.12, 0.35, width);
  float line = max(lines.x, max(lines.y, lines.z));

  float light = 0.4 + 0.6 * max(dot(n, normalize(vec3(-0.35, 0.8, 0.48))), 0.0);
  vec3 back = vec3(0.035, 0.05, 0.07);
  vec3 base = cameraColor ? vColor : distanceColor(1.0 - (vDistance - nearest) / (farthest - nearest));
  if (linesOnly) {
    vec3 bright = cameraColor ? vColor * 0.7 + 0.3 : base;
    color = vec4(mix(back, bright, line), 1.0);
  } else {
    vec3 face = cameraColor ? base * (0.55 + 0.45 * light) : base * light * 0.7;
    color = vec4(mix(face, base * 0.5 + 0.5, line * 0.65), 1.0);
  }
}
"""
