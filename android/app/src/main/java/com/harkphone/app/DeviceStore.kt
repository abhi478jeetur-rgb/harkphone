package com.harkphone.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.security.SecureRandom
import java.util.UUID

/**
 * Phone ki pehchan aur haalat, sirf phone ke andar (SharedPreferences).
 *  - device_id : ek baar bana UUID, hamesha wahi
 *  - secret    : 32 byte random, hex roop me (64 akshar)
 *  - pair_code : 6 ank ka jodi-code, judne par hata diya jata hai
 *  - name      : phone ka naam (jaise "Mera Phone")
 *  - paired    : relay se jodi pakki hui ya nahi
 *  - paused    : Pause chalu ho to sab command mana
 */
object DeviceStore {

    private const val PREFS = "harkphone"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SECRET = "secret"
    private const val KEY_PAIR_CODE = "pair_code"
    private const val KEY_NAME = "name"
    private const val KEY_PAIRED = "paired"
    private const val KEY_PAUSED = "paused"

    private val random = SecureRandom()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Pehli baar khulne par pehchan + jodi-code bana do. Har baar bulana surakshit hai. */
    @Synchronized
    fun ensureIdentity(context: Context) {
        val p = prefs(context)
        val editor = p.edit()
        if (p.getString(KEY_DEVICE_ID, null).isNullOrBlank()) {
            editor.putString(KEY_DEVICE_ID, UUID.randomUUID().toString())
        }
        if (p.getString(KEY_SECRET, null).isNullOrBlank()) {
            editor.putString(KEY_SECRET, newSecret())
        }
        if (p.getString(KEY_NAME, null).isNullOrBlank()) {
            editor.putString(KEY_NAME, Build.MODEL ?: "Mera Phone")
        }
        if (!p.getBoolean(KEY_PAIRED, false) && p.getString(KEY_PAIR_CODE, null).isNullOrBlank()) {
            editor.putString(KEY_PAIR_CODE, newPairCode())
        }
        editor.apply()
    }

    fun deviceId(context: Context): String {
        ensureIdentity(context)
        return prefs(context).getString(KEY_DEVICE_ID, "") ?: ""
    }

    fun secret(context: Context): String {
        ensureIdentity(context)
        return prefs(context).getString(KEY_SECRET, "") ?: ""
    }

    /** Judne ke baad code hata diya jata hai, isliye tab ye khaali milega. */
    fun pairCode(context: Context): String {
        ensureIdentity(context)
        return prefs(context).getString(KEY_PAIR_CODE, "") ?: ""
    }

    fun name(context: Context): String {
        ensureIdentity(context)
        return prefs(context).getString(KEY_NAME, Build.MODEL ?: "Mera Phone")
            ?: (Build.MODEL ?: "Mera Phone")
    }

    fun setName(context: Context, name: String) {
        val saaf = name.trim().ifBlank { Build.MODEL ?: "Mera Phone" }
        prefs(context).edit().putString(KEY_NAME, saaf).apply()
    }

    fun isPaired(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAIRED, false)

    /** Relay ne "paired" kaha: jodi pakki, code hata do. */
    fun markPaired(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_PAIRED, true)
            .remove(KEY_PAIR_CODE)
            .apply()
    }

    /**
     * Jodi todo: secret badal do (purana secret kahin leak ho to bhi bekaar),
     * paired hata do, naya jodi-code banao.
     */
    fun unpairLocally(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_PAIRED, false)
            .putString(KEY_SECRET, newSecret())
            .putString(KEY_PAIR_CODE, newPairCode())
            .apply()
    }

    fun isPaused(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PAUSED, false)

    fun setPaused(context: Context, paused: Boolean) {
        prefs(context).edit().putBoolean(KEY_PAUSED, paused).apply()
    }

    private fun newSecret(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val sb = StringBuilder(64)
        for (b in bytes) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun newPairCode(): String =
        String.format("%06d", random.nextInt(1_000_000))
}
