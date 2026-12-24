package com.ttounai.realtime3d

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import kotlin.math.sqrt

/** 奥行きの一覧から、3Dの面と線を組み立てる。 */
class DepthMesh {
    companion object {
        const val MAX_POINTS = 160 * 120
        /** 1点あたり: 位置3 + 面の向き3 + 画像上の位置2 + 輪郭の強さ1 + 近さ1 */
        const val FLOATS = 10
        /** 焦点距離 ÷ 画像の長辺。スマホの標準カメラ(長辺の画角 約67度)を仮定。 */
        const val FOCAL = 0.755f
    }

    val points: FloatBuffer = bytes(MAX_POINTS * FLOATS * 4).asFloatBuffer()
    val triangles: ShortBuffer = bytes(MAX_POINTS * 6 * 2).asShortBuffer()
    val lines: ShortBuffer = bytes(MAX_POINTS * 4 * 2).asShortBuffer()
    var triangleCount = 0
        private set
    var lineCount = 0
        private set
    var width = 0
        private set
    var height = 0
        private set
    /** 画面中央付近までの奥行き。視点を回すときの中心に使う。 */
    var centerZ = 2f
        private set

    private var raw = FloatArray(0)
    private var near = FloatArray(0)
    private var position = FloatArray(0)
    private var cutRight = BooleanArray(0)
    private var cutDown = BooleanArray(0)
    private val vertices = FloatArray(MAX_POINTS * FLOATS)

    /**
     * depthRange: 一番遠い所を、一番近い所の何倍の距離に置くか
     * spacing: 線の間隔(点の数)
     */
    fun build(map: FloatArray, w: Int, h: Int, depthRange: Float, spacing: Int) {
        if (w != width || h != height) {
            width = w
            height = h
            raw = FloatArray(w * h)
            near = FloatArray(w * h)
            position = FloatArray(w * h * 3)
            cutRight = BooleanArray(w * h)
            cutDown = BooleanArray(w * h)
        }
        placePoints(map, depthRange)
        findCuts(depthRange)
        writeVertices(depthRange)
        writeIndices(spacing)
    }

