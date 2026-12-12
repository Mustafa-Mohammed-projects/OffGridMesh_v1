package com.offgrid.mesh.crypto

import java.io.IOException

/**
 * مظروف موقّع ومشفّر من الطرف إلى الطرف (E2E). يمرّ عبر القفزات كما هو:
 * الجسور تتحقق من توقيع ML-DSA-87 وتُنقص TTL فقط، ولا تستطيع قراءة المحتوى.
 *
 * التوقيع يغطي كل الحقول عدا ttl (لأن الجسور تعدّله).
 */
class Envelope(
    val kind: Int,
    val msgId: ByteArray,          // 16
    val origin: ByteArray,         // 32
    val dest: ByteArray,           // 32 (أصفار في ANNOUNCE)
    var ttl: Int,
    val ts: Long,
    val kemCt: ByteArray,          // تغليف ML-KEM للمستلم (فارغ في ANNOUNCE)
    val nonce: ByteArray,          // 12
    val body: ByteArray,           // نص مشفّر AES-GCM (أو جسم الإعلان الصريح)
    val originDsaPub: ByteArray,
    var sig: ByteArray = ByteArray(0),
) {
    fun signedPart(): ByteArray = WireWriter().u8(kind).raw(msgId).raw(origin).raw(dest).i64(ts)
        .bytes(kemCt).raw(nonce).bytes(body).bytes(originDsaPub).toByteArray()

    fun aad(): ByteArray = WireWriter().u8(kind).raw(msgId).raw(origin).raw(dest).toByteArray()

    fun encode(): ByteArray = WireWriter().u8(VERSION).u8(kind).raw(msgId).raw(origin).raw(dest).u8(ttl).i64(ts)
        .bytes(kemCt).raw(nonce).bytes(body).bytes(originDsaPub).bytes(sig).toByteArray()

    val msgIdHex: String get() = msgId.toHex()
    val originHex: String get() = origin.toHex()
    val destHex: String get() = dest.toHex()

    companion object {
        const val VERSION = 1
        const val KIND_MSG = 1
        const val KIND_READ_ACK = 2
        const val KIND_ANNOUNCE = 3
        const val DEFAULT_TTL = 6
        const val MAX_SIZE = 64 * 1024
        val ZERO32 = ByteArray(32)

        fun decode(data: ByteArray): Envelope {
            if (data.size > MAX_SIZE) throw IOException("envelope too large")
            val r = WireReader(data)
            if (r.u8() != VERSION) throw IOException("unsupported version")
            val kind = r.u8()
            if (kind !in 1..3) throw IOException("bad kind")
            val msgId = r.raw(16); val origin = r.raw(32); val dest = r.raw(32)
            val ttl = r.u8(); val ts = r.i64()
            val kemCt = r.bytes(4096); val nonce = r.raw(12); val body = r.bytes(MAX_SIZE)
            val pub = r.bytes(4096); val sig = r.bytes(8192)
            return Envelope(kind, msgId, origin, dest, ttl, ts, kemCt, nonce, body, pub, sig)
        }

        /** تشفير رسالة لمستلم عبر مفتاح ML-KEM الثابت الخاص به، مفتاح جديد لكل رسالة. */
        fun seal(
            crypto: CryptoSuite, me: DeviceIdentity, kind: Int, destId: ByteArray,
            destKemPub: ByteArray, plaintext: ByteArray, ts: Long,
            msgId: ByteArray = crypto.random(16),
        ): Envelope {
            val enc = crypto.kemEncapsulate(destKemPub)
            val key = crypto.hkdf(enc.secret, msgId, "OGM1-e2e".toByteArray(), 32)
            val nonce = crypto.random(12)
            val env = Envelope(kind, msgId, me.id, destId, DEFAULT_TTL, ts, enc.ciphertext, nonce, ByteArray(0), me.dsaPub)
            val ct = crypto.seal(key, nonce, env.aad(), plaintext)
            val full = Envelope(kind, msgId, me.id, destId, DEFAULT_TTL, ts, enc.ciphertext, nonce, ct, me.dsaPub)
            full.sig = crypto.sign(me.dsaPriv, full.signedPart())
            return full
        }

        /** إعلان موقّع عن هويتي (اسم + مفتاح KEM) يُرسَل ويُغمر عبر الجسور. */
        fun announce(crypto: CryptoSuite, me: DeviceIdentity, ts: Long): Envelope {
            val body = WireWriter().str(me.name).bytes(me.kemPub).toByteArray()
            val env = Envelope(KIND_ANNOUNCE, crypto.random(16), me.id, ZERO32, DEFAULT_TTL, ts,
                ByteArray(0), ByteArray(12), body, me.dsaPub)
            env.sig = crypto.sign(me.dsaPriv, env.signedPart())
            return env
        }
    }

    fun verifySignature(crypto: CryptoSuite): Boolean = crypto.verify(originDsaPub, signedPart(), sig)

    fun open(crypto: CryptoSuite, me: DeviceIdentity): ByteArray {
        val secret = crypto.kemDecapsulate(me.kemPriv, kemCt)
        val key = crypto.hkdf(secret, msgId, "OGM1-e2e".toByteArray(), 32)
        return crypto.open(key, nonce, aad(), body)
    }
}

/** المحتوى المشفّر داخل المظروف. */
class MsgPayload(val sentAt: Long, val ephMode: Int, val ephSecs: Int, val text: String) {
    fun encode(): ByteArray = WireWriter().u8(1).i64(sentAt).u8(ephMode).i32(ephSecs).str(text).toByteArray()
    companion object {
        fun decode(b: ByteArray): MsgPayload {
            val r = WireReader(b); r.u8()
            return MsgPayload(r.i64(), r.u8(), r.i32(), String(r.bytes(32 * 1024), Charsets.UTF_8))
        }
    }
}

object Ephemeral {
    const val NONE = 0
    const val AFTER_SEND = 1
    const val AFTER_READ = 2
}
