package com.xuper.inspector

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

data class SavedXtreamCredentials(
    val server: String = "http://xplaychile.com:8080",
    val username: String = "",
    val password: String = "",
    val allowInsecureHttp: Boolean = true
)

object XtreamCredentialStore {
    private const val PREFS = "xtream_secure_credentials"

    private fun preferences(context: Context) =
        EncryptedSharedPreferences.create(
            context,
            PREFS,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )

    fun load(context: Context): SavedXtreamCredentials {
        return try {
            val prefs = preferences(context)
            SavedXtreamCredentials(
                server = prefs.getString("server", "http://xplaychile.com:8080") ?: "http://xplaychile.com:8080",
                username = prefs.getString("username", "") ?: "",
                password = prefs.getString("password", "") ?: "",
                allowInsecureHttp = prefs.getBoolean("allow_http", true)
            )
        } catch (_: Exception) {
            SavedXtreamCredentials()
        }
    }

    fun save(context: Context, credentials: SavedXtreamCredentials) {
        preferences(context).edit()
            .putString("server", credentials.server)
            .putString("username", credentials.username)
            .putString("password", credentials.password)
            .putBoolean("allow_http", credentials.allowInsecureHttp)
            .apply()
    }

    fun clear(context: Context) {
        try { preferences(context).edit().clear().apply() } catch (_: Exception) { }
    }
}
