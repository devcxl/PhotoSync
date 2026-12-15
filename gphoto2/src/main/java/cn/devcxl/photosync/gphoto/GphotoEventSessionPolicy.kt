package cn.devcxl.photosync.gphoto

/** The real open session cannot support the requested event policy. */
class GphotoEventPolicyException(message: String) : Exception(message)

/**
 * Derives event capability from the real open session, not from caller-supplied text.
 *
 * Only models with a known vendor event path get an event channel. Unknown models fail closed
 * before a wait; they are never assumed to be ordinary storage.
 */
internal object GphotoEventSessionPolicy {

    fun derive(info: GphotoSessionInfo): GphotoEventSessionCapability {
        val model = info.model.trim()
        val lower = model.lowercase()
        val known = lower.startsWith("canon eos") ||
            lower.contains("sony") ||
            lower.contains("nikon")
        return if (known) {
            GphotoEventSessionCapability(
                eventChannelAvailable = true,
                objectCapability = GphotoEventObjectCapability.TRANSIENT_CAPABLE,
                model = model,
            )
        } else {
            GphotoEventSessionCapability(
                eventChannelAvailable = false,
                objectCapability = GphotoEventObjectCapability.UNKNOWN,
                model = model,
            )
        }
    }

    /**
     * Verifies the policy against the actual model/storage shape before any lease or wait.
     *
     * Canon EOS must opt into remote/event mode, Sony PC Remote must opt into cardless events,
     * and every known transient-capable vendor must permit transient handoff. An unknown model
     * is rejected even if the caller selected Canon/Sony/Storage mode.
     */
    fun verify(info: GphotoSessionInfo, policy: GphotoEventPolicy) {
        val model = info.model.trim()
        val lower = model.lowercase()
        if (!policy.allowEventChannel) {
            throw GphotoEventPolicyException("event channel is not permitted for $model")
        }
        when {
            lower.startsWith("canon eos") -> {
                if (policy.mode != GphotoEventCameraMode.CANON_EOS_REMOTE) {
                    throw GphotoEventPolicyException(
                        "Canon EOS $model requires CANON_EOS_REMOTE mode",
                    )
                }
                if (!policy.allowCanonEosPrepare) {
                    throw GphotoEventPolicyException(
                        "Canon EOS $model requires allowCanonEosPrepare",
                    )
                }
                if (!policy.allowTransientHandoff) {
                    throw GphotoEventPolicyException(
                        "Canon EOS $model requires transient staging permission",
                    )
                }
            }
            lower.contains("sony") -> {
                if (!policy.allowTransientHandoff) {
                    throw GphotoEventPolicyException(
                        "Sony $model requires transient staging permission",
                    )
                }
                if (info.storages.isEmpty()) {
                    if (policy.mode != GphotoEventCameraMode.SONY_CARDLESS) {
                        throw GphotoEventPolicyException(
                            "Sony $model without storage requires SONY_CARDLESS mode",
                        )
                    }
                    if (!policy.allowSonyCardlessEvents) {
                        throw GphotoEventPolicyException(
                            "Sony $model without storage requires allowSonyCardlessEvents",
                        )
                    }
                } else if (policy.mode != GphotoEventCameraMode.STORAGE) {
                    throw GphotoEventPolicyException(
                        "Sony $model with storage requires STORAGE mode",
                    )
                }
            }
            lower.contains("nikon") -> {
                if (policy.mode != GphotoEventCameraMode.STORAGE) {
                    throw GphotoEventPolicyException("Nikon $model requires STORAGE mode")
                }
                if (!policy.allowTransientHandoff) {
                    throw GphotoEventPolicyException(
                        "Nikon $model requires transient staging permission",
                    )
                }
            }
            else -> throw GphotoEventPolicyException(
                "no trusted event capability for model '$model'; use object-list polling",
            )
        }
    }
}
