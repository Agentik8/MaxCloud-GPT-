package com.agentik8.maxcloud.max

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Бинарный протокол WebSocket web.max.ru (с 19.11.2026; раньше был JSON).
 *
 * Кадр: 10 байт заголовка + тело в MessagePack:
 *   [0] ver (10)  [1] cmd  [2..3] seq (int16, BE)  [4..5] opcode (int16, BE)
 *   [6] фактор LZ4 (0 — без сжатия; иначе размер распакованного = длина * фактор)
 *   [7..9] длина тела (uint24, BE)
 * 64-битные числа передаются расширением MessagePack type 1 (внутри — обычное целое).
 */
class Frame(val cmd: Int, val seq: Int, val opcode: Int, val payload: JSONObject?)

object Codec {
    private const val PROTO_VERSION = 10
    private const val HEADER_LEN = 10

    fun encodeFrame(cmd: Int, seq: Int, opcode: Int, payload: JSONObject?): ByteArray {
        val body = if (payload == null) ByteArray(0) else MsgPackWriter().apply { write(payload) }.toByteArray()
        if (body.size > 0xFFFFFF) throw IOException("Слишком большое тело запроса")
        val out = ByteArray(HEADER_LEN + body.size)
        out[0] = PROTO_VERSION.toByte()
        out[1] = cmd.toByte()
        out[2] = (seq shr 8).toByte()
        out[3] = seq.toByte()
        out[4] = (opcode shr 8).toByte()
        out[5] = opcode.toByte()
        out[6] = 0
        out[7] = (body.size shr 16).toByte()
        out[8] = (body.size shr 8).toByte()
        out[9] = body.size.toByte()
        System.arraycopy(body, 0, out, HEADER_LEN, body.size)
        return out
    }

    fun decodeFrame(data: ByteArray): Frame {
        if (data.size < HEADER_LEN) throw IOException("Короткий кадр: ${data.size} байт")
        val cmd = data[1].toInt() and 0xFF
        val seq = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val opcode = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val factor = data[6].toInt() and 0xFF
        val len = ((data[7].toInt() and 0xFF) shl 16) or ((data[8].toInt() and 0xFF) shl 8) or
            (data[9].toInt() and 0xFF)
        if (len == 0) return Frame(cmd, seq, opcode, null)
        if (data.size < HEADER_LEN + len) throw IOException("Неполный кадр")
        var body = data.copyOfRange(HEADER_LEN, HEADER_LEN + len)
        if (factor > 0) body = Lz4.decompress(body, len * factor)
        val value = MsgPackReader(body).read()
        return Frame(cmd, seq, opcode, value as? JSONObject)
    }
}

object Lz4 {
    /** Распаковка «сырого» LZ4-блока без префикса размера. */
    fun decompress(src: ByteArray, outSize: Int): ByteArray {
        val dst = ByteArray(outSize)
        var s = 0
        var d = 0
        while (s < src.size) {
            val token = src[s++].toInt() and 0xFF
            var literal = token ushr 4
            if (literal == 15) {
                while (s < src.size) {
                    val b = src[s++].toInt() and 0xFF
                    literal += b
                    if (b != 255) break
                }
            }
            if (literal > 0) {
                if (s + literal > src.size || d + literal > outSize) throw IOException("LZ4: литерал вне границ")
                System.arraycopy(src, s, dst, d, literal)
                s += literal
                d += literal
            }
            if (s >= src.size) break
            if (s + 1 >= src.size) throw IOException("LZ4: неполное смещение")
            val offset = (src[s].toInt() and 0xFF) or ((src[s + 1].toInt() and 0xFF) shl 8)
            s += 2
            if (offset == 0) throw IOException("LZ4: нулевое смещение")
            var matchLen = token and 0x0F
            if (matchLen == 15) {
                while (s < src.size) {
                    val b = src[s++].toInt() and 0xFF
                    matchLen += b
                    if (b != 255) break
                }
            }
            matchLen += 4
            var m = d - offset
            if (m < 0 || d + matchLen > outSize) throw IOException("LZ4: совпадение вне границ")
            for (i in 0 until matchLen) dst[d++] = dst[m++]
        }
        return dst.copyOf(d)
    }
}

class MsgPackReader(private val b: ByteArray) {
    private var p = 0

    private fun u8() = b[p++].toInt() and 0xFF
    private fun u16() = (u8() shl 8) or u8()
    private fun i32(): Int = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
    private fun u32(): Long = i32().toLong() and 0xFFFFFFFFL
    private fun i64(): Long = (u32() shl 32) or u32()

