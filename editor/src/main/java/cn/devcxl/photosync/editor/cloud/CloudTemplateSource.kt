package cn.devcxl.photosync.editor.cloud

/**
 * Reads the prompt templates the editor's template picker offers.
 *
 * Kept as a one-method seam so the cloud controller can be tested with a fake list and never touch
 * `SharedPreferences` on the main thread; the production source dispatches the store read to IO.
 */
fun interface CloudTemplateSource {

    /** Returns the readable prompt templates in insertion order. */
    fun loadTemplates(): List<PromptTemplate>
}

/** Adapts the standalone [PromptTemplateStore] to the editor-side [CloudTemplateSource]. */
class PromptTemplateStoreSource(
    private val store: PromptTemplateStore
) : CloudTemplateSource {

    override fun loadTemplates(): List<PromptTemplate> = store.loadTemplates()
}
