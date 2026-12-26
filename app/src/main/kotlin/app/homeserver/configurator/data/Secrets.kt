@file:Suppress("DEPRECATION") // EncryptedSharedPreferences jest wymagane specyfikacją i nadal działa.

package app.homeserver.configurator.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import app.homeserver.configurator.core.AppJson
import app.homeserver.configurator.core.Redactor
import kotlinx.serialization.Serializable
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

interface SecretStore {
    fun get(key: String): String?
    fun put(key: String, value: String?)
    fun all(): Map<String, String>
    fun removePrefix(prefix: String) = all().keys.filter { it.startsWith(prefix) }.forEach { put(it, null) }
}

/** AES-256 z kluczem głównym w Android Keystore. */
class EncryptedSecretStore(private val context: Context) : SecretStore {
    private val prefs: SharedPreferences by lazy {
        val opened = try {
            open()
        } catch (_: GeneralSecurityException) {
            // Klucz w Keystore przepadł (np. reset poświadczeń): starych danych nie da się odczytać.
            context.deleteSharedPreferences(FILE)
            open()
        }
        opened.also { p -> p.all.forEach { (k, v) -> registerForRedaction(k, v as? String) } }
    }

    private fun open(): SharedPreferences = EncryptedSharedPreferences.create(
        context,
        FILE,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override fun get(key: String): String? = prefs.getString(key, null)?.takeIf { it.isNotEmpty() }

    override fun put(key: String, value: String?) {
        prefs.edit { if (value.isNullOrEmpty()) remove(key) else putString(key, value) }
        registerForRedaction(key, value)
    }

    override fun all(): Map<String, String> =
        prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    private fun registerForRedaction(key: String, value: String?) {
        // Adresy i porty nie są tajne, a ich maskowanie psułoby dziennik.
        val plain = listOf("url", "host", "port", "ip", "region", "server", "mode")
        if (key.substringAfterLast('.') !in plain) Redactor.register(value)
    }

    private companion object {
        const val FILE = "secrets"
    }
}

@Serializable
data class BackupPayload(val settings: AppSettings, val secrets: Map<String, String>)

/** Kopia ustawień zaszyfrowana hasłem użytkownika: PBKDF2-HMAC-SHA256 + AES-256-GCM. */
object BackupCrypto {
    private const val ITERATIONS = 310_000
    private const val MAGIC = "HDCFG1"
    private val header = MAGIC.toByteArray()

    fun encrypt(payload: BackupPayload, password: CharArray): String {
        require(password.size >= 8) { "Hasło kopii musi mieć co najmniej 8 znaków" }
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = cipher(Cipher.ENCRYPT_MODE, password, salt, iv)
        val data = cipher.doFinal(AppJson.encodeToString(BackupPayload.serializer(), payload).toByteArray())
        val enc = Base64.getEncoder()
        return listOf(MAGIC, enc.encodeToString(salt), enc.encodeToString(iv), enc.encodeToString(data)).joinToString(":")
    }

    fun decrypt(text: String, password: CharArray): BackupPayload {
        val parts = text.trim().split(':')
        require(parts.size == 4 && parts[0] == MAGIC) { "To nie jest plik kopii tej aplikacji" }
        val dec = Base64.getDecoder()
        val cipher = cipher(Cipher.DECRYPT_MODE, password, dec.decode(parts[1]), dec.decode(parts[2]))
        val plain = try {
            cipher.doFinal(dec.decode(parts[3]))
        } catch (e: GeneralSecurityException) {
            throw IllegalArgumentException("Złe hasło albo uszkodzony plik kopii", e)
        }
        return AppJson.decodeFromString(BackupPayload.serializer(), String(plain))
    }

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, iv: ByteArray): Cipher {
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password, salt, ITERATIONS, 256)).encoded
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(header)
        }
    }
}
