package cn.devcxl.photosync.editor.settings

import android.content.SharedPreferences

import cn.devcxl.photosync.editor.domain.LayerTarget

/**
 * Persists the last selected subject/background layer target of the cloud panel.
 *
 * The target is a UI selection, not an edit parameter: restoring it reopens the panel on the layer
 * the user was last working on and never changes any generated pixels.
 */
internal interface CloudLayerTargetStore {

    /** The persisted target, or `null` for the legacy single-layer mode. */
    fun read(): LayerTarget?

    /** Persists [target]; `null` clears back to the legacy single-layer mode. */
    fun write(target: LayerTarget?)
}

/** In-memory store; the default for unit tests and hosts without preferences. */
internal class InMemoryCloudLayerTargetStore(
    private var target: LayerTarget? = null
) : CloudLayerTargetStore {

    override fun read(): LayerTarget? = target

    override fun write(target: LayerTarget?) {
        this.target = target
    }
}

/** [CloudLayerTargetStore] backed by the shared settings file, scoped to one photo. */
internal class PreferencesCloudLayerTargetStore(
    private val preferences: SharedPreferences,
    /** Photo the selection belongs to; another photo must not inherit this panel state. */
    private val photoId: Long
) : CloudLayerTargetStore {

    private val key: String = KEY_PREFIX + photoId

    override fun read(): LayerTarget? = when (preferences.getString(key, null)) {
        LayerTarget.SUBJECT.name -> LayerTarget.SUBJECT
        LayerTarget.BACKGROUND.name -> LayerTarget.BACKGROUND
        else -> null
    }

    override fun write(target: LayerTarget?) {
        preferences.edit().apply {
            if (target == null) {
                remove(key)
            } else {
                putString(key, target.name)
            }
        }.apply()
    }

    companion object {
        /** Preference key prefix; the full key appends the photo id. */
        const val KEY_PREFIX = "editor_cloud_layer_target_"
    }
}
