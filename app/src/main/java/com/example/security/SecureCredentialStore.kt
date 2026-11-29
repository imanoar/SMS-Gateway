package com.example.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PairedCredentials(
    val deviceId: String,
    val deviceToken: String,
    val backendBaseUrl: String,
    val deviceName: String,
    val pairedAtEpochMs: Long
)

sealed interface CredentialLoadResult {
    data class Loaded(val credentials: PairedCredentials) : CredentialLoadResult
    data object Absent : CredentialLoadResult
    data class DecryptFailed(val reason: String) : CredentialLoadResult
}

interface CredentialStorage {
    val credentialsFlow: StateFlow<PairedCredentials?>
    fun loadCredentials(): PairedCredentials?
    fun loadCredentialsDetailed(): CredentialLoadResult =
        loadCredentials()?.let { CredentialLoadResult.Loaded(it) } ?: CredentialLoadResult.Absent
    fun saveCredentials(credentials: PairedCredentials)
    fun clearCredentials()
    fun loadFcmRegisteredFid(): String? = null
    fun saveFcmRegisteredFid(installationId: String) {}
    fun clearFcmRegisteredFid() {}
}

/**
 * Android Keystore-backed AES-256-GCM credential encryption store.
 * Stores encrypted device credentials in a private SharedPreferences file excluded from backup.
 * Caches decrypted credentials in memory to survive transient Keystore wake-up errors and
 * distinguishes absent credentials from decrypt failures.
 * Never logs raw tokens or stores administrative/client API keys.
 */
