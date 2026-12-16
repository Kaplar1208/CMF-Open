package dev.cmfcompanion.watch

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The paired watch: address, name, whether the link should run, and the auth key. The key is
 * encrypted with an AES-GCM key that never leaves the Android Keystore.
 */
class WatchStore(context: Context) {
    private val prefs = context.getSharedPreferences("watch", Context.MODE_PRIVATE)
    private val probePrefs = context.getSharedPreferences("probe", Context.MODE_PRIVATE)

    var address: String?
        get() = prefs.getString("address", null)
        set(v) = prefs.edit().putString("address", v).apply()

    var name: String?
        get() = prefs.getString("name", null)
        set(v) = prefs.edit().putString("name", v).apply()

    /** Whether the service should keep the watch connected (false after "Desconectar"). */
    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(v) = prefs.edit().putBoolean("enabled", v).apply()

    fun authkey(): ByteArray? {
        val ct = prefs.getString("key_ct", null) ?: return null
        val iv = prefs.getString("key_iv", null) ?: return null
        return runCatching {
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, b64(iv)))
            c.doFinal(b64(ct))
        }.getOrNull()
    }

    fun saveAuthkey(key: ByteArray) {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        prefs.edit()
            .putString("key_ct", Base64.encodeToString(c.doFinal(key), Base64.NO_WRAP))
            .putString("key_iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .apply()
    }

    fun clearAuthkey() {
        prefs.edit().remove("key_ct").remove("key_iv").apply()
    }

    fun forget() {
        prefs.edit().clear().apply()
    }

    fun loadProbe(): ProbeSnapshot = ProbeSnapshot(
        startedAt = probePrefs.getLong("startedAt", 0),
        lastTick = probePrefs.getLong("lastTick", 0),
        ticks = probePrefs.getLong("ticks", 0),
        pauses = probePrefs.getLong("pauses", 0),
        maxGapMs = probePrefs.getLong("maxGapMs", 0),
        restarts = probePrefs.getLong("restarts", 0),
        buttons = probePrefs.getStringSet("buttons", emptySet()).orEmpty()
            .mapNotNull { it.split('=').takeIf { p -> p.size == 2 } }
            .associate { (k, v) -> k to (v.toLongOrNull() ?: 0) },
    )

    fun saveProbe(s: ProbeSnapshot) {
        probePrefs.edit()
            .putLong("startedAt", s.startedAt)
            .putLong("lastTick", s.lastTick)
            .putLong("ticks", s.ticks)
            .putLong("pauses", s.pauses)
            .putLong("maxGapMs", s.maxGapMs)
            .putLong("restarts", s.restarts)
            .putStringSet("buttons", s.buttons.map { (k, v) -> "$k=$v" }.toSet())
            .apply()
    }

    private fun b64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object {
        const val ALIAS = "cmf_watch_authkey"
        const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
