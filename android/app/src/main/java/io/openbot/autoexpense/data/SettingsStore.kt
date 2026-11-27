package io.openbot.autoexpense.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.openbot.autoexpense.BuildConfig
import io.openbot.autoexpense.domain.BatchProfile
import io.openbot.autoexpense.domain.Channel
import io.openbot.autoexpense.webhook.ProtocolMode
import io.openbot.autoexpense.domain.FilterSettings
import io.openbot.autoexpense.webhook.WebhookEndpoint
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.expenseSettings by preferencesDataStore("expense_settings")

data class SettingsSnapshot(
    val webhookUrl: String = "",
    val mode: ProtocolMode = ProtocolMode.OPENBOT_HMAC,
    val profile: BatchProfile = BatchProfile.STANDARD,
    val hasSecret: Boolean = false,
    val secretLost: Boolean = false,
    val filters: FilterSettings = FilterSettings(),
    val romChecks: Set<String> = emptySet(),
    val smsPermissionRequested: Boolean = false,
    val hideFromRecents: Boolean = true
)

internal class WebhookCredentials(val address: String, val secret: String, val mode: ProtocolMode)

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.expenseSettings
    private val vault = SigningSecretVault()
    private val lock = Mutex()

    val snapshots: Flow<SettingsSnapshot> = prefs.data.map(::snapshot)

    internal suspend fun saveWebhook(address: String, newSecret: String, mode: ProtocolMode, profile: BatchProfile) = lock.withLock {
        require(WebhookEndpoint.valid(address, BuildConfig.DEBUG, mode))
        require(newSecret.isEmpty() || WebhookEndpoint.validSecret(newSecret, mode))
        val current = prefs.data.first()
        val encrypted = if (newSecret.isNotEmpty()) vault.encrypt(newSecret)
            else current[Keys.secret]?.takeIf { mode == modeOf(current) } ?: throw IllegalArgumentException()
        prefs.edit { data ->
            data[Keys.url] = address
            data[Keys.secret] = encrypted
            data[Keys.mode] = mode.name
            data[Keys.profile] = profile.name
            data.remove(Keys.secretLost)
        }
        Unit
    }

    internal suspend fun migrateCapabilityAddress() = lock.withLock {
        val current = prefs.data.first()
        val address = current[Keys.url].orEmpty()
        if (!WebhookEndpoint.hasMausPath(address) || WebhookEndpoint.valid(address, BuildConfig.DEBUG, ProtocolMode.OPENMAUSBOT)) {
            return@withLock
        }
        val split = WebhookEndpoint.split(address, BuildConfig.DEBUG)
        val encrypted = split?.let { vault.encrypt(it.secret) }
        prefs.edit { data ->
            if (split != null && encrypted != null) {
                data[Keys.url] = split.address
                data[Keys.secret] = encrypted
                data[Keys.mode] = ProtocolMode.OPENMAUSBOT.name
            } else {
                data.remove(Keys.url)
                data.remove(Keys.secret)
                data[Keys.secretLost] = true
            }
        }
    }

    internal suspend fun credentials(): WebhookCredentials? = lock.withLock {
        val values = prefs.data.first()
        val address = values[Keys.url] ?: return@withLock null
        val encrypted = values[Keys.secret] ?: return@withLock null
        val mode = modeOf(values)
        if (!WebhookEndpoint.valid(address, BuildConfig.DEBUG, mode)) return@withLock null
        val secret = try {
            vault.decrypt(encrypted)
        } catch (_: GeneralSecurityException) {
            clearDamagedCredential()
            return@withLock null
        } catch (_: IllegalArgumentException) {
            clearDamagedCredential()
            return@withLock null
        } catch (_: ProviderException) {
            clearDamagedCredential()
            return@withLock null
        }
        WebhookCredentials(address, secret, mode)
    }

    suspend fun retireLegacyPreferences() {
        val retired = setOf("sender", "recipient", "nickname", "host", "port", "security",
            "smtp_authorization_encrypted", "authorization_lost")
        if (prefs.data.first().asMap().keys.none { it.name in retired }) return
        prefs.edit { data ->
            for (key in data.asMap().keys.filter { it.name in retired }) data.remove(key)
        }
    }

    private suspend fun clearDamagedCredential() {
        prefs.edit {
            it.remove(Keys.secret)
            it[Keys.secretLost] = true
        }
    }

    suspend fun filterSettings(): FilterSettings = snapshots.first().filters

    suspend fun setChannel(channel: Channel, enabled: Boolean) {
        prefs.edit { data ->
            val previous = data[Keys.disabledChannels].orEmpty()
            data[Keys.disabledChannels] = if (enabled) previous - channel.name else previous + channel.name
        }
    }

    suspend fun setExtensions(numbers: Set<String>, packages: Set<String>, keywords: Set<String>) {
        prefs.edit {
            it[Keys.extraNumbers] = numbers
            it[Keys.extraPackages] = packages
            it[Keys.extraKeywords] = keywords
        }
    }

    suspend fun setRomCheck(name: String, checked: Boolean) {
        prefs.edit {
            val previous = it[Keys.romChecks].orEmpty()
            it[Keys.romChecks] = if (checked) previous + name else previous - name
        }
    }

    internal suspend fun setBatchProfile(profile: BatchProfile) {
        prefs.edit { it[Keys.profile] = profile.name }
    }

    suspend fun setHideFromRecents(enabled: Boolean) {
        prefs.edit { it[Keys.hideFromRecents] = enabled }
    }

    suspend fun noteSmsPermissionRequest() {
        prefs.edit { it[Keys.smsRequested] = true }
    }

    private fun modeOf(values: Preferences) = ProtocolMode.infer(values[Keys.mode], values[Keys.url].orEmpty())

    private fun snapshot(values: Preferences): SettingsSnapshot {
        val address = values[Keys.url].orEmpty()
        val mode = modeOf(values)
        return SettingsSnapshot(
            webhookUrl = address.takeIf { WebhookEndpoint.valid(it, BuildConfig.DEBUG, mode) }.orEmpty(),
            mode = mode,
            profile = BatchProfile.entries.firstOrNull { it.name == values[Keys.profile] } ?: BatchProfile.STANDARD,
            hasSecret = values.contains(Keys.secret),
            secretLost = values[Keys.secretLost] == true,
            filters = FilterSettings(
                enabled = Channel.entries.filterNot { it.name in values[Keys.disabledChannels].orEmpty() }.toSet(),
                extraBankNumbers = values[Keys.extraNumbers].orEmpty(),
                extraBankPackages = values[Keys.extraPackages].orEmpty(),
                extraKeywords = values[Keys.extraKeywords].orEmpty()
            ),
            romChecks = values[Keys.romChecks].orEmpty(),
            smsPermissionRequested = values[Keys.smsRequested] == true,
            hideFromRecents = values[Keys.hideFromRecents] ?: true
        )
    }

    private object Keys {
        val url = stringPreferencesKey("webhook_url")
        val mode = stringPreferencesKey("webhook_protocol_mode")
        val profile = stringPreferencesKey("batch_profile")
        val secret = stringPreferencesKey("webhook_secret_encrypted")
        val secretLost = booleanPreferencesKey("webhook_secret_lost")
        val disabledChannels = stringSetPreferencesKey("disabled_channels")
        val extraNumbers = stringSetPreferencesKey("extra_numbers")
        val extraPackages = stringSetPreferencesKey("extra_packages")
        val extraKeywords = stringSetPreferencesKey("extra_keywords")
        val romChecks = stringSetPreferencesKey("rom_checks")
        val smsRequested = booleanPreferencesKey("sms_requested")
        val hideFromRecents = booleanPreferencesKey("hide_from_recents")
    }
}