class AndroidKeystoreCredentialStore(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : CredentialStorage {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var cachedCredentials: PairedCredentials? = null

    @Volatile
    private var cachedFcmFid: String? = null

    private val _credentialsFlow = MutableStateFlow(
        (loadCredentialsDetailedInternal() as? CredentialLoadResult.Loaded)?.credentials
    )
    override val credentialsFlow: StateFlow<PairedCredentials?> = _credentialsFlow.asStateFlow()

    override fun loadCredentials(): PairedCredentials? {
        return when (val result = loadCredentialsDetailed()) {
            is CredentialLoadResult.Loaded -> result.credentials
            CredentialLoadResult.Absent -> {
                _credentialsFlow.value = null
                null
            }
            is CredentialLoadResult.DecryptFailed -> null
        }
    }

    override fun loadCredentialsDetailed(): CredentialLoadResult {
        cachedCredentials?.let { return CredentialLoadResult.Loaded(it) }
        val result = loadCredentialsDetailedInternal()
        if (result is CredentialLoadResult.Loaded) {
            cachedCredentials = result.credentials
            _credentialsFlow.value = result.credentials
        } else if (result is CredentialLoadResult.Absent) {
            _credentialsFlow.value = null
        }
        return result
    }

    override fun saveCredentials(credentials: PairedCredentials) {
        val encryptedToken = encrypt(credentials.deviceToken)
        val encryptedDeviceId = encrypt(credentials.deviceId)
        prefs.edit()
            .putString(KEY_DEVICE_ID, encryptedDeviceId)
            .putString(KEY_DEVICE_TOKEN, encryptedToken)
            .putString(KEY_BACKEND_URL, credentials.backendBaseUrl)
            .putString(KEY_DEVICE_NAME, credentials.deviceName)
            .putBoolean(KEY_LEGACY_IS_MOCK, false)
            .putLong(KEY_PAIRED_AT, credentials.pairedAtEpochMs)
            .apply()
        cachedCredentials = credentials
        _credentialsFlow.value = credentials
    }

    override fun clearCredentials() {
        // Preserve encrypted FCM-confirmed FID across backend re-pairing while clearing device credentials
        prefs.edit()
            .remove(KEY_DEVICE_ID)
            .remove(KEY_DEVICE_TOKEN)
            .remove(KEY_BACKEND_URL)
            .remove(KEY_DEVICE_NAME)
            .remove(KEY_LEGACY_IS_MOCK)
            .remove(KEY_PAIRED_AT)
            .apply()
        cachedCredentials = null
        _credentialsFlow.value = null
    }

    override fun loadFcmRegisteredFid(): String? {
        cachedFcmFid?.let { return it }
        val encFid = prefs.getString(KEY_FCM_REGISTERED_FID, null) ?: return null
        val decrypted = decryptWithRetry(encFid)?.trim()?.takeIf { it.isNotEmpty() }
        if (decrypted != null) {
            cachedFcmFid = decrypted
        }
        return decrypted
    }

    override fun saveFcmRegisteredFid(installationId: String) {
        val clean = installationId.trim()
        if (clean.isEmpty()) return
        val encrypted = encrypt(clean)
        prefs.edit().putString(KEY_FCM_REGISTERED_FID, encrypted).apply()
        cachedFcmFid = clean
    }

    override fun clearFcmRegisteredFid() {
        prefs.edit().remove(KEY_FCM_REGISTERED_FID).apply()
        cachedFcmFid = null
    }

    private fun loadCredentialsDetailedInternal(): CredentialLoadResult {
        val encDeviceId = prefs.getString(KEY_DEVICE_ID, null)
        val encToken = prefs.getString(KEY_DEVICE_TOKEN, null)
        val url = prefs.getString(KEY_BACKEND_URL, null)
        if (encDeviceId == null || encToken == null || url == null) {
            return CredentialLoadResult.Absent
        }
        val name = prefs.getString(KEY_DEVICE_NAME, "Gateway Device") ?: "Gateway Device"
        // Legacy prototype v1.x mock credentials are ignored in production V2
        if (prefs.getBoolean(KEY_LEGACY_IS_MOCK, false)) return CredentialLoadResult.Absent
        val pairedAt = prefs.getLong(KEY_PAIRED_AT, 0L)

        var lastError: Throwable? = null
        for (attempt in 0 until DECRYPT_MAX_ATTEMPTS) {
            try {
                val deviceId = decrypt(encDeviceId)
                val token = decrypt(encToken)
                return if (deviceId.isBlank() || token.isBlank()) {
                    CredentialLoadResult.DecryptFailed("Decrypted credentials were blank.")
                } else {
                    val creds = PairedCredentials(
                        deviceId = deviceId,
                        deviceToken = token,
                        backendBaseUrl = url,
                        deviceName = name,
                        pairedAtEpochMs = pairedAt
                    )
                    cachedCredentials = creds
                    CredentialLoadResult.Loaded(creds)
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt + 1 < DECRYPT_MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(DECRYPT_RETRY_BACKOFF_MS * (attempt + 1))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        return CredentialLoadResult.DecryptFailed(
            lastError?.javaClass?.simpleName ?: "KeystoreDecryptError"
        )
    }

    private fun decryptWithRetry(encoded: String): String? {
        for (attempt in 0 until DECRYPT_MAX_ATTEMPTS) {
            try {
                return decrypt(encoded)
            } catch (_: Exception) {
                if (attempt + 1 < DECRYPT_MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(DECRYPT_RETRY_BACKOFF_MS * (attempt + 1))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
        }
        return null
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
        val ctB64 = Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        return "$ivB64:$ctB64"
    }

    private fun decrypt(encoded: String): String {
        val parts = encoded.split(":")
        require(parts.size == 2) { "Malformed encrypted credential payload" }
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        val plaintext = cipher.doFinal(ciphertext)
        return String(plaintext, Charsets.UTF_8)
    }

    companion object {
        const val PREFS_FILE_NAME = "tukri_secure_credentials"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "tukri_gateway_aes256_gcm_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val DECRYPT_MAX_ATTEMPTS = 3
        private const val DECRYPT_RETRY_BACKOFF_MS = 25L

        private const val KEY_DEVICE_ID = "enc_device_id"
        private const val KEY_DEVICE_TOKEN = "enc_device_token"
        private const val KEY_BACKEND_URL = "backend_base_url"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_LEGACY_IS_MOCK = "is_mock_backend"
        private const val KEY_PAIRED_AT = "paired_at_epoch_ms"
        private const val KEY_FCM_REGISTERED_FID = "enc_fcm_registered_fid"
    }
}
