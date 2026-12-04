package com.rensa.tracker

import android.content.Context
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 6238 TOTP: 6 digits, 30-second step. Code is temporary by design. */
object Totp {
    private const val PREFS = "rensa_totp"
    private const val PERIOD = 30L
    private const val DIGITS = 6

    private fun secret(ctx: Context): ByteArray {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = p.getString("secret", null)
        if (stored != null) return Identity.b64d(stored)
        val bytes = ByteArray(20).also { SecureRandom().nextBytes(it) }
        p.edit().putString("secret", Identity.b64e(bytes)).apply()
        return bytes
    }

    fun code(ctx: Context, atMillis: Long = System.currentTimeMillis()): String {
        var counter = atMillis / 1000 / PERIOD
        val msg = ByteArray(8)
        for (i in 7 downTo 0) { msg[i] = (counter and 0xff).toByte(); counter = counter shr 8 }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret(ctx), "HmacSHA1"))
        val hash = mac.doFinal(msg)
        val offset = hash[hash.size - 1].toInt() and 0x0f
        val value = ((hash[offset].toInt() and 0x7f) shl 24) or
            ((hash[offset + 1].toInt() and 0xff) shl 16) or
            ((hash[offset + 2].toInt() and 0xff) shl 8) or
            (hash[offset + 3].toInt() and 0xff)
        return "%06d".format(value % 1_000_000)
    }

    fun verify(ctx: Context, code: String): Boolean {
        if (!code.matches(Regex("^\\d{6}$"))) return false
        val now = System.currentTimeMillis() / 1000
        // Tolerate up to ~60s of clock/UI drift; the dialog now also live-refreshes.
        return (-2..2).any { slot ->
            code == Totp.code(ctx, (now + slot * PERIOD) * 1000)
        }
    }

    fun secondsRemaining(): Long = PERIOD - (System.currentTimeMillis() / 1000 % PERIOD)
}
