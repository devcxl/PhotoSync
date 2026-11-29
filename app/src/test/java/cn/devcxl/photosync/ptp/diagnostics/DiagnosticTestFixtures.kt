package cn.devcxl.photosync.ptp.diagnostics

import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

/** Shared pure-JVM helpers for diagnostic zip inspection tests. */
internal object DiagnosticTestFixtures {

    fun unzipUtf8(bytes: ByteArray): Map<String, String> {
        val result = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                result[entry.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        return result
    }

    fun unzipUtf8(file: File): Map<String, String> = unzipUtf8(file.readBytes())

    fun minimalEnvSnapshot(): DiagnosticEnvironmentSnapshot = DiagnosticEnvironmentSnapshot(
        appVersionName = "0.3.1",
        appVersionCode = 4L,
        buildType = "debug",
        androidSdkInt = 35,
        androidRelease = "15",
        deviceManufacturer = "Test",
        deviceModel = "Model",
        primaryAbi = "arm64-v8a",
        libRawVersion = "0.21.2",
        autoFollowEnabled = true,
        deleteOnCamera = false,
        keepScreenOn = true,
        livePresetEnabled = true,
        livePresetApplyAi = true,
        usbDevices = emptyList(),
        generatedAtUtc = "2026-11-30T15:00:00Z"
    )
}