    private fun placePoints(map: FloatArray, depthRange: Float) {
        val longSide = maxOf(width, height).toFloat()
        val farthest = 1f / depthRange
        // near は距離の逆数。平らな面では画面上でまっすぐ変化する
        for (i in raw.indices) raw[i] = map[i] * (1f - farthest) + farthest
        sharpenEdges(depthRange)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val z = 1f / near[i]
                position[i * 3] = (x + 0.5f - width / 2f) / longSide / FOCAL * z
                position[i * 3 + 1] = -(y + 0.5f - height / 2f) / longSide / FOCAL * z
                position[i * 3 + 2] = -z
            }
        }
        var sum = 0f
        var count = 0
        for (y in height / 4 until height * 3 / 4) {
            for (x in width / 4 until width * 3 / 4) {
                sum += near[y * width + x]
                count++
            }
        }
        centerZ += (count / sum - centerZ) * 0.15f
    }

    /**
     * 物の縁では奥行きが数点かけて変わり、トゲのように伸びて見える。
     * 縁の途中にある点を、手前か奥の近いほうへ寄せる。
     */
    private fun sharpenEdges(depthRange: Float) {
        val limit = (1f + 0.03f * depthRange) * (1f + 0.03f * depthRange)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                var small = raw[i]
                var large = raw[i]
                for (ny in maxOf(y - 2, 0)..minOf(y + 2, height - 1)) {
                    for (nx in maxOf(x - 2, 0)..minOf(x + 2, width - 1)) {
                        val value = raw[ny * width + nx]
                        if (value < small) small = value
                        if (value > large) large = value
                    }
                }
                if (large / small < limit) {
                    near[i] = raw[i]
                } else {
                    near[i] = if (large - raw[i] < raw[i] - small) large else small
                }
            }
        }
    }

    /** 手前の物と奥の背景の境目を探し、つながないようにする。 */
    private fun findCuts(depthRange: Float) {
        val cutAt = 1f + 0.03f * depthRange
        // 切る・つなぐの基準をずらし、境目がちらつかないようにする
        val joinAt = 1f + 0.02f * depthRange
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                if (x + 1 < width) cutRight[i] = isCut(near[i], near[i + 1], if (cutRight[i]) joinAt else cutAt)
                if (y + 1 < height) cutDown[i] = isCut(near[i], near[i + width], if (cutDown[i]) joinAt else cutAt)
            }
        }
    }

    private fun isCut(a: Float, b: Float, limit: Float): Boolean {
        return maxOf(a, b) / minOf(a, b) > limit
    }

    private fun writeVertices(depthRange: Float) {
        var o = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val left = if (x > 0 && !cutRight[i - 1]) i - 1 else i
                val right = if (x + 1 < width && !cutRight[i]) i + 1 else i
                val up = if (y > 0 && !cutDown[i - width]) i - width else i
                val down = if (y + 1 < height && !cutDown[i]) i + width else i
                val ax = position[right * 3] - position[left * 3]
                val ay = position[right * 3 + 1] - position[left * 3 + 1]
                val az = position[right * 3 + 2] - position[left * 3 + 2]
                val bx = position[up * 3] - position[down * 3]
                val by = position[up * 3 + 1] - position[down * 3 + 1]
                val bz = position[up * 3 + 2] - position[down * 3 + 2]
                var nx = ay * bz - az * by
                var ny = az * bx - ax * bz
                var nz = ax * by - ay * bx
                val length = sqrt(nx * nx + ny * ny + nz * nz)
                if (length > 1e-9f) {
                    nx /= length
                    ny /= length
                    nz /= length
                } else {
                    nx = 0f
                    ny = 0f
                    nz = 1f
                }
                vertices[o] = position[i * 3]
                vertices[o + 1] = position[i * 3 + 1]
                vertices[o + 2] = position[i * 3 + 2]
                vertices[o + 3] = nx
                vertices[o + 4] = ny
                vertices[o + 5] = nz
                vertices[o + 6] = (x + 0.5f) / width
                vertices[o + 7] = (y + 0.5f) / height
                vertices[o + 8] = edgeStrength(x, y)
                vertices[o + 9] = (near[i] - 1f / depthRange) / (1f - 1f / depthRange)
                o += FLOATS
            }
        }
        points.clear()
        points.put(vertices, 0, o)
        points.flip()
    }

    /**
     * 輪郭と折れ目の強さ。平らな面では near がまっすぐ変化するので、
     * 両隣の平均との差をとると、段差と折れ目だけが残る。
     */
    private fun edgeStrength(x: Int, y: Int): Float {
        val d = 2
        if (x < d || y < d || x >= width - d || y >= height - d) return 0f
        val i = y * width + x
        val c = near[i]
        val bendX = (2 * c - near[i - d] - near[i + d]) / c
        val bendY = (2 * c - near[i - d * width] - near[i + d * width]) / c
        // 出っぱり(手前側の縁)を主に、へこみ(床と壁の境など)は控えめに
        val outside = maxOf(bendX, bendY)
        val inside = maxOf(-bendX, -bendY) * 0.5f
        val t = ((maxOf(outside, inside) - 0.025f) / 0.07f).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    private fun writeIndices(spacing: Int) {
        triangles.clear()
        lines.clear()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val hasRight = x + 1 < width
                val hasDown = y + 1 < height
                if (hasRight && hasDown &&
                    !cutRight[i] && !cutDown[i] && !cutRight[i + width] && !cutDown[i + 1]
                ) {
                    triangles.put(i.toShort()).put((i + width).toShort()).put((i + 1).toShort())
                    triangles.put((i + 1).toShort()).put((i + width).toShort()).put((i + width + 1).toShort())
                }
                if (hasRight && !cutRight[i] && y % spacing == spacing / 2) {
                    lines.put(i.toShort()).put((i + 1).toShort())
                }
                if (hasDown && !cutDown[i] && x % spacing == spacing / 2) {
                    lines.put(i.toShort()).put((i + width).toShort())
                }
            }
        }
        triangles.flip()
        lines.flip()
        triangleCount = triangles.limit()
        lineCount = lines.limit()
    }

    private fun bytes(size: Int): ByteBuffer {
        return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
    }
}
