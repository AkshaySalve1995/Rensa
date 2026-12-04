package com.rensa.tracker

import android.content.Context
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Passphrase-protected encrypted backup (portable to the desktop core). */
class Backup(private val ctx: Context) {
    private fun derive(pass: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pass.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun export(passphrase: String): ByteArray {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(derive(passphrase, salt), "AES"))
        val iv = cipher.iv
        val plain = LibraryDb(ctx).use { it.snapshot().toString().toByteArray(Charsets.UTF_8) }
        return JSONObject().put("v", 1).put("alg", "pbkdf2-sha256-aes-gcm")
            .put("salt", Identity.b64e(salt)).put("iv", Identity.b64e(iv))
            .put("box", Identity.b64e(cipher.doFinal(plain))).toString().toByteArray()
    }

    fun import(blob: ByteArray, passphrase: String): Int {
        val o = JSONObject(String(blob, Charsets.UTF_8))
        require(o.optInt("v") == 1) { "unsupported backup version" }
        require(o.getString("alg") == "pbkdf2-sha256-aes-gcm") { "unsupported algorithm" }
        val salt = Identity.b64d(o.getString("salt"))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(derive(passphrase, salt), "AES"),
            GCMParameterSpec(128, Identity.b64d(o.getString("iv"))))
        val plain = cipher.doFinal(Identity.b64d(o.getString("box")))
        return LibraryDb(ctx).use { it.merge(JSONObject(String(plain, Charsets.UTF_8))) }
    }
}
