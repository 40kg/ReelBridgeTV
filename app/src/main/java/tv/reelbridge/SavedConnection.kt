package tv.reelbridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The host is authenticated as well so a modified preference can't redirect a saved login. */
class SavedConnection(context: Context) {
    private val prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val alias = "reelbridge.login.1"
    private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    val host: String get() = prefs.getString("host", "").orEmpty()

    fun read(): String? {
        val token = prefs.getString("secret", null) ?: return null
        val bytes = Base64.decode(token, Base64.NO_WRAP)
        val key = store.getKey(alias, null) as SecretKey
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(host.toByteArray())
        return String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
    }

    fun save(host: String, password: String) {
        val key = store.getKey(alias, null) as? SecretKey ?: run {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generator.generateKey()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(host.toByteArray())
        require(cipher.iv.size == 12)
        val token = Base64.encodeToString(cipher.iv + cipher.doFinal(password.toByteArray()), Base64.NO_WRAP)
        check(prefs.edit().putString("host", host).putString("secret", token).commit())
    }

    fun forget() {
        check(prefs.edit().clear().commit())
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }
}
