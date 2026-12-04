package com.rensa.tracker

import android.content.Context
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.Digest
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.SecureRandom

/** Device identity, compatible with the Python core's X25519 + Ed25519 scheme. */
class Identity private constructor(
    val deviceId: String,
    val name: String,
    val xPriv: ByteArray,
    val edPriv: ByteArray,
) {
    companion object {
        /** Stable secret used to derive the cross-network relay topic. */
        fun relaySecret(ctx: Context): String {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = p.getString("relay_secret", null)
            if (stored != null) return stored
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val value = b64e(bytes)
            p.edit().putString("relay_secret", value).apply()
            return value
        }

        /** Short pairing code shown next to the QR; safe to include in the QR. */
        fun pairingPin(ctx: Context): String {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = p.getString("pair_pin", null)
            if (stored != null) return stored
            val digits = (0..5).map { ('0'.code + SecureRandom().nextInt(10)).toChar() }.joinToString("")
            p.edit().putString("pair_pin", digits).apply()
            return digits
        }

        /** For deterministic interop tests only. */
        fun fromRaw(deviceId: String, name: String, xPriv: ByteArray, edPriv: ByteArray): Identity =
            Identity(deviceId, name, xPriv, edPriv)

        private const val PREFS = "rensa_identity"
        private val RANDOM = SecureRandom()

        fun load(ctx: Context): Identity {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val id = p.getString("device_id", null)
            if (id != null) return Identity(
                id, p.getString("name", "phone") ?: "phone",
                b64d(p.getString("x_priv", "")!!),
                b64d(p.getString("ed_priv", "")!!),
            )
            val x = ByteArray(32).also { RANDOM.nextBytes(it) }
            val gen = Ed25519KeyPairGenerator().apply {
                init(Ed25519KeyGenerationParameters(RANDOM))
            }
            val kp = gen.generateKeyPair()
            val ed = (kp.private as Ed25519PrivateKeyParameters).encoded
            val pub = (kp.public as Ed25519PublicKeyParameters).encoded
            val deviceId = sha256(pub).take(16)
            val created = Identity(deviceId, "phone", x, ed)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("device_id", deviceId).putString("name", "phone")
                .putString("x_priv", b64e(x)).putString("ed_priv", b64e(ed)).apply()
            return created
        }

        fun b64e(b: ByteArray) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        fun b64d(s: String) = java.util.Base64.getUrlDecoder().decode(s)
        fun sha256Bytes(b: ByteArray): ByteArray {
            val d = SHA256Digest(); d.update(b, 0, b.size)
            return ByteArray(d.digestSize).also { d.doFinal(it, 0) }
        }
        fun sha256(b: ByteArray): String = sha256Bytes(b).joinToString("") { "%02x".format(it) }
    }

    val xPub: ByteArray
        get() = X25519PrivateKeyParameters(xPriv, 0).generatePublicKey().encoded
    val xPubB64 get() = b64e(xPub)
    val edPub: ByteArray
        get() = Ed25519PrivateKeyParameters(edPriv, 0).generatePublicKey().encoded
    val edPubB64 get() = b64e(edPub)

    fun qrPayload(addr: String, port: Int, pin: String = "", relay: String = ""): String =
        """{"v":1,"name":"$name","device_id":"$deviceId","x_pub":"$xPubB64","ed_pub":"$edPubB64","addr":"$addr","port":$port${if (pin.isNotBlank()) ",\"pin\":\"$pin\"" else ""}${if (relay.isNotBlank()) ",\"relay\":\"$relay\"" else ""}}"""

    private fun shared(peerXPubB64: String): ByteArray {
        val priv = X25519PrivateKeyParameters(xPriv, 0)
        val pub = X25519PublicKeyParameters(b64d(peerXPubB64), 0)
        val agreement = X25519Agreement().apply { init(priv) }
        val out = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(pub, out, 0)
        return out
    }

    fun pinFor(peerXPubB64: String): String {
        val digest = hmacSha256(shared(peerXPubB64), "rensa-pairing-pin-v1".toByteArray())
        return "%06d".format((digest.copyOfRange(0, 8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) } and 0x7fffffffffffffff) % 1_000_000)
    }

    fun deriveKey(peerXPubB64: String, salt: ByteArray): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA256Digest() as Digest)
        hkdf.init(HKDFParameters(shared(peerXPubB64), salt, "rensa-sync-key-v1".toByteArray()))
        return ByteArray(32).also { hkdf.generateBytes(it, 0, 32) }
    }

    fun sign(message: ByteArray): ByteArray =
        Ed25519Signer().apply { init(true, Ed25519PrivateKeyParameters(edPriv, 0)); update(message, 0, message.size) }
            .generateSignature()

    fun verify(edPubB64: String, message: ByteArray, sig: ByteArray): Boolean = try {
        Ed25519Signer().apply {
            init(false, Ed25519PublicKeyParameters(b64d(edPubB64), 0))
            update(message, 0, message.size)
        }.verifySignature(sig)
    } catch (e: Exception) { false }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
