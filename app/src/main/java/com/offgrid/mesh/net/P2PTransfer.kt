package com.offgrid.mesh.net

import com.offgrid.mesh.crypto.CryptoSuite
import com.offgrid.mesh.crypto.WireReader
import com.offgrid.mesh.crypto.WireWriter
import com.offgrid.mesh.crypto.toHex
import com.offgrid.mesh.data.AttachmentStore
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class TcpLink(private val socket: Socket) : Link {
    override val kind = LinkKind.TCP
    override val input: InputStream = socket.getInputStream()
    override val output: OutputStream = socket.getOutputStream()
    override val remoteLabel: String = socket.inetAddress?.hostAddress ?: "tcp"
    override var readTimeoutMs: Int
        get() = socket.soTimeout
        set(v) { socket.soTimeout = v }
    override fun close() { try { socket.close() } catch (_: Exception) {} }
}

/** خادم TCP يستقبل الاتصالات الواردة (LAN / Hotspot / Wi-Fi Direct) ويسلّمها للجلسات الآمنة. */
class P2PTransferServer(private val port: Int, private val onLink: (Link) -> Unit) {
    @Volatile private var server: ServerSocket? = null

    fun start() {
        if (server != null) return
        val ss = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) }
        server = ss
        thread(name = "p2p-server", isDaemon = true) {
            while (!ss.isClosed) {
                try {
                    val s = ss.accept().apply { tcpNoDelay = true; keepAlive = true }
                    onLink(TcpLink(s))
                } catch (_: Exception) { if (ss.isClosed) break }
            }
        }
    }

    fun stop() { try { server?.close() } catch (_: Exception) {}; server = null }
}

object P2PTransferClient {
    fun connect(host: String, port: Int, timeoutMs: Int = 6_000): Link {
        val s = Socket()
        s.tcpNoDelay = true; s.keepAlive = true
        s.connect(InetSocketAddress(host, port), timeoutMs)
        return TcpLink(s)
    }
}

// ============================================================================ نقل الملفات المقسّم

class FileOffer(
    val fileId: ByteArray, val msgId: ByteArray, val name: String, val mime: String,
    val size: Long, val sha256: ByteArray, val ephMode: Int, val ephSecs: Int, val sentAt: Long,
) {
    fun encode() = WireWriter().raw(fileId).raw(msgId).str(name).str(mime).i64(size).raw(sha256)
        .u8(ephMode).i32(ephSecs).i64(sentAt).toByteArray()

    companion object {
        fun decode(b: ByteArray): FileOffer {
            val r = WireReader(b)
            return FileOffer(r.raw(16), r.raw(16), r.str(256), r.str(128), r.i64(), r.raw(32), r.u8(), r.i32(), r.i64())
        }
    }
}

class Progress(val done: Long, val total: Long, val outgoing: Boolean)

interface FileCallbacks {
    fun onProgress(fileIdHex: String, p: Progress?)
    fun onIncoming(peerIdHex: String, offer: FileOffer, ok: Boolean)
    fun onOutgoingResult(msgIdHex: String, ok: Boolean)
}

/**
 * بروتوكول نقل الملفات فوق الجلسة الآمنة:
 *   OFFER → CHUNK×N (64KB، كل جزء إطار AES-256-GCM بـ Nonce فريد) → DONE → ACK
 * المستلم يتحقق من الحجم (≤100MB) ومن SHA-256 للملف كاملاً قبل القبول.
 */
class FileTransferManager(
    private val crypto: CryptoSuite,
    private val store: AttachmentStore,
    private val cb: FileCallbacks,
) {
    private class Incoming(val offer: FileOffer, val writer: AttachmentStore.ChunkWriter) {
        val md: MessageDigest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        var nextIndex = 0
    }

    private val incoming = ConcurrentHashMap<String, Incoming>()

    /** يُستدعى على خيط IO (يحجب حتى ينتهي الإرسال). */
    fun sendFile(s: SecureSession, offer: FileOffer) {
        val idHex = offer.fileId.toHex()
        try {
            s.sendEncrypted(FrameType.FILE_OFFER, offer.encode())
            var index = 0; var sent = 0L
            store.forEachChunk(offer.fileId) { chunk ->
                s.sendEncrypted(FrameType.FILE_CHUNK, WireWriter().raw(offer.fileId).i32(index++).bytes(chunk).toByteArray())
                sent += chunk.size
                cb.onProgress(idHex, Progress(sent, offer.size, true))
            }
            s.sendEncrypted(FrameType.FILE_DONE, offer.fileId)
        } catch (e: Exception) {
            cb.onProgress(idHex, null)
            cb.onOutgoingResult(offer.msgId.toHex(), false)
        }
    }

    /** يعالج إطارات الملفات الواردة (من خيط قراءة الجلسة). */
    fun handleFrame(s: SecureSession, type: Int, payload: ByteArray) {
        when (type) {
            FrameType.FILE_OFFER -> {
                val o = FileOffer.decode(payload)
                if (o.size < 0 || o.size > AttachmentStore.MAX_FILE) { reject(s, o.fileId); return }
                incoming[o.fileId.toHex()]?.writer?.abort()
                incoming[o.fileId.toHex()] = Incoming(o, store.writer(o.fileId))
                cb.onProgress(o.fileId.toHex(), Progress(0, o.size, false))
            }
            FrameType.FILE_CHUNK -> {
                val r = WireReader(payload)
                val id = r.raw(16).toHex(); val idx = r.i32(); val data = r.bytes(AttachmentStore.CHUNK + 16)
                val inc = incoming[id] ?: return
                if (idx != inc.nextIndex || inc.received + data.size > inc.offer.size) { fail(s, id, inc); return }
                inc.nextIndex++; inc.received += data.size
                inc.md.update(data); inc.writer.write(data)
                cb.onProgress(id, Progress(inc.received, inc.offer.size, false))
            }
            FrameType.FILE_DONE -> {
                val id = payload.toHex()
                val inc = incoming.remove(id) ?: return
                inc.writer.close()
                val ok = inc.received == inc.offer.size && MessageDigest.isEqual(inc.md.digest(), inc.offer.sha256)
                if (!ok) store.delete(id)
                cb.onProgress(id, null)
                cb.onIncoming(s.peerIdHex, inc.offer, ok)
                s.sendEncrypted(FrameType.FILE_ACK, WireWriter().raw(inc.offer.msgId).u8(if (ok) 1 else 0).toByteArray())
            }
            FrameType.FILE_ACK -> {
                val r = WireReader(payload)
                val msgId = r.raw(16).toHex(); val ok = r.u8() == 1
                cb.onOutgoingResult(msgId, ok)
            }
        }
    }

    private fun reject(s: SecureSession, fileId: ByteArray) {
        s.sendEncrypted(FrameType.FILE_ACK, WireWriter().raw(ByteArray(16)).u8(0).toByteArray())
    }

    private fun fail(s: SecureSession, id: String, inc: Incoming) {
        incoming.remove(id); inc.writer.abort(); cb.onProgress(id, null)
        s.sendEncrypted(FrameType.FILE_ACK, WireWriter().raw(inc.offer.msgId).u8(0).toByteArray())
    }
}
