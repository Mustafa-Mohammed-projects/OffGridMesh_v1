package com.offgrid.mesh.net

import com.offgrid.mesh.crypto.CryptoSuite
import com.offgrid.mesh.crypto.DeviceIdentity
import com.offgrid.mesh.crypto.WireReader
import com.offgrid.mesh.crypto.WireWriter
import com.offgrid.mesh.crypto.toHex
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.concurrent.thread

enum class LinkKind { TCP, BLE }

/** قناة بايتات مرتّبة وموثوقة (مقبس TCP أو GATT عبر BLE). */
interface Link {
    val kind: LinkKind
    val input: InputStream
    val output: OutputStream
    var readTimeoutMs: Int
    val remoteLabel: String
    fun close()
}

object FrameType {
    const val HELLO1 = 1
    const val HELLO2 = 2
    const val CONFIRM = 3
    const val ENVELOPE = 10
    const val FILE_OFFER = 12
    const val FILE_CHUNK = 13
    const val FILE_DONE = 14
    const val FILE_ACK = 15
}

interface TrustPolicy {
    /** يُستدعى بعد التحقق من توقيع المصافحة؛ false = رفض (مثلاً تغيّر المفتاح المثبّت). */
    fun check(id: ByteArray, name: String, dsaPub: ByteArray, kemPub: ByteArray): Boolean
}

interface SessionListener {
    /** false = جلسة مكررة مع نفس الجهاز، تُغلق. */
    fun onEstablished(s: SecureSession): Boolean
    fun onFrame(s: SecureSession, type: Int, payload: ByteArray)
    fun onClosed(s: SecureSession, reason: String?)
}

/**
 * جلسة آمنة بين جهازين:
 *  - مصافحة هجينة: ML-KEM-1024 + X25519، موقّعة بـ ML-DSA-87 من الطرفين.
 *  - اشتقاق المفاتيح بـ HKDF-SHA384 → مفتاح AES-256-GCM منفصل لكل اتجاه.
 *  - كل إطار مشفّر برقم تسلسلي صارم (counter) يُستخدم كـ Nonce فلا يتكرر أبداً ويُكشف أي إعادة/تلاعب.
 *  - الإطارات تُقسَّم تلقائياً إلى أجزاء صغيرة عند المرور عبر BLE (انظر BleLink).
 */
