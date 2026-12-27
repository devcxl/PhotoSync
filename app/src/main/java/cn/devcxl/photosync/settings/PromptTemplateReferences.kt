package cn.devcxl.photosync.settings

/**
 * Looks up which saved presets reference a prompt template.
 *
 * The default returns no references; the preset storage wires the real query once presets can carry
 * a cloud template id. Keeping this as a narrow lookup lets the template library stay independent
 * from the editor's preset storage.
 */
internal fun interface PromptTemplateReferenceLookup {
    suspend fun presetsReferencing(templateId: String): List<String>
}

internal object PromptTemplateReferences {
    @Volatile
    var lookup: PromptTemplateReferenceLookup = PromptTemplateReferenceLookup { emptyList() }
}
