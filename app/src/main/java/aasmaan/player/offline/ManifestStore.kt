package aasmaan.player.offline

import aasmaan.player.AppManifest
import aasmaan.player.MuxJson
import aasmaan.player.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * The latest manifest each app registered, cached so the offline screen can
 * show that app's sections and actions with no network at all.
 */
class ManifestStore(private val prefs: Prefs) {
    private val ser = MapSerializer(String.serializer(), AppManifest.serializer())
    private val _all = MutableStateFlow(load())
    val all: StateFlow<Map<String, AppManifest>> = _all

    private fun load(): Map<String, AppManifest> =
        prefs.getBlob("manifests")?.let { runCatching { MuxJson.decodeFromString(ser, it) }.getOrNull() } ?: emptyMap()

    fun get(app: String): AppManifest? = _all.value[app]

    fun register(m: AppManifest) {
        if (_all.value[m.app] == m) return
        _all.value = _all.value + (m.app to m)
        prefs.putBlob("manifests", MuxJson.encodeToString(ser, _all.value))
    }

    fun resolved(app: String, fallbackName: String): AppManifest {
        val m = get(app) ?: return AppManifest.default(app, fallbackName)
        val d = AppManifest.default(app, m.name)
        return m.copy(
            // Web links live in the Library section now; a manifest cached from
            // an older page still lists them apart.
            sections = m.sections.filterNot { it.id == "web" }.ifEmpty { d.sections },
            actions = m.actions.ifEmpty { d.actions },
        )
    }
}
