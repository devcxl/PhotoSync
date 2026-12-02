package cn.devcxl.photosync.ptp.protocol

/** Base type for every failure raised while talking PTP. */
open class PtpException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The bytes on the wire do not match the container or dataset layout. */
class PtpProtocolException(message: String) : PtpException(message)

/** The camera answered, but with a code other than OK. */
class PtpDeviceException(
    val code: Int,
    message: String,
) : PtpException("$message (${PtpStatus.describe(code)})")

/**
 * The camera reports that its storage is not available in the current mode.
 *
 * `GetStorageIDs` answers [PtpStatus.STORE_NOT_AVAILABLE] when a body hides the card
 * (Sony PC Remote is the common case) or when no card is inserted. The session itself
 * is healthy, so this is kept distinct from a broken link: the caller can explain the
 * mode mismatch instead of reconnecting in a loop.
 */
class PtpStorageUnavailableException(message: String) : PtpException(message)

/**
 * `OpenSession` could not be established.
 *
 * Carries the response code so the caller can tell "busy, try later" from
 * "this camera refuses sessions".
 */
class PtpSessionException(
    val code: Int,
    message: String,
) : PtpException("$message (${PtpStatus.describe(code)})")

/** A transfer failed below the protocol: USB error, timeout, or a short read. */
class PtpTransportException(message: String, cause: Throwable? = null) : PtpException(message, cause)
