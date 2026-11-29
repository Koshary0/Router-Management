package com.example.ztemanager.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores the router connection settings (gateway IP, username, password).
 *
 * The password used to be saved in plain SharedPreferences. It is now stored
 * with [EncryptedSharedPreferences] (AES-256, key in the Android Keystore).
 * If encrypted storage cannot be created on a device (broken keystore, very
 * old ROM, ...), we fall back to regular SharedPreferences so the app keeps
 * working instead of crashing.
 *
 * "Remember password" concept: when [rememberPassword] is false the password
 * is never persisted — it is removed from storage and only kept in memory for
 * the current session.
 */
class RouterPreferences(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences = createPrefs()

    private fun createPrefs(): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                SECURE_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            // Encryption unavailable on this device — fall back to plain prefs
            // rather than crashing. The password is then stored unencrypted,
            // which is still better than the app not working at all.
            appContext.getSharedPreferences(FALLBACK_FILE_NAME, Context.MODE_PRIVATE)
        }
    }

    init {
        migrateLegacyPlainPrefs()
    }

    /**
     * One-time migration: older versions stored credentials in the plain
     * "zte_router_prefs" file. Copy any values into the (encrypted) store and
     * wipe the plain copy so the password no longer sits on disk in cleartext.
     */
    private fun migrateLegacyPlainPrefs() {
        try {
            val legacy = appContext.getSharedPreferences(LEGACY_FILE_NAME, Context.MODE_PRIVATE)
            val legacyIp = legacy.getString(KEY_IP, null)
            val legacyUser = legacy.getString(KEY_USER, null)
            val legacyPass = legacy.getString(KEY_PASS, null)
            if (legacyIp == null && legacyUser == null && legacyPass == null) return
            if (prefs.getString(KEY_IP, null) == null) {
                prefs.edit()
                    .putString(KEY_IP, legacyIp ?: DEFAULT_IP)
                    .putString(KEY_USER, legacyUser ?: DEFAULT_USER)
                    .putString(KEY_PASS, legacyPass ?: "")
                    .apply()
            }
            legacy.edit().clear().apply()
        } catch (_: Exception) {
            // Migration is best-effort only.
        }
    }

    var routerIp: String
        get() = prefs.getString(KEY_IP, DEFAULT_IP) ?: DEFAULT_IP
        set(value) {
            prefs.edit().putString(KEY_IP, value).apply()
        }

    var username: String
        get() = prefs.getString(KEY_USER, DEFAULT_USER) ?: DEFAULT_USER
        set(value) {
            prefs.edit().putString(KEY_USER, value).apply()
        }

    /** Whether the password should be persisted (encrypted) between launches. */
    var rememberPassword: Boolean
        get() = prefs.getBoolean(KEY_REMEMBER_PASS, true)
        set(value) {
            prefs.edit().putBoolean(KEY_REMEMBER_PASS, value).apply()
            if (!value) {
                // Forgetting was requested: remove any previously stored password.
                prefs.edit().remove(KEY_PASS).apply()
            }
        }

    var password: String
        get() = if (rememberPassword) prefs.getString(KEY_PASS, "") ?: "" else ""
        set(value) {
            if (rememberPassword) {
                prefs.edit().putString(KEY_PASS, value).apply()
            } else {
                prefs.edit().remove(KEY_PASS).apply()
            }
        }

    /** Saves IP + username always, and the password only when remembering is on. */
    fun saveCredentials(ip: String, user: String, pass: String) {
        val editor = prefs.edit()
            .putString(KEY_IP, ip)
            .putString(KEY_USER, user)
        if (rememberPassword) {
            editor.putString(KEY_PASS, pass)
        } else {
            editor.remove(KEY_PASS)
        }
        editor.apply()
    }

    private companion object {
        const val SECURE_FILE_NAME = "zte_router_prefs_secure"
        const val FALLBACK_FILE_NAME = "zte_router_prefs_plain"
        const val LEGACY_FILE_NAME = "zte_router_prefs"

        const val KEY_IP = "ip"
        const val KEY_USER = "user"
        const val KEY_PASS = "pass"
        const val KEY_REMEMBER_PASS = "remember_pass"

        const val DEFAULT_IP = "192.168.1.1"
        const val DEFAULT_USER = "admin"
    }
}
