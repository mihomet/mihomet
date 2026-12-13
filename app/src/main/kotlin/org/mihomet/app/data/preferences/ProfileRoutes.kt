package org.mihomet.app.data.preferences

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.mihomet.app.core.AppErrorCode
import org.mihomet.app.core.AppException
import org.mihomet.app.core.config.ProfileRoute
import org.mihomet.app.core.config.RuntimeRoutes
import java.io.IOException

/** Room's auto-generated id survives refreshes. Zero denotes the bundled profile. */
internal class ProfileRoutes(private val context: Context) {
    private fun key(profileId: Long) = stringPreferencesKey("profile_routes_v1_$profileId")

    fun observe(profileId: Long): Flow<List<ProfileRoute>> = context.dataStore.data.map {
        decode(it[key(profileId)])
    }.distinctUntilChanged()

    suspend fun save(profileId: Long, expected: List<ProfileRoute>, rules: List<ProfileRoute>) {
        require(rules.all(ProfileRoute::valid))
        context.dataStore.edit { preferences ->
            val key = key(profileId)
            check(decode(preferences[key]) == expected)
            if (rules.isEmpty()) preferences.remove(key) else preferences[key] = Json.encodeToString(rules)
        }
    }

    suspend fun clear(profileId: Long) { context.dataStore.edit { it.remove(key(profileId)) } }

    suspend fun resolve(profileId: Long, settings: AppSettings, vpn: Boolean): RuntimeRoutes {
        val rules = try { observe(profileId).first() } catch (_: IOException) { throw AppException(AppErrorCode.CORE_ROUTES_INVALID) }
        return RuntimeRoutes.resolve(rules, settings, vpn && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q, ::packageUid)
    }

    internal fun packageUid(name: String): Int? = try {
        context.packageManager.getPackageUid(name, 0).takeUnless { it == Process.myUid() }
    } catch (_: PackageManager.NameNotFoundException) { null }

    companion object {
        internal fun decode(raw: String?): List<ProfileRoute> {
            if (raw == null) return emptyList()
            return try {
                Json.decodeFromString<List<ProfileRoute>>(raw).also { require(it.all(ProfileRoute::valid)) }
            } catch (_: IllegalArgumentException) {
                throw AppException(AppErrorCode.CORE_ROUTES_INVALID)
            }
        }
    }
}