    fun read(): Any {
        val t = u8()
        return when {
            t <= 0x7F -> t.toLong()
            t in 0x80..0x8F -> map(t and 0x0F)
            t in 0x90..0x9F -> array(t and 0x0F)
            t in 0xA0..0xBF -> str(t and 0x1F)
            t >= 0xE0 -> (t - 256).toLong()
            else -> when (t) {
                0xC0 -> JSONObject.NULL
                0xC2 -> false
                0xC3 -> true
                0xC4 -> bin(u8())
                0xC5 -> bin(u16())
                0xC6 -> bin(i32())
                0xC7 -> ext(u8())
                0xC8 -> ext(u16())
                0xC9 -> ext(i32())
                0xCA -> java.lang.Float.intBitsToFloat(i32()).toDouble()
                0xCB -> java.lang.Double.longBitsToDouble(i64())
                0xCC -> u8().toLong()
                0xCD -> u16().toLong()
                0xCE -> u32()
                0xCF -> i64()
                0xD0 -> b[p++].toLong()
                0xD1 -> u16().toShort().toLong()
                0xD2 -> i32().toLong()
                0xD3 -> i64()
                0xD4 -> ext(1)
                0xD5 -> ext(2)
                0xD6 -> ext(4)
                0xD7 -> ext(8)
                0xD8 -> ext(16)
                0xD9 -> str(u8())
                0xDA -> str(u16())
                0xDB -> str(i32())
                0xDC -> array(u16())
                0xDD -> array(i32())
                0xDE -> map(u16())
                0xDF -> map(i32())
                else -> throw IOException("MessagePack: неизвестный тип 0x${t.toString(16)}")
            }
        }
    }

    private fun str(n: Int): String {
        val s = String(b, p, n, Charsets.UTF_8)
        p += n
        return s
    }

    private fun bin(n: Int): String {
        val sb = StringBuilder()
        for (i in 0 until n) sb.append(String.format("%02x", b[p + i].toInt() and 0xFF))
        p += n
        return sb.toString()
    }

    private fun ext(n: Int): Any {
        val type = b[p++].toInt()
        val data = b.copyOfRange(p, p + n)
        p += n
        return if (type == 1) MsgPackReader(data).read() else JSONObject.NULL
    }

    private fun array(n: Int): JSONArray {
        val arr = JSONArray()
        for (i in 0 until n) arr.put(read())
        return arr
    }

    private fun map(n: Int): JSONObject {
        val obj = JSONObject()
        for (i in 0 until n) {
            val key = read().toString()
            obj.put(key, read())
        }
        return obj
    }
}

class MsgPackWriter {
    private val out = ByteArrayOutputStream()

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun w(v: Int) = out.write(v)
    private fun w16(v: Int) {
        w(v shr 8)
        w(v)
    }

    private fun w32(v: Int) {
        w(v shr 24)
        w(v shr 16)
        w(v shr 8)
        w(v)
    }

    private fun w64(v: Long) {
        w32((v shr 32).toInt())
        w32(v.toInt())
    }

    fun write(v: Any?) {
        when {
            v == null || v === JSONObject.NULL -> w(0xC0)
            v is Boolean -> w(if (v) 0xC3 else 0xC2)
            v is Int -> writeLong(v.toLong())
            v is Long -> writeLong(v)
            v is Double -> {
                w(0xCB)
                w64(java.lang.Double.doubleToLongBits(v))
            }
            v is Float -> {
                w(0xCB)
                w64(java.lang.Double.doubleToLongBits(v.toDouble()))
            }
            v is String -> writeStr(v)
            v is JSONObject -> {
                val n = v.length()
                when {
                    n < 16 -> w(0x80 or n)
                    n < 65536 -> {
                        w(0xDE)
                        w16(n)
                    }
                    else -> {
                        w(0xDF)
                        w32(n)
                    }
                }
                val keys = v.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    writeStr(k)
                    write(v.opt(k))
                }
            }
            v is JSONArray -> {
                val n = v.length()
                when {
                    n < 16 -> w(0x90 or n)
                    n < 65536 -> {
                        w(0xDC)
                        w16(n)
                    }
                    else -> {
                        w(0xDD)
                        w32(n)
                    }
                }
                for (i in 0 until n) write(v.opt(i))
            }
            else -> writeStr(v.toString())
        }
    }

    private fun writeLong(l: Long) {
        when {
            l in 0..127 -> w(l.toInt())
            l in -32..-1 -> w(l.toInt() and 0xFF)
            l >= Int.MIN_VALUE && l <= Int.MAX_VALUE -> {
                w(0xD2)
                w32(l.toInt())
            }
            else -> {
                // int64 — расширением type 1 с вложенным int64, как в web.max.ru
                w(0xC7)
                w(9)
                w(1)
                w(0xD3)
                w64(l)
            }
        }
    }

    private fun writeStr(s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val n = bytes.size
        when {
            n < 32 -> w(0xA0 or n)
            n < 256 -> {
                w(0xD9)
                w(n)
            }
            n < 65536 -> {
                w(0xDA)
                w16(n)
            }
            else -> {
                w(0xDB)
                w32(n)
            }
        }
        out.write(bytes, 0, n)
    }
}
