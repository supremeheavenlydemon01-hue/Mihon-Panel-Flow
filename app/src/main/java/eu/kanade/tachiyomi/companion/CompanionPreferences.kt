package eu.kanade.tachiyomi.companion

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import java.security.SecureRandom
import java.util.Base64

@Inject
@SingleIn(AppScope::class)
class CompanionPreferences(
    preferenceStore: PreferenceStore,
) {
    val bindAllInterfaces: Preference<Boolean> = preferenceStore.getBoolean("companion_bind_all_interfaces", false)

    val port: Preference<String> = preferenceStore.getString("companion_server_port", DEFAULT_PORT.toString())

    val allowedOrigins: Preference<String> = preferenceStore.getString(
        "companion_allowed_origins",
        "http://localhost:3000,http://127.0.0.1:3000",
    )

    val maxImageSizeMb: Preference<String> = preferenceStore.getString(
        "companion_max_image_size_mb",
        DEFAULT_MAX_IMAGE_SIZE_MB.toString(),
    )

    val apiToken: Preference<String> = preferenceStore.getString(
        Preference.appStateKey("companion_api_token"),
        "",
    )

    fun portNumber(): Int {
        return port.get().toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT
    }

    fun maxImageSizeBytes(): Long {
        val mb = maxImageSizeMb.get().toIntOrNull()
            ?.takeIf { it in MIN_IMAGE_SIZE_MB..MAX_IMAGE_SIZE_MB }
            ?: DEFAULT_MAX_IMAGE_SIZE_MB
        return mb.toLong() * 1024L * 1024L
    }

    @Synchronized
    fun getOrCreateToken(): String {
        val existing = apiToken.get()
        if (existing.isNotBlank()) return existing
        return rotateToken()
    }

    @Synchronized
    fun rotateToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val generated = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        apiToken.set(generated)
        return generated
    }

    fun parsedAllowedOrigins(): List<String> {
        return allowedOrigins.get()
            .split(",")
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
    }

    companion object {
        const val DEFAULT_PORT = 8765
        const val MIN_IMAGE_SIZE_MB = 1
        const val MAX_IMAGE_SIZE_MB = 100
        const val DEFAULT_MAX_IMAGE_SIZE_MB = 25
    }
}
