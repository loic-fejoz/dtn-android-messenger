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

    const val PREF_ATLAS_ENABLED = "atlas_enabled"
    const val PREF_ATLAS_GRID = "atlas_grid"
    const val PREF_ATLAS_HEARD_TTL_SECS = "atlas_heard_ttl_secs"
    const val PREF_ATLAS_MAX_HEARD_ENTRIES = "atlas_max_heard_entries"
    const val PREF_ATLAS_MAX_REPLY_BYTES = "atlas_max_reply_bytes"
    const val PREF_ATLAS_RATE_LIMIT_SECS = "atlas_rate_limit_secs"
    const val PREF_ATLAS_EXPOSE_HEARD = "atlas_expose_heard"
    const val PREF_ATLAS_EXPOSE_ALIASES = "atlas_expose_aliases"
    const val PREF_ATLAS_EXPOSE_CONTACTS = "atlas_expose_contacts"
    const val PREF_ATLAS_EXPOSE_ROUTES = "atlas_expose_routes"
    const val PREF_ATLAS_EXCLUDE_HEARD = "atlas_exclude_heard"
    const val PREF_ATLAS_EXCLUDE_CONTACTS = "atlas_exclude_contacts"

    data class AtlasRuntimeConfig(
        val enabled: Boolean = true,
        val grid: String? = null,
        val heardTtlSecs: Long = 604_800L,
        val maxHeardEntries: Int = 512,
        val maxReplyBytes: Int = 2048,
        val rateLimitSecs: Long = 30L,
        val exposeHeard: Boolean = true,
        val exposeAliases: Boolean = true,
        val exposeContacts: Boolean = true,
        val exposeRoutes: Boolean = false,
        val excludeHeard: List<String> = emptyList(),
        val excludeContacts: List<String> = emptyList(),
    )

    fun getAtlasConfig(context: Context): AtlasRuntimeConfig {
        val prefs = getEncryptedSharedPreferences(context)
        val grid = prefs.getString(PREF_ATLAS_GRID, "")?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        val ttl = prefs.getLong(PREF_ATLAS_HEARD_TTL_SECS, 604_800L).coerceIn(60L, 365L * 86_400L)
        val maxEntries = prefs.getInt(PREF_ATLAS_MAX_HEARD_ENTRIES, 512).coerceIn(16, 65_536)
        val maxReply = prefs.getInt(PREF_ATLAS_MAX_REPLY_BYTES, 2048).coerceIn(256, 65_536)
        val rateLimit = prefs.getLong(PREF_ATLAS_RATE_LIMIT_SECS, 30L).coerceAtLeast(0L)
        val exHeard =
            prefs.getString(PREF_ATLAS_EXCLUDE_HEARD, "").orEmpty()
                .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val exContacts =
            prefs.getString(PREF_ATLAS_EXCLUDE_CONTACTS, "").orEmpty()
                .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return AtlasRuntimeConfig(
            enabled = prefs.getBoolean(PREF_ATLAS_ENABLED, true),
            grid = grid,
            heardTtlSecs = ttl,
            maxHeardEntries = maxEntries,
            maxReplyBytes = maxReply,
            rateLimitSecs = rateLimit,
            exposeHeard = prefs.getBoolean(PREF_ATLAS_EXPOSE_HEARD, true),
            exposeAliases = prefs.getBoolean(PREF_ATLAS_EXPOSE_ALIASES, true),
            exposeContacts = prefs.getBoolean(PREF_ATLAS_EXPOSE_CONTACTS, true),
            exposeRoutes = prefs.getBoolean(PREF_ATLAS_EXPOSE_ROUTES, false),
            excludeHeard = exHeard,
            excludeContacts = exContacts,
        )
    }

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