class SecureSession(
    val link: Link,
    private val me: DeviceIdentity,
    private val crypto: CryptoSuite,
    val initiator: Boolean,
    private val trust: TrustPolicy,
    private val listener: SessionListener,
) {
    lateinit var peerId: ByteArray
        private set
    lateinit var peerName: String
        private set
    lateinit var peerDsaPub: ByteArray
        private set
    lateinit var peerKemPub: ByteArray
        private set
    val peerIdHex: String get() = peerId.toHex()
    val initiatorHex: String get() = if (initiator) me.idHex else peerIdHex

    @Volatile private var closed = false
    private val din = DataInputStream(link.input)
    private val dout = DataOutputStream(link.output)
    private val sendLock = Any()

    private lateinit var sendKey: ByteArray
    private lateinit var recvKey: ByteArray
    private lateinit var sendIv: ByteArray
    private lateinit var recvIv: ByteArray
    private var sendCtr = 0L
    private var recvCtr = 0L

    fun start() {
        thread(name = "session-${link.remoteLabel}", isDaemon = true) {
            var reason: String? = null
            var established = false
            try {
                link.readTimeoutMs = 20_000
                val transcript = if (initiator) handshakeInitiator() else handshakeResponder()
                // تأكيد المفاتيح: كل طرف يثبت أنه اشتقّ المفتاح نفسه عبر تجزئة السجل
                if (initiator) { sendEncrypted(FrameType.CONFIRM, transcript); expectConfirm(transcript) }
                else { expectConfirm(transcript); sendEncrypted(FrameType.CONFIRM, transcript) }
                link.readTimeoutMs = 0
                if (!listener.onEstablished(this)) { reason = "duplicate"; return@thread }
                established = true
                while (!closed) {
                    val (type, payload) = readEncrypted()
                    listener.onFrame(this, type, payload)
                }
            } catch (e: Exception) {
                reason = e.message ?: e.javaClass.simpleName
            } finally {
                close()
                if (established || reason != null) listener.onClosed(this, reason)
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try { link.close() } catch (_: Exception) {}
    }

    val isOpen: Boolean get() = !closed

    // ---------------------------------------------------------------- handshake
    private fun parseHello(body: ByteArray, second: Boolean): Hello {
        val r = WireReader(body)
        val magic = r.raw(4)
        if (!magic.contentEquals(MAGIC)) throw IOException("bad magic")
        if (r.str(128) != crypto.id) throw IOException("crypto suite mismatch")
        val id = r.raw(32); val name = r.str(); val dsa = r.bytes(4096); val kem = r.bytes(4096)
        val x = r.raw(32)
        val kemField = r.bytes(4096)   // H1: مفتاح KEM المؤقت، H2: النص المغلَّف
        val nonce = r.raw(32)
        val sig = r.bytes(8192)
        val pre = body.copyOf(body.size - 4 - sig.size)
        return Hello(id, name, dsa, kem, x, kemField, nonce, sig, pre)
    }

    private fun buildPre(name: String, x: ByteArray, kemField: ByteArray, nonce: ByteArray): ByteArray =
        WireWriter().raw(MAGIC).str(crypto.id).raw(me.id).str(name).bytes(me.dsaPub).bytes(me.kemPub)
            .raw(x).bytes(kemField).raw(nonce).toByteArray()

    private fun adopt(h: Hello) {
        if (!crypto.verify(h.dsa, h.sigContext(), h.sig)) throw IOException("bad signature")
        if (!trust.check(h.id, h.name, h.dsa, h.kem)) throw IOException("untrusted peer")
        peerId = h.id; peerName = h.name; peerDsaPub = h.dsa; peerKemPub = h.kem
    }

    /** بادئة سياق التوقيع (تفصل H1 عن H2 وتربط H2 بتجزئة H1). */
    private var ctxPrefix: ByteArray = ByteArray(0)
    private fun Hello.sigContext(): ByteArray = ctxPrefix + pre

    private fun handshakeInitiator(): ByteArray {
        val x = crypto.x25519KeyGen(); val ek = crypto.kemKeyGen(); val nonceA = crypto.random(32)
        val pre1 = buildPre(me.name, x.publicKey, ek.publicKey, nonceA)
        val sig1 = crypto.sign(me.dsaPriv, "OGM1-H1".toByteArray() + pre1)
        val h1 = WireWriter().raw(pre1).bytes(sig1).toByteArray()
        writeFrame(FrameType.HELLO1, h1)

        val (t, body) = readFrame()
        if (t != FrameType.HELLO2) throw IOException("expected HELLO2")
        val h2 = parseHello(body, true)
        ctxPrefix = "OGM1-H2".toByteArray() + crypto.sha384(h1)
        adopt(h2)

        val ssKem = crypto.kemDecapsulate(ek.privateKey, h2.kemField)
        val ssX = crypto.x25519Agree(x.privateKey, h2.x)
        val transcript = crypto.sha384(h1, h2.pre)
        deriveKeys(ssKem + ssX, nonceA + h2.nonce, transcript, true)
        return transcript
    }

    private fun handshakeResponder(): ByteArray {
        val (t, h1) = readFrame()
        if (t != FrameType.HELLO1) throw IOException("expected HELLO1")
        val a = parseHello(h1, false)
        ctxPrefix = "OGM1-H1".toByteArray()
        adopt(a)

        val enc = crypto.kemEncapsulate(a.kemField)
        val x = crypto.x25519KeyGen(); val nonceB = crypto.random(32)
        val pre2 = buildPre(me.name, x.publicKey, enc.ciphertext, nonceB)
        val sig2 = crypto.sign(me.dsaPriv, "OGM1-H2".toByteArray() + crypto.sha384(h1) + pre2)
        writeFrame(FrameType.HELLO2, WireWriter().raw(pre2).bytes(sig2).toByteArray())

        val ssX = crypto.x25519Agree(x.privateKey, a.x)
        val transcript = crypto.sha384(h1, pre2)
        deriveKeys(enc.secret + ssX, a.nonce + nonceB, transcript, false)
        return transcript
    }

    private fun deriveKeys(ikm: ByteArray, salt: ByteArray, transcript: ByteArray, init: Boolean) {
        val okm = crypto.hkdf(ikm, salt, "OGM1-session".toByteArray() + transcript, 72)
        val a2b = okm.copyOfRange(0, 32); val b2a = okm.copyOfRange(32, 64)
        val ivA = okm.copyOfRange(64, 68); val ivB = okm.copyOfRange(68, 72)
        sendKey = if (init) a2b else b2a; recvKey = if (init) b2a else a2b
        sendIv = if (init) ivA else ivB;  recvIv = if (init) ivB else ivA
    }

    private fun expectConfirm(transcript: ByteArray) {
        val (t, p) = readEncrypted()
        if (t != FrameType.CONFIRM || !MessageDigest.isEqual(p, transcript)) throw IOException("key confirmation failed")
    }

    // ---------------------------------------------------------------- framing
    private fun writeFrame(type: Int, payload: ByteArray) = synchronized(sendLock) {
        dout.writeByte(type); dout.writeInt(payload.size); dout.write(payload); dout.flush()
    }

    private fun readFrame(): Pair<Int, ByteArray> {
        val type = din.readUnsignedByte()
        val len = din.readInt()
        if (len < 0 || len > MAX_FRAME) throw IOException("frame too large")
        val buf = ByteArray(len); din.readFully(buf)
        return type to buf
    }

    private fun nonce(iv: ByteArray, ctr: Long): ByteArray =
        ByteArray(12).also { System.arraycopy(iv, 0, it, 0, 4); for (i in 0..7) it[4 + i] = (ctr ushr (56 - 8 * i)).toByte() }

    /** إرسال إطار مشفّر. Nonce = IV(4) || counter(8) لا يتكرر لأن العداد يتزايد دائماً. */
    fun sendEncrypted(type: Int, payload: ByteArray) = synchronized(sendLock) {
        if (closed) throw IOException("closed")
        val ctr = sendCtr++
        val ct = crypto.seal(sendKey, nonce(sendIv, ctr), byteArrayOf(type.toByte()), payload)
        val body = WireWriter().i64(ctr).raw(ct).toByteArray()
        dout.writeByte(type); dout.writeInt(body.size); dout.write(body); dout.flush()
    }

    private fun readEncrypted(): Pair<Int, ByteArray> {
        val (type, body) = readFrame()
        if (body.size < 8 + 16) throw IOException("short frame")
        val r = WireReader(body)
        val ctr = r.i64()
        if (ctr != recvCtr) throw IOException("replay or reorder")
        val pt = crypto.open(recvKey, nonce(recvIv, ctr), byteArrayOf(type.toByte()), body.copyOfRange(8, body.size))
        recvCtr++
        return type to pt
    }

    private class Hello(
        val id: ByteArray, val name: String, val dsa: ByteArray, val kem: ByteArray,
        val x: ByteArray, val kemField: ByteArray, val nonce: ByteArray, val sig: ByteArray, val pre: ByteArray,
    )

    companion object {
        private val MAGIC = "OGM1".toByteArray()
        const val MAX_FRAME = 1 shl 20
    }
}
