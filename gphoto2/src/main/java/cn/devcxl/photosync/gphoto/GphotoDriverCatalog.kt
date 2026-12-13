package cn.devcxl.photosync.gphoto

import java.io.File

import android.content.Context

/**
 * Enumerates the camera and port drivers shipped in the debug APK's native library directory.
 *
 * The modules are renamed into the flat `nativeLibraryDir` and filtered by the upstream
 * `CAMLIBS_PREFIX` / `IOLIBS_PREFIX` variables, so only the approved `ptp2` camera driver and
 * `usb1` port driver are considered.
 */
object GphotoDriverCatalog {
    const val CAMLIB_MODULE = "libgphoto2_camlib_ptp2.so"
    const val IOLIB_MODULE = "libgphoto2_iolib_usb1.so"

    private const val CAMLIB_PREFIX = "libgphoto2_camlib_"
    private const val IOLIB_PREFIX = "libgphoto2_iolib_"

    private val REQUIRED_MODULES = listOf(
        "libgphoto2.so",
        "libgphoto2_port.so",
        "libltdl.so",
        "libusb-1.0.so",
        CAMLIB_MODULE,
        IOLIB_MODULE,
    )

    /**
     * Inspects the modules installed for [context]'s ABI.
     *
     * Never throws: a missing module set, a link failure or an upstream error all come back as
     * a [DriverCatalogReport] with a reason.
     */
    @JvmStatic
    @Synchronized
    fun probe(context: Context): DriverCatalogReport {
        val directory = context.applicationInfo.nativeLibraryDir
            ?: return DriverCatalogReport(
                status = DriverCatalogReport.Status.MODULES_MISSING,
                detail = "native library directory is unavailable: missing modules: " +
                    REQUIRED_MODULES.joinToString(","),
            )
        return probeDirectory(directory)
    }

    /** Inspects an explicit directory; used by tests and by the device diagnostics test. */
    @JvmStatic
    @Synchronized
    fun probeDirectory(directory: String): DriverCatalogReport =
        probeDirectory(directory) { dir -> Gphoto2Native.probe(dir) }

    internal fun probeDirectory(
        directory: String,
        nativeProbe: (String) -> String,
    ): DriverCatalogReport {
        val modules = File(directory).list()?.toList().orEmpty()
        val camlibs = modules.filter { it.startsWith(CAMLIB_PREFIX) }.sorted()
        val iolibs = modules.filter { it.startsWith(IOLIB_PREFIX) }.sorted()
        val missing = REQUIRED_MODULES.filterNot { it in modules }
        if (missing.isNotEmpty()) {
            return DriverCatalogReport(
                status = DriverCatalogReport.Status.MODULES_MISSING,
                camlibModules = camlibs,
                iolibModules = iolibs,
                detail = "missing modules: " + missing.joinToString(","),
            )
        }

        val unexpected = camlibs.filter { it != CAMLIB_MODULE } + iolibs.filter { it != IOLIB_MODULE }
        if (unexpected.isNotEmpty()) {
            return DriverCatalogReport(
                status = DriverCatalogReport.Status.LOAD_FAILED,
                camlibModules = camlibs,
                iolibModules = iolibs,
                detail = "unexpected driver modules: " + unexpected.joinToString(","),
            )
        }

        val raw = try {
            nativeProbe(directory)
        } catch (error: LinkageError) {
            val cause = error.cause ?: error
            return DriverCatalogReport(
                status = DriverCatalogReport.Status.LOAD_FAILED,
                camlibModules = camlibs,
                iolibModules = iolibs,
                detail = "native library not loadable: ${cause.message ?: cause.javaClass.simpleName}",
            )
        } catch (error: RuntimeException) {
            return DriverCatalogReport(
                status = DriverCatalogReport.Status.LOAD_FAILED,
                camlibModules = camlibs,
                iolibModules = iolibs,
                detail = "native probe threw ${error.javaClass.simpleName}: ${error.message.orEmpty()}",
            )
        }

        return parse(raw, camlibs, iolibs)
    }

    private fun parse(
        raw: String,
        camlibs: List<String>,
        iolibs: List<String>,
    ): DriverCatalogReport {
        fun failure(detail: String) = DriverCatalogReport(
            status = DriverCatalogReport.Status.LOAD_FAILED,
            camlibModules = camlibs,
            iolibModules = iolibs,
            detail = detail,
        )

        val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() != "OK") {
            val reason = lines.firstOrNull { it.startsWith("reason=") }
                ?.removePrefix("reason=")
                ?.takeIf { it.isNotEmpty() }
                ?: "native probe returned no usable result"
            return failure(reason)
        }

        val fields = lines.drop(1)
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
            }
        if (fields.any { it.first == "port_error" }) {
            return failure("native port driver load reported an error")
        }

        val version = fields.singleValue("version")?.takeIf { it.isNotBlank() }
            ?: return failure("native probe omitted a usable library version")
        val cameraCount = fields.singleValue("camera_count")?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: return failure("native probe reported an empty or invalid camera driver table")
        val portCount = fields.singleValue("port_count")?.toIntOrNull()
            ?.takeIf { it >= 0 }
            ?: return failure("native probe omitted an invalid port driver count")
        if (fields.singleValue("iolib_loaded") != "usb1") {
            return failure("native probe did not independently load the usb1 port driver")
        }
        if (fields.singleValue("usb_discovery") != "disabled") {
            return failure("native probe did not disable libusb device discovery")
        }

        val models = fields.filter { it.first == "model" }.map { it.second }
        if (models.size != cameraCount) {
            return failure("native probe returned $cameraCount camera drivers but ${models.size} model rows")
        }
        if (camlibs != listOf(CAMLIB_MODULE) || iolibs != listOf(IOLIB_MODULE)) {
            return failure("unexpected driver module set: camlibs=$camlibs iolibs=$iolibs")
        }

        return DriverCatalogReport(
            status = DriverCatalogReport.Status.AVAILABLE,
            libraryVersion = version,
            cameraDriverCount = cameraCount,
            portDriverCount = portCount,
            cameraModels = models,
            camlibModules = camlibs,
            iolibModules = iolibs,
            iolibLoaded = true,
            usbDiscoveryDisabled = true,
        )
    }

    private fun List<Pair<String, String>>.singleValue(name: String): String? {
        val matches = filter { it.first == name }
        return if (matches.size == 1) matches.single().second else null
    }
}
