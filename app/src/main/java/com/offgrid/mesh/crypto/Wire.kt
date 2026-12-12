package com.offgrid.mesh.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** كاتب ثنائي بسيط (Big-Endian) لبناء الحزم. */
class WireWriter {
    private val bos = ByteArrayOutputStream()
    private val out = DataOutputStream(bos)

    fun u8(v: Int) = apply { out.writeByte(v) }
    fun i32(v: Int) = apply { out.writeInt(v) }
    fun i64(v: Long) = apply { out.writeLong(v) }
    fun raw(b: ByteArray) = apply { out.write(b) }
    fun bytes(b: ByteArray) = apply { out.writeInt(b.size); out.write(b) }
    fun str(s: String) = bytes(s.toByteArray(Charsets.UTF_8))
    fun toByteArray(): ByteArray = bos.toByteArray()
}

/** قارئ ثنائي صارم: يرفض الأطوال غير المنطقية لمنع استنزاف الذاكرة من حزم خبيثة. */
class WireReader(data: ByteArray) {
    private val src = ByteArrayInputStream(data)
    private val inp = DataInputStream(src)

    fun u8(): Int = inp.readUnsignedByte()
    fun i32(): Int = inp.readInt()
    fun i64(): Long = inp.readLong()
    fun raw(n: Int): ByteArray {
        if (n < 0 || n > src.available()) throw IOException("bad length $n")
        return ByteArray(n).also { inp.readFully(it) }
    }
    fun bytes(max: Int = 1 shl 20): ByteArray {
        val n = inp.readInt()
        if (n < 0 || n > max || n > src.available()) throw IOException("bad length $n")
        return ByteArray(n).also { inp.readFully(it) }
    }
    fun str(max: Int = 256): String = String(bytes(max), Charsets.UTF_8)
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "odd hex" }
    return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
