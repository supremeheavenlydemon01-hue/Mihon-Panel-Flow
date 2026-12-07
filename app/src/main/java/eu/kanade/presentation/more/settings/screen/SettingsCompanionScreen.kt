package eu.kanade.presentation.more.settings.screen

import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.companion.CompanionPreferences
import eu.kanade.tachiyomi.companion.CompanionService
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

@Serializable
data object SettingsCompanionScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_companion

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val graph = remember { context.appGraph }
        val companionPreferences = remember { graph.companionPreferences }
        val apiServer = remember { graph.companionApiServer }
        val extensionManager = remember { graph.extensionManager }
        val sourcePreferences = remember { graph.sourcePreferences }

        val isRunning by apiServer.runningState.collectAsState()
        val bindLan by companionPreferences.bindAllInterfaces.collectAsState()
        val portValue by companionPreferences.port.collectAsState()
        val allowedOrigins by companionPreferences.allowedOrigins.collectAsState()
        val maxImageSizeMb by companionPreferences.maxImageSizeMb.collectAsState()
        val token by companionPreferences.apiToken.collectAsState()
        val loadedExtensions by extensionManager.loadedExtensionsFlow.collectAsState(
            initial = emptyList<Extension.Loaded>(),
        )
        val disabledSources by sourcePreferences.disabledSources.collectAsState()

        val enabledSourceCount = remember(loadedExtensions, disabledSources) {
            loadedExtensions.sumOf { ext ->
                ext.sources.count { it.id.toString() !in disabledSources }
            }
        }
        val activeToken = remember(token) {
            token.ifBlank { companionPreferences.getOrCreateToken() }
        }
        val displayEndpoint by produceState<String>(
            initialValue = apiServer.displayAddress(),
            isRunning,
            bindLan,
            portValue,
        ) {
            value = apiServer.displayAddress()
        }

        val toggleServer: (Boolean) -> Unit = { enabled ->
            if (enabled) {
                CompanionService.start(context)
            } else {
                CompanionService.stop(context)
            }
        }

        return listOf(
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_companion_server_enabled),
                subtitle = stringResource(MR.strings.pref_companion_server_enabled_summary),
                widget = {
                    Switch(
                        checked = isRunning,
                        onCheckedChange = toggleServer,
                    )
                },
                onClick = { toggleServer(!isRunning) },
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_companion_status),
                subtitle = if (isRunning) {
                    stringResource(MR.strings.pref_companion_status_running, displayEndpoint)
                } else {
                    stringResource(MR.strings.pref_companion_status_stopped)
                },
            ),
            Preference.PreferenceItem.InfoPreference(
                title = stringResource(
                    MR.strings.pref_companion_loaded_extensions,
                    loadedExtensions.size,
                    enabledSourceCount,
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_connection),
                preferenceItems = listOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = companionPreferences.bindAllInterfaces,
                        title = stringResource(MR.strings.pref_companion_bind_lan),
                        subtitle = stringResource(MR.strings.pref_companion_bind_lan_summary),
                        onValueChanged = {
                            if (apiServer.isRunning()) {
                                CompanionService.restart(context)
                            }
                            true
                        },
                    ),
                    Preference.PreferenceItem.EditTextPreference(
                        preference = companionPreferences.port,
                        title = stringResource(MR.strings.pref_companion_port),
                        subtitle = portValue,
                        onValueChanged = { newPort ->
                            val parsed = newPort.toIntOrNull()
                            if (parsed == null || parsed !in 1024..65535) {
                                context.toast(MR.strings.pref_companion_port_invalid)
                                false
                            } else {
                                if (apiServer.isRunning()) {
                                    CompanionService.restart(context)
                                }
                                true
                            }
                        },
                    ),
                    Preference.PreferenceItem.EditTextPreference(
                        preference = companionPreferences.allowedOrigins,
                        title = stringResource(MR.strings.pref_companion_allowed_origins),
                        subtitle = allowedOrigins.ifBlank {
                            stringResource(MR.strings.pref_companion_allowed_origins_summary)
                        },
                    ),
                    Preference.PreferenceItem.EditTextPreference(
                        preference = companionPreferences.maxImageSizeMb,
                        title = stringResource(MR.strings.pref_companion_max_image_size),
                        subtitle = stringResource(MR.strings.pref_companion_max_image_size_summary, maxImageSizeMb),
                        onValueChanged = { rawSize ->
                            val parsed = rawSize.trim().toIntOrNull()
                            val min = CompanionPreferences.MIN_IMAGE_SIZE_MB
                            val max = CompanionPreferences.MAX_IMAGE_SIZE_MB
                            if (parsed == null || parsed !in min..max) {
                                context.toast(MR.strings.pref_companion_max_image_size_invalid)
                                false
                            } else {
                                true
                            }
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_security),
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_companion_copy_token),
                        subtitle = stringResource(MR.strings.pref_companion_copy_token_summary),
                        onClick = {
                            context.copyToClipboard("PanelFlow Companion Token", activeToken)
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_companion_rotate_token),
                        subtitle = stringResource(MR.strings.pref_companion_rotate_token_summary),
                        onClick = {
                            val _ = companionPreferences.rotateToken()
                            apiServer.rotateImageSigningKey()
                            context.toast(MR.strings.pref_companion_token_rotated)
                        },
                    ),
                ),
            ),
        )
    }
}
