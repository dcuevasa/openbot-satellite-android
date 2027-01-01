package ai.openbot.satellite.feature.openbot

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecretKeys {
    const val GATEWAY_TOKEN = "secret.gatewayToken"
    const val OPENAI_API_KEY = "secret.openAiApiKey"
    const val STT_API_KEY = "secret.sttApiKey"
    const val LLM_API_KEY = "secret.llmApiKey"
    const val TTS_API_KEY = "secret.ttsApiKey"
    const val HA_ACCESS_TOKEN = "secret.haAccessToken"
    const val HA_NOISE_PSK = "secret.haNoisePsk"
    const val HA_WYOMING_TOKEN = "secret.haWyomingToken"

    val ALL: Set<String> = setOf(
        GATEWAY_TOKEN,
        OPENAI_API_KEY,
        STT_API_KEY,
        LLM_API_KEY,
        TTS_API_KEY,
        HA_ACCESS_TOKEN,
        HA_NOISE_PSK,
        HA_WYOMING_TOKEN
    )
}

interface SecretVault {
    fun putSecret(key: String, value: String?)
    fun putSecrets(values: Map<String, String?>)
    fun getSecret(key: String): String?
    fun hasSecret(key: String): Boolean = !getSecret(key).isNullOrBlank()
    fun maskedPreview(key: String): String = CredentialRedactor.maskSecret(getSecret(key))
    fun clearAll()
    fun allKnownValues(): List<String>
}

/**
 * Pure-Kotlin in-memory secret vault for host JVM unit tests.
 */
class InMemorySecretVault(initial: Map<String, String> = emptyMap()) : SecretVault {
    private val map = ConcurrentHashMap<String, String>().apply {
        initial.forEach { (k, v) -> if (v.isNotBlank()) put(k, v) }
    }

    @Synchronized
    override fun putSecret(key: String, value: String?) {
        val clean = value?.trim()
        if (clean.isNullOrEmpty()) {
            map.remove(key)
        } else {
            map[key] = clean
        }
    }

    @Synchronized
    override fun putSecrets(values: Map<String, String?>) {
        values.forEach { (key, value) ->
            val clean = value?.trim()
            if (clean.isNullOrEmpty()) map.remove(key) else map[key] = clean
        }
    }

    @Synchronized
    override fun getSecret(key: String): String? = map[key]

    @Synchronized
    override fun clearAll() {
        map.clear()
    }

    @Synchronized
    override fun allKnownValues(): List<String> = map.values.toList()
}

/**
 * Pure-JVM AES-256-GCM envelope codec storing `[1-byte ivLen || iv || ciphertext+tag]`
 * encoded as URL-safe Base64 without line wraps.
 */
class AesGcmEnvelopeCodec(
    private val keyProvider: () -> SecretKey
) {
    fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = cipher.iv ?: error("Cipher did not provide GCM IV.")
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        val packed = ByteBuffer.allocate(1 + iv.size + ciphertext.size)
            .put(iv.size.toByte())
            .put(iv)
            .put(ciphertext)
            .array()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(packed)
    }

    fun decrypt(envelope: String): String {
        val packed = Base64.getUrlDecoder().decode(envelope)
        require(packed.size > 1 + GCM_IV_BYTES + 16) { "Encrypted envelope is truncated." }
        val ivLen = packed[0].toInt() and 0xFF
        require(ivLen in 12..16 && 1 + ivLen < packed.size) { "Invalid IV length in envelope." }
        val iv = packed.copyOfRange(1, 1 + ivLen)
        val ciphertext = packed.copyOfRange(1 + ivLen, packed.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_BITS, iv))
        val plain = cipher.doFinal(ciphertext)
        return String(plain, Charsets.UTF_8)
    }

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}

/**
 * Android Keystore-backed encrypted secret storage (`minSdk 29+`).
 * Master AES-256-GCM key never leaves the Keystore hardware/TEE boundary.
 * Encrypted envelopes persist in device-protected `SharedPreferences` and are
 * never logged or serialized into `AmbientUiPreferences`.
 */
class AndroidKeystoreSecretStore(context: Context) : SecretVault {
    private val storageContext = context.applicationContext.createDeviceProtectedStorageContext()
    private val prefs = storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val codec = AesGcmEnvelopeCodec(keyProvider = ::getOrCreateMasterKey)

    @Synchronized
    override fun putSecret(key: String, value: String?) {
        val clean = value?.trim()
        if (clean.isNullOrEmpty()) {
            prefs.edit().remove(key).apply()
            return
        }
        val envelope = codec.encrypt(clean)
        prefs.edit().putString(key, envelope).apply()
    }

    @Synchronized
    override fun putSecrets(values: Map<String, String?>) {
        val encrypted = values.mapValues { (_, value) ->
            value?.trim()?.takeIf { it.isNotEmpty() }?.let(codec::encrypt)
        }
        val editor = prefs.edit()
        encrypted.forEach { (key, envelope) ->
            if (envelope == null) editor.remove(key) else editor.putString(key, envelope)
        }
        editor.apply()
    }

    @Synchronized
    override fun getSecret(key: String): String? {
        val envelope = prefs.getString(key, null) ?: return null
        return runCatching { codec.decrypt(envelope) }.getOrNull()
    }

    @Synchronized
    override fun clearAll() {
        prefs.edit().clear().apply()
    }

    @Synchronized
    override fun allKnownValues(): List<String> {
        val out = ArrayList<String>()
        for (key in prefs.all.keys) {
            val value = getSecret(key)
            if (!value.isNullOrBlank()) {
                out.add(value)
            }
        }
        return out
    }

    @Synchronized
    private fun getOrCreateMasterKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "openbot_orbit_secrets_v1"
        private const val PREFS_NAME = "openbot_keystore_secrets"
    }
}
