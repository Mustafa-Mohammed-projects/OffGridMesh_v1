package com.offgrid.mesh.crypto

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings

/** هوية الجهاز الكاملة: المعرّف + مفاتيح ML-DSA-87 (توقيع) و ML-KEM-1024 (تشفير ثابت). */
class DeviceIdentity(
    val id: ByteArray,            // 32 بايت = SHA-256
    var name: String,
    val dsaPub: ByteArray,
    val dsaPriv: ByteArray,
    val kemPub: ByteArray,
    val kemPriv: ByteArray,
) {
    val idHex: String get() = id.toHex()
    /** عرض مختصر مقروء: 4 مجموعات من 4 أحرف. */
    val shortId: String get() = idHex.take(16).chunked(4).joinToString("-").uppercase()
}

/**
 * معرّف فريد وثابت للجهاز بدون أي إذن حسّاس:
 *   SHA-256( ANDROID_ID | Build.FINGERPRINT | Build.HARDWARE | Build.BOARD | سر عشوائي مخزّن بالـ Keystore )
 * لا نستخدم IMEI أو الرقم التسلسلي (محظوران على التطبيقات العادية منذ Android 10).
 * السر العشوائي يضمن عدم التكرار حتى لو تطابقت بصمة العتاد بين جهازين من الطراز نفسه.
 */
class DeviceIdentityManager(
    private val context: Context,
    private val vault: VaultKeys,
    private val crypto: CryptoSuite,
) {
    private val prefs = context.getSharedPreferences("ogm_identity", Context.MODE_PRIVATE)

    @SuppressLint("HardwareIds")
    fun loadOrCreate(): DeviceIdentity {
        val stored = vault.getWrapped("identity_blob")
        val name = prefs.getString("name", null) ?: defaultName()
        if (stored != null) {
            val r = WireReader(stored)
            r.u8() // version
            return DeviceIdentity(r.bytes(64), name, r.bytes(), r.bytes(1 shl 16), r.bytes(), r.bytes(1 shl 16))
        }

        val secret = crypto.random(32)
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        val id = crypto.sha256(
            "OGM-ID-v1".toByteArray(),
            androidId.toByteArray(),
            Build.FINGERPRINT.toByteArray(),
            Build.HARDWARE.toByteArray(),
            Build.BOARD.toByteArray(),
            secret,
        )
        val dsa = crypto.sigKeyGen()
        val kem = crypto.kemKeyGen()
        val blob = WireWriter().u8(1).bytes(id).bytes(dsa.publicKey).bytes(dsa.privateKey)
            .bytes(kem.publicKey).bytes(kem.privateKey).toByteArray()
        vault.putWrapped("identity_blob", blob)
        prefs.edit().putString("name", name).apply()
        return DeviceIdentity(id, name, dsa.publicKey, dsa.privateKey, kem.publicKey, kem.privateKey)
    }

    fun saveName(identity: DeviceIdentity, newName: String) {
        val n = newName.trim().take(32).ifEmpty { defaultName() }
        identity.name = n
        prefs.edit().putString("name", n).apply()
    }

    private fun defaultName(): String =
        (Build.MODEL ?: "Device").filter { it.isLetterOrDigit() || it == ' ' || it == '-' }.take(24).ifBlank { "Device" }

    companion object {
        /** بصمة مفتاح التوقيع للمقارنة اليدوية بين المستخدمين (8 مجموعات). */
        fun fingerprint(crypto: CryptoSuite, dsaPub: ByteArray): String =
            crypto.sha256(dsaPub).toHex().take(32).chunked(4).joinToString(" ").uppercase()

        fun qrPayload(crypto: CryptoSuite, me: DeviceIdentity): String =
            "ogm://id?d=${me.idHex}&f=${crypto.sha256(me.dsaPub).toHex()}&n=" +
                java.net.URLEncoder.encode(me.name, "UTF-8")
    }
}
