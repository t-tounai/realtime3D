package com.ttounai.realtime3d

import kotlin.math.abs

/** 組になった目印をたどり、同じ点を見ているコマをまとめる。 */
class TrackMaker(private val features: Array<Features>) {
    private val n = features.size
    private val start = IntArray(n + 1)
    private val parent: IntArray
    /** まとまりごとの目印の番号。1つだけのときは null */
    private val members: Array<IntArray?>

    init {
        for (i in 0 until n) start[i + 1] = start[i] + features[i].count
        parent = IntArray(start[n]) { it }
        members = arrayOfNulls(start[n])
    }

    /** コマ a の i 番と、コマ b の j 番の目印は同じ点。確かな組から順に呼ぶ。 */
    fun join(a: Int, i: Int, b: Int, j: Int) {
        val one = root(idOf(a, i))
        val two = root(idOf(b, j))
        if (one == two) return
        val left = members[one] ?: intArrayOf(one)
        val right = members[two] ?: intArrayOf(two)
        // 1つのコマの2か所が同じ点になるなら、どちらかが間違い。先に決まったほうを残す
        for (p in left) for (q in right) if (frameOf(p) == frameOf(q)) return
        parent[two] = one
        members[one] = left + right
        members[two] = null
    }

    /** まとまりごとに、(コマ, 目印の番号) の並びを返す。 */
    fun tracks(): List<List<IntArray>> {
        return members.filterNotNull().map { list ->
            list.map { id -> intArrayOf(frameOf(id), id - start[frameOf(id)]) }
        }
    }

    /** 同じ点に向き違いで登録された目印は、先のほうにまとめる。 */
    private fun idOf(f: Int, i: Int): Int {
        val list = features[f]
        val same = i > 0 && abs(list.x[i] - list.x[i - 1]) < 0.01f && abs(list.y[i] - list.y[i - 1]) < 0.01f
        return start[f] + (if (same) i - 1 else i)
    }

    private fun frameOf(id: Int): Int {
        var low = 0
        var high = n
        while (high - low > 1) {
            val middle = (low + high) / 2
            if (start[middle] <= id) low = middle else high = middle
        }
        return low
    }

    private fun root(start: Int): Int {
        var k = start
        while (parent[k] != k) {
            parent[k] = parent[parent[k]]
            k = parent[k]
        }
        return k
    }
}
