package io.github.loic_fejoz.dtn_android_messenger.util

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

object PreferencesHelper {
    const val PREF_MAX_BUNDLE_SIZE_MB = "max_bundle_size_mb"
    const val DEFAULT_MAX_BUNDLE_SIZE_MB = 10
    const val MAX_BUNDLE_SIZE_MB_LIMIT = 100
    const val PREF_ONBOARDING_COMPLETED = "pref_onboarding_completed"

    const val PREF_APRS_CALLSIGN = "aprs_callsign"
    const val PREF_APRS_SUPPORTED_ALIASES = "aprs_supported_aliases"
    const val DEFAULT_APRS_SUPPORTED_ALIASES = "WIDE,BT"
    const val PREF_APRS_TRAPPED_ALIASES = "aprs_trapped_aliases"
    const val PREF_RECORD_TREB = "record_treb"

    fun getAprsCallsign(context: Context): String =
        getEncryptedSharedPreferences(context).getString(PREF_APRS_CALLSIGN, "")?.trim().orEmpty()

    fun getAprsSupportedAliases(context: Context): Set<String> {
        val raw =
            getEncryptedSharedPreferences(context)
                .getString(PREF_APRS_SUPPORTED_ALIASES, DEFAULT_APRS_SUPPORTED_ALIASES)
                .orEmpty()
        return raw.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
    }

    fun getAprsTrappedAliases(context: Context): Set<String> {
        val raw = getEncryptedSharedPreferences(context).getString(PREF_APRS_TRAPPED_ALIASES, "").orEmpty()
        return raw.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
    }

    fun isRecordTrebEnabled(context: Context): Boolean =
        getEncryptedSharedPreferences(context).getBoolean(PREF_RECORD_TREB, false)

    @Volatile
    private var securePrefs: SharedPreferences? = null

    fun setSharedPreferencesForTesting(prefs: SharedPreferences?) {
        securePrefs = prefs
    }

    fun getEncryptedSharedPreferences(context: Context): SharedPreferences {
        return securePrefs ?: synchronized(this) {
            securePrefs ?: createSecurePrefs(context).also { securePrefs = it }
        }
    }

    fun getMaxBundleSizeBytes(context: Context): Long {
        val prefs = getEncryptedSharedPreferences(context)
        val mb = prefs.getInt(PREF_MAX_BUNDLE_SIZE_MB, DEFAULT_MAX_BUNDLE_SIZE_MB).coerceIn(1, MAX_BUNDLE_SIZE_MB_LIMIT)
        return mb.toLong() * 1024L * 1024L
    }

    fun isOnboardingCompleted(context: Context): Boolean {
        val prefs = getEncryptedSharedPreferences(context)
        return prefs.getBoolean(PREF_ONBOARDING_COMPLETED, false)
    }

    fun setOnboardingCompleted(
        context: Context,
        completed: Boolean,
    ) {
        val prefs = getEncryptedSharedPreferences(context)
        prefs.edit().putBoolean(PREF_ONBOARDING_COMPLETED, completed).apply()
    }

    private fun createSecurePrefs(context: Context): SharedPreferences {
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                "dtn_prefs_secure",
                masterKeyAlias,
                context.applicationContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            android.util.Log.w("PreferencesHelper", "EncryptedSharedPreferences failed; falling back to standard SharedPreferences: ${e.message}")
            // Fallback to standard preferences if keystore initialization fails
            context.applicationContext.getSharedPreferences("dtn_prefs", Context.MODE_PRIVATE)
        }
    }
}
