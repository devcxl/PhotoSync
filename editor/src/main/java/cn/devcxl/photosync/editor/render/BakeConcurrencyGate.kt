package cn.devcxl.photosync.editor.render

import kotlinx.coroutines.sync.Mutex

/**
 * Process-wide concurrency gate for the full-resolution bake pipeline.
 *
 * A RAW bake holds a decoded `RGB16` source plus band FBOs; two of them at once would double the
 * peak memory and can push a 50MP export past the 512MB budget. JPEG bakes are independent and are
 * not serialized.
 */
object BakeConcurrencyGate {
    /** Serializes RAW bakes; JPEG bakes never acquire it. */
    val rawBakeMutex = Mutex()
}
