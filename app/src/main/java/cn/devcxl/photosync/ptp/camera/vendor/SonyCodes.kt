package cn.devcxl.photosync.ptp.camera.vendor

/**
 * Operation, property and control codes used by Sony's SDIO extension.
 *
 * Kept in one place so the profile and the PC-transfer channel cannot drift apart. Only
 * the operations the PC Remote ingest path needs are listed; storage/contents-transfer
 * operations live in the documentation for models that support them.
 */
internal object SonyOp {
    const val SDIO_CONNECT = 0x9201
    const val GET_EXTENDED_DEVICE_INFO = 0x9202
    const val SET_EXTENDED_DEVICE_PROP_VALUE = 0x9205
    const val CONTROL_DEVICE = 0x9207
    const val GET_ALL_EXTENDED_DEVICE_PROP_INFO = 0x9209
}

/** Device-property codes used by the PC Remote capture path. */
internal object SonyProp {
    /** Still capture mode (`0x01` = standby / still). */
    const val OPERATING_MODE = 0x5013

    /** Bit 15 set means the camera has an object ready for the host. */
    const val SHOOTING_FILE_INFO = 0xD215

    /** Image identity for deduplication; unavailable on the original ZV-E10. */
    const val IMAGE_ID = 0xD04B

    /** Still-image save destination (host / camera / both). */
    const val STILL_IMAGE_SAVE_DESTINATION = 0xD222

    /** SDIO priority mode; `0x01` hands the camera to the host. */
    const val PRIORITY_MODE = 0xD25A

    const val S1_BUTTON = 0xD2C1
    const val S2_BUTTON = 0xD2C2
}

/** Values written to Sony properties and controls. */
internal object SonyValue {
    const val OPERATING_MODE_STILL_STANDBY = 0x01
    const val PRIORITY_APPLICATION = 0x01
    const val SAVE_MEDIA_HOST = 0x0001
    const val SAVE_MEDIA_CAMERA = 0x0010
    const val SAVE_MEDIA_HOST_AND_CAMERA = 0x0011
    const val CONTROL_PRESS = 0x0002
    const val CONTROL_RELEASE = 0x0001
}

/** The fixed object handle a Sony camera uses for a capture held for the host. */
internal const val SONY_PC_TRANSFER_HANDLE: Int = 0xffffc001.toInt()

/** SDIO protocol versions requested through `SDIO_GetExtDeviceInfo`. */
internal object SonyProtocol {
    const val V2 = 0x00c8
    const val V3 = 0x012c
}
