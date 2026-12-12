package com.offgrid.mesh.crypto

import org.bouncycastle.crypto.digests.SHA384Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.ParametersWithRandom
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyPairGenerator
import org.bouncycastle.pqc.crypto.mldsa.MLDSAParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSAPublicKeyParameters
import org.bouncycastle.pqc.crypto.mldsa.MLDSASigner
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class KeyPairBytes(val publicKey: ByteArray, val privateKey: ByteArray)
class Encapsulated(val ciphertext: ByteArray, val secret: ByteArray)

/**
 * واجهة موحّدة قابلة للترقية (Crypto-Agility): أي مجموعة خوارزميات جديدة تُنفَّذ كـ CryptoSuite
 * وتُسجَّل بمعرّفها [id] الذي يُرسل في المصافحة.
 */
interface CryptoSuite {
    val id: String
    fun random(n: Int): ByteArray

    fun kemKeyGen(): KeyPairBytes
    fun kemEncapsulate(publicKey: ByteArray): Encapsulated
    fun kemDecapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray

    fun sigKeyGen(): KeyPairBytes
    fun sign(privateKey: ByteArray, message: ByteArray): ByteArray
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean

    fun x25519KeyGen(): KeyPairBytes
    fun x25519Agree(privateKey: ByteArray, peerPublic: ByteArray): ByteArray

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray

    fun sha256(vararg parts: ByteArray): ByteArray
    fun sha384(vararg parts: ByteArray): ByteArray
}

/**
 * التنفيذ: ML-KEM-1024 (FIPS 203) + X25519 هجيناً، ML-DSA-87 (FIPS 204)، AES-256-GCM، HKDF-SHA384.
 * يستخدم الـ lightweight API في Bouncy Castle فلا يتعارض مع مزوّد BC الداخلي في أندرويد.
 */
class PostQuantumCryptoEngine : CryptoSuite {
    override val id = "ML-KEM-1024+X25519/ML-DSA-87/AES-256-GCM/HKDF-SHA384"

    private val rng = SecureRandom()
    private val kemParams = MLKEMParameters.ml_kem_1024
    private val dsaParams = MLDSAParameters.ml_dsa_87

    override fun random(n: Int) = ByteArray(n).also { rng.nextBytes(it) }

    // ---------------- ML-KEM-1024 ----------------
    override fun kemKeyGen(): KeyPairBytes {
        val gen = MLKEMKeyPairGenerator()
        gen.init(MLKEMKeyGenerationParameters(rng, kemParams))
        val kp = gen.generateKeyPair()
        return KeyPairBytes(
            (kp.public as MLKEMPublicKeyParameters).encoded,
            (kp.private as MLKEMPrivateKeyParameters).encoded
        )
    }

    override fun kemEncapsulate(publicKey: ByteArray): Encapsulated {
        val pub = MLKEMPublicKeyParameters(kemParams, publicKey)
        val enc = MLKEMGenerator(rng).generateEncapsulated(pub)
        return Encapsulated(enc.encapsulation, enc.secret)
    }

    override fun kemDecapsulate(privateKey: ByteArray, ciphertext: ByteArray): ByteArray {
        val priv = MLKEMPrivateKeyParameters(kemParams, privateKey)
        return MLKEMExtractor(priv).extractSecret(ciphertext)
    }

    // ---------------- ML-DSA-87 ----------------
    override fun sigKeyGen(): KeyPairBytes {
        val gen = MLDSAKeyPairGenerator()
        gen.init(MLDSAKeyGenerationParameters(rng, dsaParams))
        val kp = gen.generateKeyPair()
        return KeyPairBytes(
            (kp.public as MLDSAPublicKeyParameters).encoded,
            (kp.private as MLDSAPrivateKeyParameters).encoded
        )
    }

    override fun sign(privateKey: ByteArray, message: ByteArray): ByteArray {
        val signer = MLDSASigner()
        signer.init(true, ParametersWithRandom(MLDSAPrivateKeyParameters(dsaParams, privateKey), rng))
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        val signer = MLDSASigner()
        signer.init(false, MLDSAPublicKeyParameters(dsaParams, publicKey))
        signer.update(message, 0, message.size)
        signer.verifySignature(signature)
    } catch (e: Exception) {
        false
    }

    // ---------------- X25519 ----------------
    override fun x25519KeyGen(): KeyPairBytes {
        val priv = X25519PrivateKeyParameters(rng)
        return KeyPairBytes(priv.generatePublicKey().encoded, priv.encoded)
    }

    override fun x25519Agree(privateKey: ByteArray, peerPublic: ByteArray): ByteArray {
        val out = ByteArray(32)
        X25519PrivateKeyParameters(privateKey, 0).generateSecret(X25519PublicKeyParameters(peerPublic, 0), out, 0)
        return out
    }

    // ---------------- HKDF / AEAD / Hash ----------------
    override fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA384Digest())
        g.init(HKDFParameters(ikm, salt, info))
        return ByteArray(length).also { g.generateBytes(it, 0, length) }
    }

    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(plaintext)
    }

    /** يرمي استثناء عند فشل التحقق من الوسم (أي تلاعب). */
    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad)
        return c.doFinal(ciphertext)
    }

    override fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    override fun sha384(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-384")
        parts.forEach { md.update(it) }
        return md.digest()
    }
}
