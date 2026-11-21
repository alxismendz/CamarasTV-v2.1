package org.camarastv

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifrado de contraseñas de cámaras.
 * - Android 6+: AES-256-GCM con clave en Android Keystore (no se puede extraer del equipo).
 * - Android 5.x: AES-GCM con clave aleatoria guardada en las preferencias privadas de la app
 *   (protege frente a copias de la configuración, no frente a un equipo con root).
 * Formato: "k1:" o "p1:" + Base64(iv | texto cifrado). Un valor sin prefijo es texto plano antiguo.
 */
object SecretStore {
    private const val ALIAS = "camarastv_passwords"
    private const val PREFS = "secret_key"

    fun encrypt(ctx: Context, plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val (prefix, key) = key(ctx)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            val iv = c.iv
            val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
            prefix + Base64.encodeToString(iv + ct, Base64.NO_WRAP)
        } catch (_: Exception) {
            plain
        }
    }

    fun decrypt(ctx: Context, stored: String): String {
        if (!stored.startsWith("k1:") && !stored.startsWith("p1:")) return stored
        return try {
            val key = if (stored.startsWith("k1:")) keystoreKey() else prefsKey(ctx)
            val raw = Base64.decode(stored.substring(3), Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun key(ctx: Context): Pair<String, SecretKey> =
        if (Build.VERSION.SDK_INT >= 23) "k1:" to keystoreKey() else "p1:" to prefsKey(ctx)

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return g.generateKey()
    }

    private fun prefsKey(ctx: Context): SecretKey {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val s = p.getString("k", null)
        val bytes = if (s != null) Base64.decode(s, Base64.NO_WRAP) else ByteArray(32).also {
            SecureRandom().nextBytes(it)
            p.edit().putString("k", Base64.encodeToString(it, Base64.NO_WRAP)).apply()
        }
        return SecretKeySpec(bytes, "AES")
    }
}
