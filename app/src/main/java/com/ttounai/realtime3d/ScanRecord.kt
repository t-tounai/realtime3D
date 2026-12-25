package com.ttounai.realtime3d

import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 記録の生データを1つのzipにまとめる。合成の改良前後を、同じ記録で比べるために使う。
 *
 * meta.json  : 場所、アプリの版、各コマの位置とカメラの値
 * NNN.jpg    : カメラ画像(回転前の向き)
 * NNN.near   : AIの奥行き 512x384。13ビットの値を、左隣との差で2バイトずつ(下位が先)
 * NNN.ref    : ARCoreの奥行き 128x96。mm単位で2バイトずつ(下位が先)
 */
class ScanRecord(private val file: File, private val header: String) {
    private val zip = ZipOutputStream(file.outputStream().buffered())
    private val list = ArrayList<String>()

    /** extra: そのコマの追加情報(JSONの項目) */
    fun add(frame: ScanFrame, jpeg: ByteArray, extra: String) {
        val name = "%03d".format(Locale.US, list.size)
        // JPEGは圧縮済みなので、時間をかけて圧縮し直さない
        zip.setLevel(0)
        entry("$name.jpg", jpeg)
        zip.setLevel(5)

        val near = ByteArray(ScanFrame.WIDTH * ScanFrame.HEIGHT * 2)
        for (y in 0 until ScanFrame.HEIGHT) {
            var last = 0
            for (x in 0 until ScanFrame.WIDTH) {
                val i = y * ScanFrame.WIDTH + x
                val value = frame.nearCode(i) shr 3
                put(near, i, value - last)
                last = value
            }
        }
        entry("$name.near", near)

        val reference = ByteArray(frame.reference.size * 2)
        for (i in frame.reference.indices) {
            put(reference, i, (frame.reference[i] * 1000 + 0.5f).toInt().coerceIn(0, 65535))
        }
        entry("$name.ref", reference)

        list.add(
            "{\"name\":\"$name\",\"pose\":[${frame.pose.joinToString(",")}]," +
                "\"focal\":[${frame.focalX},${frame.focalY}],\"center\":[${frame.centerX},${frame.centerY}]," +
                "\"nearLow\":${frame.nearLow},\"nearStep\":${frame.nearStep * 8}," +
                "\"sharpness\":${frame.sharpness},$extra}"
        )
    }

    fun finish() {
        val text = "{$header,\n\"width\":${ScanFrame.WIDTH},\"height\":${ScanFrame.HEIGHT}," +
            "\"refWidth\":${ScanFrame.REF_WIDTH},\"refHeight\":${ScanFrame.REF_HEIGHT}," +
            "\n\"frames\":[\n${list.joinToString(",\n")}\n]}\n"
        entry("meta.json", text.toByteArray())
        zip.close()
    }

    /** 記録をやめたとき。作りかけのファイルを消す。 */
    fun cancel() {
        try {
            zip.close()
        } catch (e: Exception) {
            // 1コマも入っていないと閉じるときに失敗するが、消すので問題ない
        }
        file.delete()
    }

    private fun put(out: ByteArray, index: Int, value: Int) {
        out[index * 2] = value.toByte()
        out[index * 2 + 1] = (value shr 8).toByte()
    }

    private fun entry(name: String, data: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(data)
        zip.closeEntry()
    }
}
