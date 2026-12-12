package com.offgrid.mesh.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * خزنة المفاتيح: مفتاح AES-256 غير قابل للتصدير داخل Android Keystore (مدعوم بالعتاد/StrongBox إن وُجد)
 * يغلّف (wrap) مفتاح قاعدة البيانات ومفاتيح الهوية. لا تُخزَّن أي أسرار بصيغة صريحة على القرص.
 */
class VaultKeys(context: Context, private val crypto: CryptoSuite) {
    private val prefs = context.getSharedPreferences("ogm_vault", Context.MODE_PRIVATE)
    private val rng = SecureRandom()

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }

        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(
            ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .apply { if (strongBox) setIsStrongBoxBacked(true) }
            .build()

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        return try {
            gen.init(spec(true)); gen.generateKey()
        } catch (e: Exception) {
            gen.init(spec(false)); gen.generateKey()
        }
    }

    /** blob = iv(12) || ciphertext. */
    fun wrap(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return c.iv + c.doFinal(plain)
    }

    fun unwrap(blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return c.doFinal(blob, 12, blob.size - 12)
    }

    fun putWrapped(name: String, plain: ByteArray) {
        prefs.edit().putString(name, Base64.encodeToString(wrap(plain), Base64.NO_WRAP)).apply()
    }

    fun getWrapped(name: String): ByteArray? =
        prefs.getString(name, null)?.let { unwrap(Base64.decode(it, Base64.NO_WRAP)) }

    /** مفتاح التخزين الرئيسي (32 بايت عشوائية) محمي بمفتاح Keystore. */
    val storageKey: ByteArray by lazy {
        getWrapped("storage_key") ?: ByteArray(32).also { rng.nextBytes(it); putWrapped("storage_key", it) }
    }

    /** تشفير حقول قاعدة البيانات: nonce عشوائي 96-بت لكل حقل + AAD يربط الحقل بسياقه. */
    fun encryptField(plain: ByteArray, context: String): ByteArray {
        val nonce = ByteArray(12).also { rng.nextBytes(it) }
        val key = crypto.hkdf(storageKey, ByteArray(0), "OGM-field".toByteArray(), 32)
        return nonce + crypto.seal(key, nonce, context.toByteArray(), plain)
    }

    fun decryptField(blob: ByteArray, context: String): ByteArray {
        val key = crypto.hkdf(storageKey, ByteArray(0), "OGM-field".toByteArray(), 32)
        return crypto.open(key, blob.copyOfRange(0, 12), context.toByteArray(), blob.copyOfRange(12, blob.size))
    }

    fun encryptText(s: String, context: String) = encryptField(s.toByteArray(Charsets.UTF_8), context)
    fun decryptText(b: ByteArray, context: String) = String(decryptField(b, context), Charsets.UTF_8)

    /** مفتاح مستقل لكل مرفق: HKDF(storageKey, fileId). */
    fun attachmentKey(fileId: ByteArray): ByteArray =
        crypto.hkdf(storageKey, fileId, "OGM-attachment".toByteArray(), 32)

    companion object {
        private const val ALIAS = "ogm_master_v1"
    }
}
