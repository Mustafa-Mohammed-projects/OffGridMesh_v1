package com.offgrid.mesh.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.offgrid.mesh.crypto.CryptoSuite
import com.offgrid.mesh.crypto.VaultKeys
import com.offgrid.mesh.crypto.toHex
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class FileTooLargeException : IOException("file exceeds limit")

/**
 * مخزن المرفقات المشفّر: كل ملف يُحفظ في filesDir الخاص بالتطبيق على شكل أجزاء 64KB،
 * كل جزء AES-256-GCM بمفتاح مشتق خاص بالملف و Nonce = عداد. لا نسخ غير مشفّرة تُترك خارج الذاكرة
 * إلا عند "فتح" الملف: يُفك تشفيره مؤقتاً في cacheDir الخاص ويُمسح عند الإغلاق/التشغيل التالي/انتهاء المؤقّت.
 */
class AttachmentStore(context: Context, private val vault: VaultKeys, private val crypto: CryptoSuite) {
    private val dir = File(context.filesDir, "att").apply { mkdirs() }
    private val openDir = File(context.cacheDir, "open").apply { mkdirs() }

    class Imported(val fileId: ByteArray, val size: Long, val sha256: ByteArray, val name: String, val mime: String)

    fun fileOf(idHex: String) = File(dir, "$idHex.enc")

    private fun nonce(ctr: Long) = ByteArray(12).also { for (i in 0..7) it[4 + i] = (ctr ushr (56 - 8 * i)).toByte() }

    inner class ChunkWriter(private val fileId: ByteArray) {
        private val file = fileOf(fileId.toHex())
        private val out = DataOutputStream(file.outputStream().buffered())
        private val key = vault.attachmentKey(fileId)
        private var ctr = 0L
        fun write(plain: ByteArray) {
            val ct = crypto.seal(key, nonce(ctr++), fileId, plain)
            out.writeInt(ct.size); out.write(ct)
        }
        fun close() = out.close()
        fun abort() { try { out.close() } catch (_: Exception) {}; file.delete() }
    }

    fun writer(fileId: ByteArray) = ChunkWriter(fileId)

    fun forEachChunk(fileId: ByteArray, action: (ByteArray) -> Unit) {
        val key = vault.attachmentKey(fileId)
        DataInputStream(fileOf(fileId.toHex()).inputStream().buffered()).use { inp ->
            var ctr = 0L
            while (inp.available() > 0) {
                val len = inp.readInt()
                if (len < 16 || len > CHUNK + 64) throw IOException("corrupt attachment")
                val ct = ByteArray(len); inp.readFully(ct)
                action(crypto.open(key, nonce(ctr++), fileId, ct))
            }
        }
    }

    fun querySize(resolver: ContentResolver, uri: Uri): Long? =
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }

    /** يستورد ملفاً مختاراً إلى المخزن المشفّر مع حساب SHA-256، ويرفض ما يتجاوز 100MB. */
    fun importUri(resolver: ContentResolver, uri: Uri): Imported {
        var name = "file"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) name = it.getString(0)
        }
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        querySize(resolver, uri)?.let { if (it > MAX_FILE) throw FileTooLargeException() }

        val fileId = crypto.random(16)
        val w = writer(fileId)
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            resolver.openInputStream(uri)!!.use { ins ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    var n = 0
                    while (n < CHUNK) { val r = ins.read(buf, n, CHUNK - n); if (r < 0) break; n += r }
                    if (n == 0) break
                    total += n
                    if (total > MAX_FILE) throw FileTooLargeException()
                    md.update(buf, 0, n)
                    w.write(buf.copyOf(n))
                    if (n < CHUNK) break
                }
            }
            w.close()
        } catch (e: Exception) { w.abort(); throw e }
        return Imported(fileId, total, md.digest(), name.take(120), mime)
    }

    /** فك التشفير إلى ملف مؤقت خاص (cacheDir) لفتحه عبر FileProvider. */
    fun decryptToCache(idHex: String, fileId: ByteArray, name: String): File {
        val safe = name.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").ifEmpty { "file" }
        val out = File(openDir, "$idHex-$safe")
        out.outputStream().buffered().use { o -> forEachChunk(fileId) { o.write(it) } }
        return out
    }

    fun readAll(fileId: ByteArray): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        forEachChunk(fileId) { bos.write(it) }
        return bos.toByteArray()
    }

    fun delete(idHex: String) { fileOf(idHex).delete(); openDir.listFiles()?.filter { it.name.startsWith(idHex) }?.forEach { it.delete() } }
    fun clearCache() { openDir.listFiles()?.forEach { it.delete() } }

    companion object {
        const val CHUNK = 64 * 1024
        const val MAX_FILE = 100L * 1024 * 1024
    }
}