private class SigningSecretVault {
    fun encrypt(value: String): String {
        val store = keyStore()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, findKey(store) ?: generateKey())
        } catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) {
            store.deleteEntry(ALIAS)
            cipher.init(Cipher.ENCRYPT_MODE, generateKey())
        }
        check(cipher.iv.size == IV_BYTES)
        val plaintext = value.toByteArray(Charsets.UTF_8)
        return try {
            Base64.encodeToString(cipher.iv + cipher.doFinal(plaintext), Base64.NO_WRAP)
        } finally {
            plaintext.fill(0)
        }
    }

    fun decrypt(value: String): String {
        val combined = Base64.decode(value, Base64.NO_WRAP)
        if (combined.size <= IV_BYTES + 16) throw GeneralSecurityException()
        val key = findKey(keyStore()) ?: throw GeneralSecurityException()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, combined, 0, IV_BYTES))
        val plaintext = cipher.doFinal(combined, IV_BYTES, combined.size - IV_BYTES)
        return try {
            plaintext.toString(Charsets.UTF_8).also {
                if (it.isBlank()) throw GeneralSecurityException()
            }
        } finally {
            plaintext.fill(0)
        }
    }

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun findKey(store: KeyStore): SecretKey? = store.getKey(ALIAS, null) as? SecretKey

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        const val ALIAS = "expense_webhook_signing_secret_v2"
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}
