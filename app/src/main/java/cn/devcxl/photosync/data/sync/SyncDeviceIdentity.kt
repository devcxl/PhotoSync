package cn.devcxl.photosync.data.sync

/**
 * Identity of the camera a set of records belongs to.
 *
 * [deviceKey] is the legacy `SyncDevice` key, so the old row can still be read. [stable] says
 * whether that key actually identifies one physical camera:
 *
 * - a model without a usable serial number (no permission, empty, or an all-zero
 *   placeholder) produces `manufacturer_product_` plus the same fallback for every unit of
 *   that model. Sharing records across units would let one camera's imports skip another
 *   camera's photos, so such a device must not reuse or write records, and no object may be
 *   decided automatically — not even one with a strong identifier.
 * - a real serial number makes the key unique per unit, so records and identifiers may be
 *   trusted.
 *
 * Only serial numbers are trusted sources: the USB descriptor serial used by
 * `AndroidDeviceSyncRecords`, or the PTP `DeviceInfo` serial when a future session exposes it.
 * Manufacturer/product/model, USB bus/address, storage keys, folders and paths are not unique
 * per unit and must never be promoted to a stable identity. The legacy row's stored serial
 * belongs to whichever unit last populated a possibly shared row, so it cannot prove the
 * currently connected unit either.
 */
internal data class SyncDeviceIdentity(
    val deviceKey: String,
    val stable: Boolean,
)

/** True when [serial] cannot distinguish one camera from another. */
internal fun isPlaceholderSerial(serial: String?): Boolean {
    val trimmed = serial?.trim().orEmpty()
    if (trimmed.isEmpty()) return true
    return trimmed.all { it == '0' }
}

/**
 * Builds the record scope for a device.
 *
 * @param deviceKey the key the current stack derives for `SyncDevice` (and for its fallback
 *   when the serial cannot be read)
 * @param serial the camera serial, or null when it could not be read
 */
internal fun syncDeviceIdentity(deviceKey: String, serial: String?): SyncDeviceIdentity =
    SyncDeviceIdentity(deviceKey = deviceKey, stable = serial != null && !isPlaceholderSerial(serial))
