package cn.devcxl.photosync.editor.vision

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.editor.ui.panels.AiInferenceBarController

/**
 * Seam under test: [AiModelDownloadManager] — HTTP status classification, ordered mirror fallback,
 * `Range` resume, cancellation, SHA-256 rejection, probe persistence and SAF import, driven through
 * a fake [ModelHttpSource] so nothing touches the network.
 */
class AiModelDownloadManagerTest {

    private val payload = ByteArray(4096) { index -> (index % 251).toByte() }
    private val primary = "https://mirror.example/primary.onnx"
    private val secondary = "https://mirror.example/secondary.onnx"
    private val tempDir: File = Files.createTempDirectory("ai-model").toFile()

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun shouldFallBackToTheSecondaryMirror_whenThePrimaryFails() {
        val source = FakeHttpSource(
            mapOf(
                primary to Mirror(failure = IOException("primary timed out")),
                secondary to Mirror(payload)
            )
        )
        val spec = spec(listOf(primary, secondary))

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isSuccess)
        assertEquals(listOf(primary to 0L, secondary to 0L), source.requests)
        assertTrue(checkNotNull(result.getOrNull()).readBytes().contentEquals(payload))
    }

    @Test
    fun shouldResumeFromThePartialFile_whenThePrimaryMirrorSupportsRange() {
        val spec = spec(listOf(primary, secondary))
        val half = payload.size / 2
        manager(FakeHttpSource(emptyMap())).partFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(payload.copyOfRange(0, half))
        }
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isSuccess)
        assertEquals(listOf(primary to half.toLong()), source.requests)
        assertTrue(checkNotNull(result.getOrNull()).readBytes().contentEquals(payload))
        assertFalse(manager(source).partFile(spec).exists())
    }

    @Test
    fun shouldRestartFromZero_whenTheMirrorIgnoresTheRangeRequest() {
        val spec = spec(listOf(primary))
        manager(FakeHttpSource(emptyMap())).partFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(payload.copyOfRange(0, 512))
        }
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)), supportsRange = false)

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isSuccess)
        assertEquals(listOf(primary to 512L), source.requests)
        assertTrue(checkNotNull(result.getOrNull()).readBytes().contentEquals(payload))
    }

    @Test
    fun shouldFallBackToTheSecondaryMirror_whenThePrimaryServesACorruptFile() {
        val corrupt = payload.copyOf().also { it[7] = (it[7] + 1).toByte() }
        val source = FakeHttpSource(
            mapOf(
                primary to Mirror(corrupt),
                secondary to Mirror(payload)
            )
        )
        val spec = spec(listOf(primary, secondary))

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isSuccess)
        assertEquals(listOf(primary to 0L, secondary to 0L), source.requests)
        assertTrue(checkNotNull(result.getOrNull()).readBytes().contentEquals(payload))
    }

    @Test
    fun shouldRejectAndDeleteTheFile_whenEveryMirrorFailsTheChecksum() {
        val corrupt = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val source = FakeHttpSource(
            mapOf(primary to Mirror(corrupt), secondary to Mirror(corrupt))
        )
        val spec = spec(listOf(primary, secondary))
        val manager = manager(source)

        val result = runBlocking { manager.download(spec) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.CHECKSUM_MISMATCH, failureReason(result))
        assertFalse(manager.partFile(spec).exists())
        assertFalse(manager.modelFile(spec).exists())
        assertFalse(manager.isInstalled(spec))
    }

    @Test
    fun shouldRejectWithSourceGone_whenEveryMirrorReturns404() {
        val source = FakeHttpSource(statusOnly(404))
        val spec = spec(source.urls)

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.SOURCE_GONE, failureReason(result))
        assertTrue(manager(source).lastProbeResult(spec).sourceGone)
    }

    @Test
    fun shouldRejectWithSourceGone_whenEveryMirrorReturns410() {
        val source = FakeHttpSource(statusOnly(410))
        val spec = spec(source.urls)

        val result = runBlocking { manager(source).download(spec) }

        assertEquals(AiModelFailureReason.SOURCE_GONE, failureReason(result))
        assertEquals(AiModelProbeOutcome.FAILED, manager(source).lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldRejectWithSourceDenied_whenEveryMirrorReturns401() {
        val source = FakeHttpSource(statusOnly(401))

        val result = runBlocking { manager(source).download(spec(source.urls)) }

        assertEquals(AiModelFailureReason.SOURCE_DENIED, failureReason(result))
    }

    @Test
    fun shouldRejectWithSourceDenied_whenEveryMirrorReturns403() {
        val source = FakeHttpSource(statusOnly(403))

        val result = runBlocking { manager(source).download(spec(source.urls)) }

        assertEquals(AiModelFailureReason.SOURCE_DENIED, failureReason(result))
    }

    @Test
    fun shouldRejectWithTransport_whenTheMirrorTimesOutOrResets() {
        val source = FakeHttpSource(statusOnly(-1, failure = IOException("connection reset")))

        val result = runBlocking { manager(source).download(spec(source.urls)) }

        assertEquals(AiModelFailureReason.TRANSPORT, failureReason(result))
        assertEquals(AiModelProbeOutcome.FAILED, manager(source).lastProbeResult(spec(source.urls)).outcome)
    }

    @Test
    fun shouldRejectWithSizeMismatch_whenTheTransferEndsShort() {
        val short = payload.copyOfRange(0, payload.size - 1)
        val source = FakeHttpSource(statusOnly(200, body = short))

        val result = runBlocking { manager(source).download(spec(source.urls)) }

        assertEquals(AiModelFailureReason.SIZE_MISMATCH, failureReason(result))
        assertFalse(manager(source).partFile(spec(source.urls)).exists())
    }

    @Test
    fun shouldRejectWithIncompatible_whenTheSignatureCheckRefusesTheBytes() {
        val source = FakeHttpSource(statusOnly(200))
        val spec = spec(source.urls)
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            variantCompatibility = AiModelVariantCompatibility { _, _ -> false }
        )

        val result = runBlocking { manager.download(spec) }

        assertEquals(AiModelFailureReason.INCOMPATIBLE, failureReason(result))
        assertFalse(manager.partFile(spec).exists())
        assertFalse(manager.modelFile(spec).exists())
    }

    @Test
    fun shouldRejectWithStorageFailure_whenTheModelRootCannotBeCreated() {
        val unusableRoot = File(tempDir, "not-a-directory").apply { writeBytes(ByteArray(8)) }
        val source = FakeHttpSource(statusOnly(200))
        val manager = AiModelDownloadManager(
            modelsRootDir = unusableRoot,
            http = source,
            ioDispatcher = Dispatchers.Unconfined
        )

        val result = runBlocking { manager.download(spec(source.urls)) }

        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
    }

    @Test
    fun shouldKeepThePartialFile_whenTheUserCancelsAndResumeLater() {
        val spec = spec(listOf(primary))
        val half = payload.size / 2
        manager(FakeHttpSource(emptyMap())).partFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(payload.copyOfRange(0, half))
        }
        val cancellation = AiModelDownloadCancellation().apply { cancel() }
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))

        val cancelled = runBlocking {
            manager(source).download(spec, cancellation = cancellation)
        }

        assertEquals(AiModelFailureReason.TRANSPORT, failureReason(cancelled))
        assertEquals(half.toLong(), manager(source).partFile(spec).length())
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager(source).lastProbeResult(spec).outcome)

        val resumed = runBlocking { manager(source).download(spec) }
        assertTrue(resumed.isSuccess)
        assertEquals(listOf(primary to half.toLong()), source.requests)
        assertTrue(checkNotNull(resumed.getOrNull()).readBytes().contentEquals(payload))
    }

    @Test
    fun shouldKeepTheBytesWrittenUntilCancellation_whenTheStreamPausesMidTransfer() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val cancellation = AiModelDownloadCancellation()
        val source = FakeHttpSource(
            mapOf(primary to Mirror(payload, bodyOverride = { CancellingBody(payload, 1024, cancellation) }))
        )

        val result = runBlocking { manager(source).download(spec, cancellation = cancellation) }

        assertEquals(AiModelFailureReason.TRANSPORT, failureReason(result))
        assertTrue(manager.partFile(spec).length() >= 1024L)
        assertTrue(manager.partFile(spec).length() < payload.size.toLong())
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldKeepTheInstalledFile_whenARedownloadFails() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(payload)
        }
        val source = FakeHttpSource(statusOnly(-1, failure = IOException("offline")))

        val result = runBlocking {
            manager.download(spec, forceRedownload = true)
        }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.TRANSPORT, failureReason(result))
        assertTrue(manager.modelFile(spec).isFile)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(manager.isInstalled(spec))
    }

    @Test
    fun shouldKeepTheInstalledFileUntilTheReplacementIsVerified_whenRedownloading() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(payload)
        }
        val source = FakeHttpSource(
            mapOf(primary to Mirror(payload, onOpen = {
                assertTrue("installed file must survive the start of a redownload", manager.modelFile(spec).isFile)
            }))
        )

        val result = runBlocking {
            manager(source).download(spec, forceRedownload = true)
        }

        assertTrue(result.exceptionOrNull().toString(), result.isSuccess)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
    }

    @Test
    fun shouldReuseTheVerifiedModel_whenItIsAlreadyOnDiskAndNoRedownloadWasRequested() {
        val spec = spec(listOf(primary))
        manager(FakeHttpSource(emptyMap())).modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(payload)
        }
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isSuccess)
        assertTrue(source.requests.isEmpty())
    }

    @Test
    fun shouldReplaceTheCachedModel_whenItsHashDoesNotMatch() {
        val spec = spec(listOf(primary))
        manager(FakeHttpSource(emptyMap())).modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(payload.size) { 3 })
        }
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isSuccess)
        assertTrue(checkNotNull(result.getOrNull()).readBytes().contentEquals(payload))
        assertEquals(listOf(primary to 0L), source.requests)
    }

    @Test
    fun shouldAbortWithoutPromotingOrRecordingProbe_whenRunStopsCurrentDuringDownloadVerify() {
        var current = true
        val spec = spec(listOf(primary))
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            digest = { file ->
                current = false
                AiModelTransferHelper.sha256Of(file)
            }
        )

        val result = runBlocking {
            manager.downloadWithRunState(spec, isRunCurrent = { current })
        }

        assertTrue(result.isFailure)
        assertFalse(manager.modelFile(spec).exists())
        assertFalse(manager.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldKeepPreviousModelAndProbe_whenRunStopsCurrentDuringReplacementPromotion() {
        var current = true
        val spec = spec(listOf(primary))
        val oldBytes = ByteArray(payload.size) { 7 }
        val replacement = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val source = FakeHttpSource(mapOf(primary to Mirror(replacement)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            digest = { file ->
                current = false
                AiModelTransferHelper.sha256Of(file)
            }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }

        val result = runBlocking {
            manager.downloadWithRunState(spec, forceRedownload = true, isRunCurrent = { current })
        }

        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldAbortDownloadWithoutRecordingProbe_whenCancelledDuringVerify() {
        val spec = spec(listOf(primary))
        val cancellation = AiModelDownloadCancellation()
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            digest = { file ->
                cancellation.cancel()
                AiModelTransferHelper.sha256Of(file)
            }
        )

        val result = runBlocking {
            manager.download(spec, cancellation = cancellation)
        }

        assertTrue(result.isFailure)
        assertFalse(manager.modelFile(spec).exists())
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldAbortImportWithoutPromotingOrRecordingProbe_whenRunStopsCurrentDuringVerify() {
        var current = true
        val spec = spec(listOf(primary))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined,
            digest = { file ->
                current = false
                AiModelTransferHelper.sha256Of(file)
            }
        )

        val result = runBlocking {
            manager.importLocalWithRunState(
                spec = spec,
                input = ByteArrayInputStream(payload),
                isRunCurrent = { current }
            )
        }

        assertTrue(result.isFailure)
        assertFalse(manager.modelFile(spec).exists())
        assertFalse(manager.isInstalled(spec))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }


    @Test
    fun shouldNotRecordTerminalProbe_whenRunStopsCurrentBeforeLastMirrorFailure() {
        var current = true
        val spec = spec(listOf(primary, secondary))
        val source = FakeHttpSource(
            mapOf(
                primary to Mirror(payload, statusCode = 404),
                secondary to Mirror(payload, statusCode = 404, onOpen = {
                    current = false
                })
            )
        )
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined
        )

        val result = runBlocking { manager.downloadWithRunState(spec, isRunCurrent = { current }) }

        assertTrue(result.isFailure)
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldNotRecordProbeOrDeletePart_whenIncompatibleAcceptInvalidatesRun() {
        var current = true
        val spec = spec(listOf(primary))
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            variantCompatibility = AiModelVariantCompatibility { _, _ ->
                current = false
                false
            }
        )

        val result = runBlocking { manager.downloadWithRunState(spec, isRunCurrent = { current }) }

        assertTrue(result.isFailure)
        assertFalse(manager.modelFile(spec).exists())
        assertTrue(manager.partFile(spec).isFile)
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldNotRecordProbe_whenDownloadCoroutineIsCancelled() {
        val spec = spec(listOf(primary))
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            digest = { throw CancellationException("cancelled during verify") }
        )

        var caught: Throwable? = null
        try {
            runBlocking { manager.download(spec) }
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertFalse(manager.modelFile(spec).exists())
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldAbortBeforeReplacingOldModel_whenRunInvalidatesBeforePromote() {
        var current = true
        val spec = spec(listOf(primary))
        val oldBytes = ByteArray(payload.size) { 7 }
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            digest = { AiModelTransferHelper.sha256Of(it) }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.beforePromoteHook = { current = false }

        val result = runBlocking {
            manager.downloadWithRunState(spec, forceRedownload = true, isRunCurrent = { current })
        }

        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(
            manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false
        )
    }

    @Test
    fun shouldRollbackPromotedReplacementToOldModel_whenRunInvalidatesAfterPromote() {
        var current = true
        val spec = spec(listOf(primary))
        val oldBytes = ByteArray(payload.size) { 7 }
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            digest = { AiModelTransferHelper.sha256Of(it) }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.afterPromoteHook = { current = false }

        val result = runBlocking {
            manager.downloadWithRunState(spec, forceRedownload = true, isRunCurrent = { current })
        }

        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(manager.partFile(spec).isFile)
        assertTrue(manager.partFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(
            manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false
        )
    }

    @Test
    fun shouldRemovePromotedNewModel_whenRunInvalidatesAfterPromoteWithNoOldFile() {
        var current = true
        val spec = spec(listOf(primary))
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined,
            digest = { AiModelTransferHelper.sha256Of(it) }
        )
        manager.afterPromoteHook = { current = false }

        val result = runBlocking {
            manager.downloadWithRunState(spec, isRunCurrent = { current })
        }

        assertTrue(result.isFailure)
        assertFalse(manager.modelFile(spec).exists())
        assertFalse(manager.isInstalled(spec))
        assertTrue(manager.partFile(spec).isFile)
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldRollbackImportAndRestoreOldModel_whenRunInvalidatesAfterPromote() {
        var current = true
        val spec = spec(listOf(primary))
        val oldBytes = ByteArray(payload.size) { 7 }
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined,
            digest = { AiModelTransferHelper.sha256Of(it) }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.afterPromoteHook = { current = false }

        val result = runBlocking {
            manager.importLocalWithRunState(
                spec = spec,
                input = ByteArrayInputStream(payload),
                isRunCurrent = { current }
            )
        }

        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertFalse(
            manager.modelDir(spec).listFiles()?.any { it.name.startsWith(".import-") } == true
        )
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldAcceptALocalImport_whenTheBytesAndShaMatch() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))

        val result = runBlocking { manager.importLocal(spec, ByteArrayInputStream(payload)) }

        assertTrue(result.isSuccess)
        assertTrue(manager.isInstalled(spec))
        assertFalse(manager.partFile(spec).exists())
        assertTrue(manager.lastProbeResult(spec).outcome != AiModelProbeOutcome.FAILED)
    }

    @Test
    fun shouldRejectALocalImport_whenTheShaDoesNotMatch() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val tampered = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }

        val result = runBlocking { manager.importLocal(spec, ByteArrayInputStream(tampered)) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.CHECKSUM_MISMATCH, failureReason(result))
        assertFalse(manager.modelFile(spec).exists())
        assertFalse(manager.partFile(spec).exists())
    }

    @Test
    fun shouldRejectALocalImport_whenTheStreamIsShorterThanThePinnedSize() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))

        val result = runBlocking {
            manager.importLocal(spec, ByteArrayInputStream(payload.copyOfRange(0, 256)))
        }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.SIZE_MISMATCH, failureReason(result))
        assertFalse(manager.partFile(spec).exists())
    }

    @Test
    fun shouldRejectALocalImport_whenTheStreamIsLongerThanThePinnedSize() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))

        val result = runBlocking {
            manager.importLocal(spec, ByteArrayInputStream(payload + byteArrayOf(1, 2, 3)))
        }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.SIZE_MISMATCH, failureReason(result))
        assertFalse(manager.partFile(spec).exists())
    }

    @Test
    fun shouldRejectALocalImport_whenTheSignatureCheckRefusesTheBytes() {
        val spec = spec(listOf(primary))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined,
            variantCompatibility = AiModelVariantCompatibility { _, _ -> false }
        )

        val result = runBlocking { manager.importLocal(spec, ByteArrayInputStream(payload)) }

        assertEquals(AiModelFailureReason.INCOMPATIBLE, failureReason(result))
        assertFalse(manager.modelFile(spec).exists())
    }

    @Test
    fun shouldAcceptTheLegacyPin_whenTheUserImportsAnOldGeneratorFile() {
        val pipeline = spec(
            listOf(primary),
            id = "migan-pipeline-test",
            fileName = "pipeline.onnx",
            byteSize = payload.size.toLong() * 2,
            sha256 = sha256Of(ByteArray(payload.size * 2) { 9 })
        )
        val legacy = spec(
            emptyList(),
            id = "migan-generator-test",
            fileName = "generator.onnx",
            byteSize = payload.size.toLong(),
            sha256 = sha256Of(payload)
        )
        val manager = manager(FakeHttpSource(emptyMap()))

        val result = runBlocking {
            manager.importLocalAny(listOf(pipeline, legacy), ByteArrayInputStream(payload))
        }

        assertTrue(result.isSuccess)
        assertTrue(manager.isInstalled(legacy))
        assertFalse(manager.isInstalled(pipeline))
        assertFalse(manager.modelFile(pipeline).exists())
        assertFalse(manager.modelFile(legacy).readBytes().isEmpty())
    }

    @Test
    fun shouldLeaveNoStagingFile_whenAnImportIsRejected() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))

        val result = runBlocking {
            manager.importLocal(spec, ByteArrayInputStream(payload.copyOfRange(0, 128)))
        }

        assertTrue(result.isFailure)
        assertTrue(
            "staging files must be cleaned up",
            tempDir.listFiles()?.none { it.name.startsWith(".import-") } != false
        )
    }

    @Test
    fun shouldReportTotalAndPerModelUsage_whenModelsAndPartialFilesExist() {
        val specA = spec(listOf(primary), id = "model-a")
        val specB = spec(listOf(primary), id = "model-b")
        manager(FakeHttpSource(emptyMap())).apply {
            modelDir(specA).mkdirs()
            modelFile(specA).writeBytes(ByteArray(100))
            partFile(specA).writeBytes(ByteArray(50))
            modelDir(specB).mkdirs()
            modelFile(specB).writeBytes(ByteArray(200))
            File(tempDir, "selfie_multiclass_256x256.tflite").writeBytes(ByteArray(999))
        }
        val manager = manager(FakeHttpSource(emptyMap()))

        assertEquals(150L, manager.bytesOnDisk(specA))
        assertEquals(350L, manager.totalBytesOnDisk())
    }

    @Test
    fun shouldDeleteOnlyTheRequestedModel_whenDeleting() {
        val specA = spec(listOf(primary), id = "model-a")
        val specB = spec(listOf(primary), id = "model-b")
        val manager = manager(FakeHttpSource(emptyMap()))
        manager.modelFile(specA).apply { parentFile?.mkdirs(); writeBytes(payload) }
        manager.modelFile(specB).apply { parentFile?.mkdirs(); writeBytes(payload) }

        assertTrue(manager.delete(specA))

        assertFalse(manager.modelDir(specA).exists())
        assertTrue(manager.isInstalled(specB))
    }

    @Test
    fun shouldRemoveStaleVersionFilesButKeepTheProbeJournal_whenANewVersionIsInstalled() {
        val source = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val specV2 = spec(listOf(primary), fileName = "model_v2.onnx")
        val manager = manager(source)
        File(manager.modelDir(specV2), "model_v1.onnx").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(64))
        }
        File(manager.modelDir(specV2), "model_v1.onnx.part").writeBytes(ByteArray(32))

        val result = runBlocking { manager.download(specV2) }

        assertTrue(result.isSuccess)
        assertEquals(
            setOf("model_v2.onnx", ".probe.properties"),
            manager.modelDir(specV2).listFiles()?.map { it.name }?.toSet()
        )
    }

    @Test
    fun shouldRejectDownload_whenTheCatalogEntryIsNotPinned() {
        val source = FakeHttpSource(emptyMap())
        val spec = spec(emptyList(), byteSize = 0L, sha256 = "")

        val result = runBlocking { manager(source).download(spec) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.NOT_AVAILABLE, failureReason(result))
        assertTrue(source.requests.isEmpty())
    }

    @Test
    fun shouldRejectDownload_whenTheReadOnlyLegacyEntryHasNoMirrors() {
        val source = FakeHttpSource(emptyMap())
        val legacy = spec(emptyList(), id = "legacy", byteSize = payload.size.toLong())

        val result = runBlocking { manager(source).download(legacy) }

        assertEquals(AiModelFailureReason.NOT_AVAILABLE, failureReason(result))
        assertTrue(source.requests.isEmpty())
    }

    @Test
    fun shouldPersistTheLastProbeAcrossManagerInstances_whenASourceGoesGone() {
        val source = FakeHttpSource(statusOnly(404))
        val spec = spec(source.urls)

        runBlocking { manager(source).download(spec) }

        val reread = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        ).lastProbeResult(spec)
        assertEquals(AiModelProbeOutcome.FAILED, reread.outcome)
        assertEquals(AiModelFailureReason.SOURCE_GONE, reread.failureReason)
        assertTrue(reread.sourceGone)
    }

    @Test
    fun shouldSerializeCanceledTransferAndKeepNextDownloadIntact() = runBlocking {
        val urlA = "https://mirror.example/race-a"
        val urlB = "https://mirror.example/race-b"
        val specA = spec(
            listOf(urlA),
            id = "race-model",
            fileName = "race.onnx",
            byteSize = payload.size.toLong(),
            sha256 = sha256Of(payload)
        )
        val specB = specA.copy(mirrorUrls = listOf(urlB))
        val wrongPayload = ByteArray(payload.size) { 0x3A }
        val aBlocked = CountDownLatch(1)
        val aRelease = CountDownLatch(1)
        val bOpened = CountDownLatch(1)

        val sourceA = object : ModelHttpSource {
            override fun open(url: String, rangeStart: Long): ModelHttpResponse =
                ModelHttpResponse(
                    statusCode = 200,
                    totalBytes = wrongPayload.size.toLong(),
                    body = object : InputStream() {
                        private var gated = false

                        override fun read(): Int = read(ByteArray(1), 0, 1)

                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            if (!gated) {
                                gated = true
                                aBlocked.countDown()
                                aRelease.await(5, TimeUnit.SECONDS)
                            }
                            return -1
                        }
                    }
                )
        }
        val sourceB = object : ModelHttpSource {
            override fun open(url: String, rangeStart: Long): ModelHttpResponse {
                bOpened.countDown()
                val body = if (rangeStart > 0L) {
                    payload.copyOfRange(rangeStart.toInt(), payload.size)
                } else {
                    payload
                }
                return ModelHttpResponse(
                    statusCode = if (rangeStart > 0L) 206 else 200,
                    totalBytes = body.size.toLong(),
                    body = ByteArrayInputStream(body)
                )
            }
        }
        val managerA = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = sourceA,
            ioDispatcher = Dispatchers.IO
        )
        val managerB = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = sourceB,
            ioDispatcher = Dispatchers.IO
        )
        val tokenA = AiModelDownloadCancellation()

        val jobA = launch(Dispatchers.Default) {
            runCatching { managerA.download(specA, cancellation = tokenA) }
        }
        assertTrue("A transfer should block in its body", aBlocked.await(5, TimeUnit.SECONDS))
        tokenA.cancel()
        jobA.cancel()
        val jobB = async(Dispatchers.Default) { managerB.download(specB) }
        delay(50)
        assertFalse(
            "B must wait for the canceled A transfer to exit before touching the shared part file",
            bOpened.await(200, TimeUnit.MILLISECONDS)
        )

        aRelease.countDown()
        val resultB = withTimeout(5_000) { jobB.await() }
        jobA.join()

        assertTrue("B download should verify and install", resultB.isSuccess)
        assertTrue(managerB.isInstalled(specB))
        assertTrue(managerB.modelFile(specB).readBytes().contentEquals(payload))
        assertFalse(managerB.partFile(specB).exists())
        assertEquals(
            setOf("race.onnx", ".probe.properties"),
            managerB.modelDir(specB).listFiles()?.map { it.name }?.toSet()
        )
        assertFalse(
            "canceled A must not publish or overwrite B with its bytes",
            managerB.modelFile(specB).readBytes().contentEquals(wrongPayload)
        )
    }

    @Test
    fun shouldNotDeleteExistingPartOrOpenOutput_whenBlockedOpenReturnsAfterCancellation() = runBlocking {
        val urlA = "https://mirror.example/late-open-a"
        val urlB = "https://mirror.example/late-open-b"
        val specA = spec(
            listOf(urlA),
            id = "late-open-model",
            fileName = "late.onnx",
            byteSize = payload.size.toLong(),
            sha256 = sha256Of(payload)
        )
        val specB = specA.copy(mirrorUrls = listOf(urlB))
        val half = payload.size / 2
        val partial = payload.copyOfRange(0, half)
        val part = manager(FakeHttpSource(emptyMap())).partFile(specA).apply {
            parentFile?.mkdirs()
            writeBytes(partial)
        }
        val openEntered = CountDownLatch(1)
        val openRelease = CountDownLatch(1)
        val bodyReads = AtomicInteger(0)
        val sourceA = object : ModelHttpSource {
            override fun open(url: String, rangeStart: Long): ModelHttpResponse {
                openEntered.countDown()
                openRelease.await(5, TimeUnit.SECONDS)
                return ModelHttpResponse(
                    statusCode = 200,
                    totalBytes = payload.size.toLong(),
                    body = object : InputStream() {
                        override fun read(): Int {
                            bodyReads.incrementAndGet()
                            return -1
                        }

                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            bodyReads.incrementAndGet()
                            return -1
                        }
                    }
                )
            }
        }
        val managerA = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = sourceA,
            ioDispatcher = Dispatchers.IO
        )
        val tokenA = AiModelDownloadCancellation()
        val jobA = async(Dispatchers.Default) {
            managerA.download(specA, cancellation = tokenA)
        }
        assertTrue("open should block", openEntered.await(5, TimeUnit.SECONDS))
        tokenA.cancel()
        openRelease.countDown()
        val resultA = withTimeout(5_000) { jobA.await() }

        assertTrue("canceled open must not succeed", resultA.isFailure)
        assertTrue("existing resume part must stay in place", part.isFile)
        assertEquals(half.toLong(), part.length())
        assertTrue(part.readBytes().contentEquals(partial))
        assertEquals("canceled open must not read/write an output body", 0, bodyReads.get())
        assertEquals(
            setOf("late.onnx.part", ".probe.properties"),
            managerA.modelDir(specA).listFiles()?.map { it.name }?.toSet()
        )

        var requestedRange = -1L
        val sourceB = object : ModelHttpSource {
            override fun open(url: String, rangeStart: Long): ModelHttpResponse {
                requestedRange = rangeStart
                val body = if (rangeStart > 0L) {
                    payload.copyOfRange(rangeStart.toInt(), payload.size)
                } else {
                    payload
                }
                return ModelHttpResponse(
                    statusCode = if (rangeStart > 0L) 206 else 200,
                    totalBytes = body.size.toLong(),
                    body = ByteArrayInputStream(body)
                )
            }
        }
        val managerB = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = sourceB,
            ioDispatcher = Dispatchers.IO
        )

        val resultB = withTimeout(5_000) { managerB.download(specB) }

        assertTrue("next download must resume and install", resultB.isSuccess)
        assertEquals(half.toLong(), requestedRange)
        assertTrue(managerB.isInstalled(specB))
        assertTrue(managerB.modelFile(specB).readBytes().contentEquals(payload))
        assertFalse(managerB.partFile(specB).exists())
        assertEquals(
            setOf("late.onnx", ".probe.properties"),
            managerB.modelDir(specB).listFiles()?.map { it.name }?.toSet()
        )
    }

    @Test
    fun shouldAcceptOnlyOnnxSuffixes_whenValidatingImportNames() {
        assertTrue(isOnnxModelFileName("model.onnx"))
        assertTrue(isOnnxModelFileName("MODEL.ONNX"))
        assertFalse(isOnnxModelFileName("model.tflite"))
        assertFalse(isOnnxModelFileName(null))
    }


    @Test
    fun shouldNotBlockNewShowOrApplyStalePromotion_whenCancelledFromAnotherThreadDuringPromote() {
        val spec = spec(listOf(primary))
        val oldBytes = ByteArray(payload.size) { 7 }
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined,
            digest = { AiModelTransferHelper.sha256Of(it) }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val barHost = RecordingBarHost()
        val cancelCount = AtomicReference(0)
        val bar = AiInferenceBarController(barHost) { cancelCount.set(1) }
        val runA = bar.show("run A", initialProgress = 10)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.afterPromoteHook = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val resultRef = AtomicReference<Result<File>?>()
        val worker = Thread {
            resultRef.set(
                runBlocking {
                    manager.downloadWithRunState(
                        spec = spec,
                        forceRedownload = true,
                        isRunCurrent = { bar.isRunCurrent(runA) },
                        commitRunIfCurrent = { bar.commitRunIfCurrent(runA) }
                    )
                }
            )
        }
        worker.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val startNanos = System.nanoTime()
        val runB = bar.show("run B", initialProgress = 20)
        val showElapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
        assertTrue("new show must not wait on promote IO, took ${showElapsedMs}ms", showElapsedMs < 2_000L)
        assertEquals(runB, bar.activeRunId)
        assertTrue(bar.isRunning)
        assertEquals("run B", barHost.labelText.toString())
        assertEquals(20, barHost.progressValue)

        release.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        val result = checkNotNull(resultRef.get())
        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(manager.partFile(spec).isFile)
        assertTrue(manager.partFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(
            manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false
        )
        assertEquals(runB, bar.activeRunId)
        assertTrue(bar.isVisible)
        assertTrue(bar.isRunning)
        assertEquals(20, bar.progress)
        assertEquals(0, cancelCount.get())
    }

    @Test
    fun shouldNotBlockCancelOrApplyStalePromotion_whenCancelledFromAnotherThreadDuringPromote() {
        val spec = spec(listOf(primary))
        val oldBytes = ByteArray(payload.size) { 7 }
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined,
            digest = { AiModelTransferHelper.sha256Of(it) }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val barHost = RecordingBarHost()
        val cancelCount = AtomicReference(0)
        val bar = AiInferenceBarController(barHost) { cancelCount.set(1) }
        val runA = bar.show("run A", initialProgress = 10)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.afterPromoteHook = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val resultRef = AtomicReference<Result<File>?>()
        val worker = Thread {
            resultRef.set(
                runBlocking {
                    manager.downloadWithRunState(
                        spec = spec,
                        forceRedownload = true,
                        isRunCurrent = { bar.isRunCurrent(runA) },
                        commitRunIfCurrent = { bar.commitRunIfCurrent(runA) }
                    )
                }
            )
        }
        worker.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        val cancelStart = System.nanoTime()
        val cancelThread = Thread { bar.cancel() }
        cancelThread.start()
        cancelThread.join(1_000)
        val cancelElapsedMs = (System.nanoTime() - cancelStart) / 1_000_000L
        assertFalse("cancel must complete while promote is blocked", cancelThread.isAlive)
        assertTrue("cancel must not wait on promote IO, took ${cancelElapsedMs}ms", cancelElapsedMs < 2_000L)
        assertEquals(1, cancelCount.get())
        assertFalse(bar.isVisible)

        release.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        val result = checkNotNull(resultRef.get())
        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(
            manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false
        )
        assertFalse(bar.isVisible)
    }

    @Test
    fun shouldSerializeSameModelPromotions_whenFirstPromotionBlocksBeforeCommit() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val payloadA = payload.copyOf()
        val payloadB = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val specA = spec(listOf(primary), sha256 = sha256Of(payloadA))
        val specB = spec(listOf(primary), sha256 = sha256Of(payloadB))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payloadA))),
            ioDispatcher = Dispatchers.Unconfined
        )
        manager.modelFile(specA).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val bar = AiInferenceBarController(RecordingBarHost()) { }
        val runA = bar.show("run A", initialProgress = 10)
        val afterCalls = AtomicInteger(0)
        val aPromoted = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        val observedBeforePromotion = CopyOnWriteArrayList<Int>()
        manager.beforePromoteHook = {
            val first = manager.modelFile(specA)
                .takeIf { it.isFile }
                ?.readBytes()
                ?.firstOrNull()
                ?.toInt() ?: -1
            observedBeforePromotion += first
        }
        manager.afterPromoteHook = {
            if (afterCalls.getAndIncrement() == 0) {
                aPromoted.countDown()
                releaseA.await(5, TimeUnit.SECONDS)
            }
        }
        val resultA = AtomicReference<Result<File>?>()
        val workerA = Thread {
            resultA.set(
                runBlocking {
                    manager.downloadWithRunState(
                        spec = specA,
                        forceRedownload = true,
                        isRunCurrent = { bar.isRunCurrent(runA) },
                        commitRunIfCurrent = { bar.commitRunIfCurrent(runA) }
                    )
                }
            )
        }
        workerA.start()
        assertTrue(aPromoted.await(5, TimeUnit.SECONDS))

        val runB = bar.show("run B", initialProgress = 20)
        val bLockAttempted = CountDownLatch(1)
        manager.beforeFileLockAttemptHook = { bLockAttempted.countDown() }
        val resultB = AtomicReference<Result<File>?>()
        val workerB = Thread {
            resultB.set(
                runBlocking {
                    manager.importLocalWithRunState(
                        spec = specB,
                        input = ByteArrayInputStream(payloadB),
                        isRunCurrent = { bar.isRunCurrent(runB) },
                        commitRunIfCurrent = { bar.commitRunIfCurrent(runB) }
                    )
                }
            )
        }
        try {
            workerB.start()
            assertTrue("B must reach the model file lock", bLockAttempted.await(5, TimeUnit.SECONDS))
            manager.beforeFileLockAttemptHook = null
            awaitWaitingForModelFileLock(
                manager = manager,
                spec = specA,
                thread = workerB,
                message = "B must be queued on A's model file lock"
            )
            assertNull("B must wait for A's file transaction", resultB.get())
            assertEquals(1, observedBeforePromotion.size)
            assertTrue(manager.modelFile(specA).readBytes().contentEquals(payloadA))
            releaseA.countDown()
            workerA.join(5_000)
            workerB.join(5_000)
            assertFalse(workerA.isAlive)
            assertFalse(workerB.isAlive)
        } finally {
            manager.beforeFileLockAttemptHook = null
            releaseA.countDown()
        }
        val firstResult = checkNotNull(resultA.get())
        val secondResult = checkNotNull(resultB.get())
        assertTrue(firstResult.isFailure)
        assertTrue(secondResult.isSuccess)
        assertEquals(
            listOf(oldBytes[0].toInt(), oldBytes[0].toInt()),
            observedBeforePromotion.toList()
        )
        assertTrue(manager.modelFile(specB).readBytes().contentEquals(payloadB))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(specB).outcome)
        assertEquals(
            setOf(specB.fileName, ".probe.properties"),
            manager.modelDir(specB).listFiles()?.map { it.name }?.toSet()
        )
    }

    @Test
    fun shouldKeepOldModel_whenFirstPromotionRollsBackAndWaitingSecondInstallAborts() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val payloadB = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val specA = spec(listOf(primary))
        val specB = spec(listOf(primary), sha256 = sha256Of(payloadB))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined
        )
        manager.modelFile(specA).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val aCurrent = AtomicBoolean(true)
        val bCurrent = AtomicBoolean(true)
        val aPromoted = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        manager.afterPromoteHook = {
            aPromoted.countDown()
            releaseA.await(5, TimeUnit.SECONDS)
        }
        val resultA = AtomicReference<Result<File>?>()
        val workerA = Thread {
            resultA.set(
                runBlocking {
                    manager.downloadWithRunState(
                        spec = specA,
                        forceRedownload = true,
                        isRunCurrent = { aCurrent.get() },
                        commitRunIfCurrent = { aCurrent.get() }
                    )
                }
            )
        }
        workerA.start()
        assertTrue(aPromoted.await(5, TimeUnit.SECONDS))
        aCurrent.set(false)

        val bLockAttempted = CountDownLatch(1)
        manager.beforeFileLockAttemptHook = { bLockAttempted.countDown() }
        val resultB = AtomicReference<Result<File>?>()
        val workerB = Thread {
            resultB.set(
                runBlocking {
                    manager.importLocalWithRunState(
                        spec = specB,
                        input = ByteArrayInputStream(payloadB),
                        isRunCurrent = { bCurrent.get() },
                        commitRunIfCurrent = { bCurrent.get() }
                    )
                }
            )
        }
        try {
            workerB.start()
            assertTrue("B must reach the model file lock", bLockAttempted.await(5, TimeUnit.SECONDS))
            manager.beforeFileLockAttemptHook = null
            awaitWaitingForModelFileLock(
                manager = manager,
                spec = specA,
                thread = workerB,
                message = "B must be queued on A's model file lock"
            )
            bCurrent.set(false)
            assertNull("B must wait for A's file transaction", resultB.get())
            releaseA.countDown()
            workerA.join(5_000)
            workerB.join(5_000)
            assertFalse(workerA.isAlive)
            assertFalse(workerB.isAlive)
        } finally {
            manager.beforeFileLockAttemptHook = null
            releaseA.countDown()
        }
        assertTrue(checkNotNull(resultA.get()).isFailure)
        assertTrue(checkNotNull(resultB.get()).isFailure)
        assertTrue(manager.modelFile(specA).readBytes().contentEquals(oldBytes))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(specA).outcome)
        val files = manager.modelDir(specA).listFiles()?.map { it.name }?.toSet().orEmpty()
        assertTrue(files.none { it.contains(".bak-") || it.startsWith(".import-") })
        assertTrue(manager.partFile(specA).readBytes().contentEquals(payload))
    }

    @Test
    fun shouldRestoreOldModelAndRecordFailureProbe_whenPromoteSwapFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.promoteFileOverride = { _, _ -> false }

        val result = runBlocking {
            manager.download(spec, forceRedownload = true)
        }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        val probe = manager.lastProbeResult(spec)
        assertEquals(AiModelProbeOutcome.FAILED, probe.outcome)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, probe.failureReason)
        assertTrue(
            manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false
        )
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldNotBlockShowOrCancel_whenSameModelFileTransactionBlocks() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val cancelCalls = AtomicInteger(0)
        val bar = AiInferenceBarController(RecordingBarHost()) { cancelCalls.incrementAndGet() }
        val runA = bar.show("run A", initialProgress = 10)
        val aPromoted = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        manager.afterPromoteHook = {
            aPromoted.countDown()
            releaseA.await(5, TimeUnit.SECONDS)
        }
        val resultA = AtomicReference<Result<File>?>()
        val workerA = Thread {
            resultA.set(
                runBlocking {
                    manager.downloadWithRunState(
                        spec = spec,
                        forceRedownload = true,
                        isRunCurrent = { bar.isRunCurrent(runA) },
                        commitRunIfCurrent = { bar.commitRunIfCurrent(runA) }
                    )
                }
            )
        }
        val bLockAttempted = CountDownLatch(1)
        val resultB = AtomicReference<Result<File>?>()
        val workerB = Thread {
            resultB.set(
                runBlocking {
                    manager.importLocal(spec, ByteArrayInputStream(payload))
                }
            )
        }
        try {
            workerA.start()
            assertTrue(aPromoted.await(5, TimeUnit.SECONDS))
            manager.beforeFileLockAttemptHook = { bLockAttempted.countDown() }
            workerB.start()
            assertTrue("B must reach the model file lock", bLockAttempted.await(5, TimeUnit.SECONDS))
            manager.beforeFileLockAttemptHook = null
            awaitWaitingForModelFileLock(
                manager = manager,
                spec = spec,
                thread = workerB,
                message = "B must be queued on A's model file lock"
            )
            assertNull("B must wait for A's file transaction", resultB.get())

            val showStart = System.nanoTime()
            val showThread = Thread { bar.show("run C", initialProgress = 30) }
            showThread.start()
            showThread.join(2_000)
            val showElapsedMs = (System.nanoTime() - showStart) / 1_000_000L
            assertFalse("show must not wait for model file IO", showThread.isAlive)
            assertTrue("show took ${showElapsedMs}ms", showElapsedMs < 2_000L)

            val cancelStart = System.nanoTime()
            val cancelThread = Thread { bar.cancel() }
            cancelThread.start()
            cancelThread.join(2_000)
            val cancelElapsedMs = (System.nanoTime() - cancelStart) / 1_000_000L
            assertFalse("cancel must not wait for model file IO", cancelThread.isAlive)
            assertTrue("cancel took ${cancelElapsedMs}ms", cancelElapsedMs < 2_000L)
            assertEquals(1, cancelCalls.get())

            releaseA.countDown()
            workerA.join(5_000)
            workerB.join(5_000)
            assertFalse(workerA.isAlive)
            assertFalse(workerB.isAlive)
        } finally {
            manager.beforeFileLockAttemptHook = null
            releaseA.countDown()
        }
        assertTrue(checkNotNull(resultA.get()).isFailure)
        assertTrue(checkNotNull(resultB.get()).isSuccess)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
        assertEquals(
            setOf(spec.fileName, ".probe.properties"),
            manager.modelDir(spec).listFiles()?.map { it.name }?.toSet()
        )
    }

    @Test
    fun shouldPromoteOnlyOwnVerifiedStaging_whenAnotherDownloadRewritesTheSharedPart() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val corrupt = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val spec = spec(listOf(primary))
        val managerA = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined
        )
        val bBodyStarted = CountDownLatch(1)
        val bBodyGate = CountDownLatch(1)
        val corruptFinished = CountDownLatch(1)
        val corruptBody = object : InputStream() {
            private val delegate = ByteArrayInputStream(corrupt)
            private var started = false
            override fun read(): Int = read(ByteArray(1), 0, 1)
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (!started) {
                    started = true
                    bBodyStarted.countDown()
                    bBodyGate.await(5, TimeUnit.SECONDS)
                }
                val read = delegate.read(buffer, offset, length)
                if (delegate.available() == 0) corruptFinished.countDown()
                return read
            }
        }
        val managerB = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(
                mapOf(primary to Mirror(corrupt, bodyOverride = { corruptBody }))
            ),
            ioDispatcher = Dispatchers.Unconfined
        )
        managerA.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val aBeforePromote = CountDownLatch(1)
        val releaseA = CountDownLatch(1)
        managerA.beforePromoteHook = {
            aBeforePromote.countDown()
            releaseA.await(5, TimeUnit.SECONDS)
        }
        val resultA = AtomicReference<Result<File>?>()
        val workerA = Thread {
            resultA.set(
                runBlocking {
                    managerA.download(spec, forceRedownload = true)
                }
            )
        }
        val bCurrent = AtomicBoolean(true)
        val resultB = AtomicReference<Result<File>?>()
        val workerB = Thread {
            resultB.set(
                runBlocking {
                    managerB.downloadWithRunState(
                        spec = spec,
                        forceRedownload = true,
                        isRunCurrent = { bCurrent.get() }
                    )
                }
            )
        }
        try {
            workerB.start()
            assertTrue("B must reach its transfer body", bBodyStarted.await(5, TimeUnit.SECONDS))
            workerA.start()
            assertTrue(aBeforePromote.await(5, TimeUnit.SECONDS))
            bBodyGate.countDown()
            assertTrue("B must finish writing its own staging file", corruptFinished.await(5, TimeUnit.SECONDS))
            bCurrent.set(false)
            releaseA.countDown()
            workerA.join(5_000)
            workerB.join(5_000)
            assertFalse(workerA.isAlive)
            assertFalse(workerB.isAlive)
        } finally {
            bBodyGate.countDown()
            bCurrent.set(false)
            releaseA.countDown()
        }
        assertTrue(checkNotNull(resultA.get()).isSuccess)
        assertTrue(checkNotNull(resultB.get()).isFailure)
        assertTrue(managerA.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, managerA.lastProbeResult(spec).outcome)
        assertTrue(managerA.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldKeepOldProbeAndModel_whenSuccessProbeWriteFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=SUCCEEDED\nprobedAt=123\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        manager.beforeSuccessProbeRecordHook = { throw IOException("probe write failed") }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertEquals(
            AiModelProbeOutcome.SUCCEEDED,
            manager.lastProbeResult(spec).outcome
        )
        assertEquals(123L, manager.lastProbeResult(spec).probedAtMillis)
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertTrue(manager.partFile(spec).readBytes().contentEquals(payload))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldLeaveNoProbe_whenSuccessProbeWriteFailsAndNoProbeExisted() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.beforeSuccessProbeRecordHook = { throw IOException("probe write failed") }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertFalse(File(manager.modelDir(spec), ".probe.properties").exists())
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldRestoreOldModelAndProbe_whenRunInvalidatesAfterProbeWrittenBeforeBackupDelete() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        var current = true
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.beforeSuccessProbeRecordHook = { current = false }

        val result = runBlocking {
            manager.downloadWithRunState(
                spec = spec,
                forceRedownload = true,
                isRunCurrent = { current },
                commitRunIfCurrent = { current }
            )
        }

        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(manager.partFile(spec).readBytes().contentEquals(payload))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldKeepOldProbeAndModel_whenExceptionOccursBeforeBackupDelete() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=777\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        manager.beforeBackupDeleteHook = { throw IllegalStateException("backup cleanup failed") }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertEquals(AiModelProbeOutcome.FAILED, manager.lastProbeResult(spec).outcome)
        assertEquals(AiModelFailureReason.SOURCE_GONE, manager.lastProbeResult(spec).failureReason)
        assertTrue(manager.partFile(spec).readBytes().contentEquals(payload))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldKeepOldProbeAndModel_whenProbeSnapshotReadFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=SUCCEEDED\nprobedAt=456\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        manager.beforeProbeSnapshotHook = { throw IOException("probe snapshot read failed") }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertEquals(456L, manager.lastProbeResult(spec).probedAtMillis)
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldNotOverwriteProtectedPartOrCacheUnverifiedBytes_whenStaleADownloadIsLate() {
        val half = payload.size / 2
        val bPartBytes = payload.copyOfRange(0, half)
        val corrupt = payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
        val spec = spec(listOf(primary))
        val aBodyStarted = CountDownLatch(1)
        val aBodyGate = CountDownLatch(1)
        val aBody = object : InputStream() {
            private val delegate = ByteArrayInputStream(corrupt)
            private var started = false
            override fun read(): Int = read(ByteArray(1), 0, 1)
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (!started) {
                    started = true
                    aBodyStarted.countDown()
                    aBodyGate.await(5, TimeUnit.SECONDS)
                }
                return delegate.read(buffer, offset, length)
            }
        }
        val managerA = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(
                mapOf(primary to Mirror(corrupt, bodyOverride = { aBody }))
            ),
            ioDispatcher = Dispatchers.Unconfined
        )
        val bSource = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val managerB = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = bSource,
            ioDispatcher = Dispatchers.Unconfined
        )
        val aCurrent = AtomicBoolean(true)
        val resultA = AtomicReference<Result<File>?>()
        val workerA = Thread {
            resultA.set(
                runBlocking {
                    managerA.downloadWithRunState(
                        spec = spec,
                        forceRedownload = true,
                        isRunCurrent = { aCurrent.get() }
                    )
                }
            )
        }
        try {
            workerA.start()
            assertTrue("A must reach its transfer body", aBodyStarted.await(5, TimeUnit.SECONDS))
            managerB.partFile(spec).apply {
                parentFile?.mkdirs()
                writeBytes(bPartBytes)
            }
            aCurrent.set(false)
            aBodyGate.countDown()
            workerA.join(5_000)
            assertFalse(workerA.isAlive)
        } finally {
            aBodyGate.countDown()
            aCurrent.set(false)
        }
        assertTrue(checkNotNull(resultA.get()).isFailure)
        assertFalse(managerA.modelFile(spec).exists())
        assertTrue(managerB.partFile(spec).readBytes().contentEquals(bPartBytes))
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)

        val resultB = runBlocking { managerB.download(spec) }

        assertTrue(resultB.isSuccess)
        assertEquals(listOf(primary to half.toLong()), bSource.requests)
        assertTrue(managerB.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, managerB.lastProbeResult(spec).outcome)
        assertFalse(managerB.partFile(spec).exists())
    }

    @Test
    fun shouldAbortBeforePromote_whenCoroutineCancelledRightAfterVerification() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val jobRef = AtomicReference<Job?>()
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined,
            digest = { file ->
                val hash = AiModelTransferHelper.sha256Of(file)
                jobRef.get()?.cancel()
                hash
            }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }

        var caught: Throwable? = null
        try {
            runBlocking {
                jobRef.set(currentCoroutineContext()[Job])
                manager.download(spec, forceRedownload = true)
            }
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldKeepOldModelAndProbe_whenCoroutineCancelledRightBeforeProbeRecord() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=SUCCEEDED\nprobedAt=321\n".toByteArray()
        val spec = spec(listOf(primary))
        val jobRef = AtomicReference<Job?>()
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined,
            digest = { AiModelTransferHelper.sha256Of(it) }
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        manager.beforeSuccessProbeRecordHook = { jobRef.get()?.cancel() }

        var caught: Throwable? = null
        try {
            runBlocking {
                jobRef.set(currentCoroutineContext()[Job])
                manager.download(spec, forceRedownload = true)
            }
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldKeepOldProbeAndModel_whenSnapshotPathIsNotAReadableFile() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val probePath = File(manager.modelDir(spec), ".probe.properties")
        assertTrue(probePath.mkdirs())

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue("old probe path must not be deleted", probePath.isDirectory)
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldRetainBackupAndMarker_whenProbeRestoreFails_untilRetrySucceeds() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=111\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        var current = true
        var failRestore = true
        manager.beforeBackupDeleteHook = { current = false }
        manager.beforeProbeRestoreHook = {
            if (failRestore) {
                failRestore = false
                throw IOException("probe restore failed")
            }
        }

        val result = runBlocking {
            manager.downloadWithRunState(
                spec = spec,
                forceRedownload = true,
                isRunCurrent = { current },
                commitRunIfCurrent = { current }
            )
        }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertFalse(File(manager.modelDir(spec), ".probe.properties").exists())
        assertEquals(AiModelProbeOutcome.FAILED, manager.lastProbeResult(spec).outcome)
        assertEquals(AiModelFailureReason.SOURCE_GONE, manager.lastProbeResult(spec).failureReason)
        assertTrue(manager.hasPendingRecovery(spec))
        val backup = manager.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
        assertTrue(checkNotNull(backup).isFile)

        assertTrue(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertFalse(checkNotNull(backup).exists())
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)

        current = true
        val next = runBlocking { manager.download(spec, forceRedownload = true) }
        assertTrue(next.isSuccess)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldRetainBackupAndMarker_whenBackupRestoreFails_untilRetrySucceeds() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=222\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        var current = true
        var failRestore = true
        manager.beforeBackupDeleteHook = { current = false }
        manager.backupRestoreOverride = { backup, finalFile ->
            if (failRestore) {
                failRestore = false
                false
            } else {
                backup.copyTo(finalFile, overwrite = true).isFile
            }
        }

        val result = runBlocking {
            manager.downloadWithRunState(
                spec = spec,
                forceRedownload = true,
                isRunCurrent = { current },
                commitRunIfCurrent = { current }
            )
        }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertFalse(manager.modelFile(spec).exists())
        assertTrue(manager.modelDir(spec).listFiles()?.any { it.name.contains(".bak-") } == true)
        assertTrue(manager.hasPendingRecovery(spec))
        assertFalse(File(manager.modelDir(spec), ".probe.properties").exists())
        assertEquals(AiModelProbeOutcome.FAILED, manager.lastProbeResult(spec).outcome)

        assertTrue(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldKeepOldProbeAndModel_whenSnapshotInspectionThrowsAccessError() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=SUCCEEDED\nprobedAt=333\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val probeFile = File(manager.modelDir(spec), ".probe.properties").apply {
            writeBytes(oldProbeBytes)
        }
        manager.beforeProbeSnapshotHook = { throw SecurityException("probe access denied") }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(probeFile.readBytes().contentEquals(oldProbeBytes))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldNotTouchProtectedPart_whenStaleAWasWaitingAtSeedLock() {
        val half = payload.size / 2
        val bPartBytes = payload.copyOfRange(0, half)
        val spec = spec(listOf(primary))
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined
        )
        val seedEntered = CountDownLatch(1)
        val releaseSeed = CountDownLatch(1)
        manager.beforeSeedDownloadStagingHook = {
            seedEntered.countDown()
            releaseSeed.await(5, TimeUnit.SECONDS)
        }
        val aCurrent = AtomicBoolean(true)
        val resultA = AtomicReference<Result<File>?>()
        val workerA = Thread {
            resultA.set(
                runBlocking {
                    manager.downloadWithRunState(
                        spec = spec,
                        forceRedownload = true,
                        isRunCurrent = { aCurrent.get() }
                    )
                }
            )
        }
        val blockerInside = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val blocker = Thread {
            manager.withModelFileLockForTesting(spec) {
                manager.partFile(spec).apply {
                    parentFile?.mkdirs()
                    writeBytes(bPartBytes)
                }
                blockerInside.countDown()
                releaseBlocker.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            workerA.start()
            assertTrue("A must reach seedDownloadStagingFromPart", seedEntered.await(5, TimeUnit.SECONDS))
            blocker.start()
            assertTrue("blocker must own B's .part under the seed lock", blockerInside.await(5, TimeUnit.SECONDS))
            manager.beforeSeedDownloadStagingHook = null
            releaseSeed.countDown()
            awaitWaitingForModelFileLock(
                manager = manager,
                spec = spec,
                thread = workerA,
                message = "A must be queued on the seed model file lock"
            )
            aCurrent.set(false)
            releaseBlocker.countDown()
            blocker.join(5_000)
            workerA.join(5_000)
            assertFalse(blocker.isAlive)
            assertFalse(workerA.isAlive)
        } finally {
            manager.beforeSeedDownloadStagingHook = null
            aCurrent.set(false)
            releaseSeed.countDown()
            releaseBlocker.countDown()
        }
        assertTrue(checkNotNull(resultA.get()).isFailure)
        assertTrue(manager.partFile(spec).readBytes().contentEquals(bPartBytes))
        assertFalse(manager.modelFile(spec).exists())
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)

        val bSource = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val managerB = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = bSource,
            ioDispatcher = Dispatchers.Unconfined
        )
        val resultB = runBlocking { managerB.download(spec) }
        assertTrue(resultB.isSuccess)
        assertEquals(listOf(primary to half.toLong()), bSource.requests)
        assertTrue(managerB.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, managerB.lastProbeResult(spec).outcome)
        assertFalse(managerB.partFile(spec).exists())
    }

    @Test
    fun shouldNotPublishUnverifiedFullFile_whenCancelledBeforeVerification() {
        val spec = spec(listOf(primary))
        val jobRef = AtomicReference<Job?>()
        val body = object : InputStream() {
            private val delegate = ByteArrayInputStream(payload)
            override fun read(): Int = read(ByteArray(1), 0, 1)
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val read = delegate.read(buffer, offset, length)
                if (read > 0 && delegate.available() == 0) {
                    jobRef.get()?.cancel()
                }
                return read
            }
        }
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(
                mapOf(primary to Mirror(payload, bodyOverride = { body }))
            ),
            ioDispatcher = Dispatchers.Unconfined
        )

        var caught: Throwable? = null
        try {
            runBlocking {
                jobRef.set(currentCoroutineContext()[Job])
                manager.download(spec)
            }
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertFalse(manager.modelFile(spec).exists())
        assertFalse(manager.partFile(spec).exists())
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldPublishShortPartialAndResume_whenCancelledMidTransfer() {
        val half = payload.size / 2
        val spec = spec(listOf(primary))
        val cancellation = AiModelDownloadCancellation()
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(
                mapOf(
                    primary to Mirror(
                        payload,
                        bodyOverride = { CancellingBody(payload, half, cancellation) }
                    )
                )
            ),
            ioDispatcher = Dispatchers.Unconfined
        )

        val cancelled = runBlocking { manager.download(spec, cancellation = cancellation) }

        assertTrue(cancelled.isFailure)
        assertEquals(half.toLong(), manager.partFile(spec).length())
        val resumeSource = FakeHttpSource(mapOf(primary to Mirror(payload)))
        val resumed = runBlocking {
            AiModelDownloadManager(
                modelsRootDir = tempDir,
                http = resumeSource,
                ioDispatcher = Dispatchers.Unconfined
            ).download(spec)
        }
        assertTrue(resumed.isSuccess)
        assertEquals(listOf(primary to half.toLong()), resumeSource.requests)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
        assertFalse(manager.partFile(spec).exists())
    }

    @Test
    fun shouldNotRecordFailureProbe_whenCancelledDuringLastMirrorFailure() {
        val spec = spec(listOf(primary, secondary))
        val jobRef = AtomicReference<Job?>()
        val source = FakeHttpSource(
            mapOf(
                primary to Mirror(payload, statusCode = 404),
                secondary to Mirror(
                    payload,
                    failure = IOException("last mirror failed"),
                    onOpen = { jobRef.get()?.cancel() }
                )
            )
        )
        val manager = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = source,
            ioDispatcher = Dispatchers.Unconfined
        )

        var caught: Throwable? = null
        try {
            runBlocking {
                jobRef.set(currentCoroutineContext()[Job])
                manager.download(spec)
            }
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        assertFalse(manager.modelFile(spec).exists())
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldRollbackWithoutCommitOrFailureProbe_whenCancelledInBackupDeleteHook() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=444\n".toByteArray()
        val spec = spec(listOf(primary))
        val jobRef = AtomicReference<Job?>()
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        manager.beforeBackupDeleteHook = { jobRef.get()?.cancel() }

        var caught: Throwable? = null
        try {
            runBlocking {
                jobRef.set(currentCoroutineContext()[Job])
                manager.download(spec, forceRedownload = true)
            }
        } catch (cancelled: CancellationException) {
            caught = cancelled
        }

        assertTrue(caught is CancellationException)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldRollbackWithoutCommitOrFailureProbe_whenRunInvalidatedInBackupDeleteHook() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=555\n".toByteArray()
        val spec = spec(listOf(primary))
        var current = true
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        manager.beforeBackupDeleteHook = { current = false }

        val result = runBlocking {
            manager.downloadWithRunState(
                spec = spec,
                forceRedownload = true,
                isRunCurrent = { current },
                commitRunIfCurrent = { current }
            )
        }

        assertTrue(result.isFailure)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(manager.modelDir(spec), ".probe.properties")
                .readBytes()
                .contentEquals(oldProbeBytes)
        )
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldKeepCommittedNewModelAndProbe_whenCancelledAfterBackupDelete() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=666\n".toByteArray()
        val spec = spec(listOf(primary))
        val jobRef = AtomicReference<Job?>()
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        manager.afterBackupDeleteHook = { jobRef.get()?.cancel() }

        try {
            runBlocking {
                jobRef.set(currentCoroutineContext()[Job])
                manager.download(spec, forceRedownload = true)
            }
        } catch (_: CancellationException) {
            // The backup is already gone, so the commit is irreversible and stays consistent.
        }

        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldAbortWithoutMutation_whenRecoveryJournalWriteFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=888\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val probeFile = File(manager.modelDir(spec), ".probe.properties").apply {
            writeBytes(oldProbeBytes)
        }
        manager.beforeRecoveryJournalWriteHook = { phase ->
            if (phase == AiModelRecoveryPhase.PREPARED) {
                throw IOException("journal write failed")
            }
        }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(probeFile.readBytes().contentEquals(oldProbeBytes))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldRollbackOldModelAndProbe_whenCommitJournalWriteFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=889\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val probeFile = File(manager.modelDir(spec), ".probe.properties").apply {
            writeBytes(oldProbeBytes)
        }
        manager.beforeRecoveryJournalWriteHook = { phase ->
            if (phase == AiModelRecoveryPhase.COMMITTED) {
                throw IOException("commit journal write failed")
            }
        }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(probeFile.readBytes().contentEquals(oldProbeBytes))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldRecoverConsistentlyFromNewInstance_afterCrashAtEveryPromotionStage() {
        val stages = listOf(
            AiModelPromotionStage.JOURNAL_PREPARED,
            AiModelPromotionStage.BACKUP_CREATED,
            AiModelPromotionStage.MODEL_PROMOTED,
            AiModelPromotionStage.PROBE_RECORDED,
            AiModelPromotionStage.COMMIT_LINEARIZED,
            AiModelPromotionStage.COMMITTED_PERSISTED
        )
        for (stage in stages) {
            val root = File(tempDir, "crash-${stage.name}").apply { mkdirs() }
            val oldBytes = ByteArray(payload.size) { 7 }
            val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=900\n".toByteArray()
            val spec = spec(listOf(primary))
            val first = AiModelDownloadManager(
                modelsRootDir = root,
                http = FakeHttpSource(mapOf(primary to Mirror(payload))),
                ioDispatcher = Dispatchers.Unconfined
            )
            first.modelFile(spec).apply {
                parentFile?.mkdirs()
                writeBytes(oldBytes)
            }
            File(first.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
            first.promotionStageHook = { reached ->
                if (reached == stage) throw SimulatedProcessCrashException()
            }

            var crashed = false
            try {
                runBlocking { first.download(spec, forceRedownload = true) }
            } catch (_: SimulatedProcessCrashException) {
                crashed = true
            }
            assertTrue("$stage must simulate a crash", crashed)
            first.promotionStageHook = null
            assertTrue("$stage must leave a durable journal", first.hasPendingRecovery(spec))

            val second = AiModelDownloadManager(
                modelsRootDir = root,
                http = FakeHttpSource(emptyMap()),
                ioDispatcher = Dispatchers.Unconfined
            )
            assertTrue("$stage must recover in a new instance", second.retryPendingRecovery(spec))
            assertFalse(second.hasPendingRecovery(spec))
            if (stage == AiModelPromotionStage.COMMIT_LINEARIZED ||
                stage == AiModelPromotionStage.COMMITTED_PERSISTED
            ) {
                assertTrue(second.modelFile(spec).readBytes().contentEquals(payload))
                assertEquals(AiModelProbeOutcome.SUCCEEDED, second.lastProbeResult(spec).outcome)
            } else {
                assertTrue(second.modelFile(spec).readBytes().contentEquals(oldBytes))
                assertTrue(
                    File(second.modelDir(spec), ".probe.properties")
                        .readBytes()
                        .contentEquals(oldProbeBytes)
                )
            }
            assertTrue(second.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
            assertFalse(File(second.modelDir(spec), ".recovery.properties").exists())
            assertTrue(root.listFiles()?.none { it.name.startsWith(".download-") } != false)
        }
    }

    @Test
    fun shouldPreservePendingRecovery_whenImportRunsBeforeRecoveryCompletes() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=901\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        var current = true
        var failRestore = true
        manager.beforeBackupDeleteHook = { current = false }
        manager.beforeProbeRestoreHook = {
            if (failRestore) {
                failRestore = false
                throw IOException("probe restore failed")
            }
        }
        val failed = runBlocking {
            manager.downloadWithRunState(
                spec = spec,
                forceRedownload = true,
                isRunCurrent = { current },
                commitRunIfCurrent = { current }
            )
        }
        assertTrue(failed.isFailure)
        assertTrue(manager.hasPendingRecovery(spec))
        manager.beforeBackupDeleteHook = null
        val backup = manager.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
        assertTrue(checkNotNull(backup).isFile)

        manager.beforeProbeRestoreHook = { throw IOException("still failing") }
        val blockedImport = runBlocking {
            manager.importLocal(spec, ByteArrayInputStream(payload))
        }

        assertTrue(blockedImport.isFailure)
        assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(blockedImport))
        assertTrue(manager.hasPendingRecovery(spec))
        assertTrue(checkNotNull(backup).isFile)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))

        manager.beforeProbeRestoreHook = null
        val succeededImport = runBlocking {
            manager.importLocal(spec, ByteArrayInputStream(payload))
        }
        assertTrue(succeededImport.isSuccess)
        assertFalse(manager.hasPendingRecovery(spec))
        assertFalse(checkNotNull(backup).exists())
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
    }

    @Test
    fun shouldBlockConcurrentDownloadAfterEntryCheck_whenPendingRecoveryAppearsBeforeCommit() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=902\n".toByteArray()
        val spec = spec(listOf(primary))
        val managerA = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(mapOf(primary to Mirror(payload))),
            ioDispatcher = Dispatchers.Unconfined
        )
        managerA.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(managerA.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        val seedEntered = CountDownLatch(1)
        val releaseSeed = CountDownLatch(1)
        managerA.beforeSeedDownloadStagingHook = {
            seedEntered.countDown()
            releaseSeed.await(5, TimeUnit.SECONDS)
        }
        managerA.beforeProbeRestoreHook = { throw IOException("A recovery failure") }
        val resultA = AtomicReference<Result<File>?>()
        val workerA = Thread {
            resultA.set(
                runBlocking {
                    managerA.download(spec, forceRedownload = true)
                }
            )
        }
        try {
            workerA.start()
            assertTrue("A must pass entry recovery and reach seed", seedEntered.await(5, TimeUnit.SECONDS))
            val managerB = AiModelDownloadManager(
                modelsRootDir = tempDir,
                http = FakeHttpSource(mapOf(primary to Mirror(payload))),
                ioDispatcher = Dispatchers.Unconfined
            )
            var currentB = true
            managerB.beforeBackupDeleteHook = { currentB = false }
            managerB.beforeProbeRestoreHook = { throw IOException("B restore failure") }
            val failedB = runBlocking {
                managerB.downloadWithRunState(
                    spec = spec,
                    forceRedownload = true,
                    isRunCurrent = { currentB },
                    commitRunIfCurrent = { currentB }
                )
            }
            assertTrue(failedB.isFailure)
            assertTrue(managerB.hasPendingRecovery(spec))
            val backup = managerB.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
            assertTrue(checkNotNull(backup).isFile)
            releaseSeed.countDown()
            workerA.join(5_000)
            assertFalse(workerA.isAlive)
            assertTrue(checkNotNull(resultA.get()).isFailure)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(checkNotNull(resultA.get())))
            assertTrue(managerA.hasPendingRecovery(spec))
            assertTrue(checkNotNull(backup).isFile)
            assertTrue(managerA.modelFile(spec).readBytes().contentEquals(oldBytes))

            managerA.beforeSeedDownloadStagingHook = null
            managerA.beforeProbeRestoreHook = null
            assertTrue(managerA.retryPendingRecovery(spec))
            val recovered = runBlocking { managerA.download(spec, forceRedownload = true) }
            assertTrue(recovered.isSuccess)
            assertFalse(managerA.hasPendingRecovery(spec))
            assertTrue(managerA.modelFile(spec).readBytes().contentEquals(payload))
            assertEquals(AiModelProbeOutcome.SUCCEEDED, managerA.lastProbeResult(spec).outcome)
            assertFalse(checkNotNull(backup).exists())
        } finally {
            managerA.beforeSeedDownloadStagingHook = null
            releaseSeed.countDown()
        }
    }

    @Test
    fun shouldPreserveJournalAndBackup_whenNonEnoentDeleteFailsDuringRecovery() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=903\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        var current = true
        manager.beforeBackupDeleteHook = { current = false }
        manager.beforeProbeRestoreHook = { throw IOException("probe restore failed") }
        val failed = runBlocking {
            manager.downloadWithRunState(
                spec = spec,
                forceRedownload = true,
                isRunCurrent = { current },
                commitRunIfCurrent = { current }
            )
        }
        assertTrue(failed.isFailure)
        assertTrue(manager.hasPendingRecovery(spec))
        val backup = manager.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
        assertTrue(checkNotNull(backup).isFile)
        manager.beforeProbeRestoreHook = null

        AiModelPathInspector.deleteOverride = { target ->
            if (target.name == checkNotNull(backup).name) {
                AiModelDeleteOutcome.Failed(IOException("permission denied deleting backup"))
            } else {
                null
            }
        }
        try {
            assertFalse(manager.retryPendingRecovery(spec))
            assertTrue(manager.hasPendingRecovery(spec))
            assertTrue(checkNotNull(backup).isFile)
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
            assertTrue(
                File(manager.modelDir(spec), ".probe.properties")
                    .readBytes()
                    .contentEquals(oldProbeBytes)
            )
        } finally {
            AiModelPathInspector.deleteOverride = null
        }
        assertTrue(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertFalse(checkNotNull(backup).exists())
    }

    @Test
    fun shouldKeepCommittedModelAndProbe_whenExceptionOccursAfterBackupDelete() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.afterBackupDeleteHook = { throw IllegalStateException("post cleanup failed") }

        val result = runBlocking { manager.download(spec, forceRedownload = true) }

        assertTrue(result.isSuccess)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
        assertFalse(manager.partFile(spec).exists())
        assertEquals(
            setOf(spec.fileName, ".probe.properties"),
            manager.modelDir(spec).listFiles()?.map { it.name }?.toSet()
        )
        assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
    }

    @Test
    fun shouldRollbackWithoutTouchingOldModel_whenBackupFileFsyncFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        AiModelFileDurability.syncFileHook = { file ->
            if (file.name.contains(".bak-")) throw IOException("backup fsync failed")
        }
        try {
            val result = runBlocking { manager.download(spec, forceRedownload = true) }

            assertTrue(result.isFailure)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
            assertFalse(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
            assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
        } finally {
            AiModelFileDurability.syncFileHook = null
        }
    }

    @Test
    fun shouldRollbackWithoutTouchingOldModel_whenBackupAtomicRenameFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        AiModelFileDurability.atomicReplaceHook = { source, target ->
            if (target.name.contains(".bak-")) {
                false
            } else {
                try {
                    Files.move(
                        source.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    true
                } catch (_: AtomicMoveNotSupportedException) {
                    false
                } catch (_: IOException) {
                    false
                }
            }
        }
        try {
            val result = runBlocking { manager.download(spec, forceRedownload = true) }

            assertTrue(result.isFailure)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
            assertFalse(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
            assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
        } finally {
            AiModelFileDurability.atomicReplaceHook = null
        }
    }

    @Test
    fun shouldRollbackWithoutTouchingOldModel_whenBackupDirectoryFsyncFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        var armDirectoryFailure = false
        manager.backupStageHook = { stage ->
            if (stage == AiModelBackupStage.AFTER_RENAME) armDirectoryFailure = true
        }
        AiModelFileDurability.syncDirectoryHook = {
            if (armDirectoryFailure) throw IOException("backup directory fsync failed")
        }
        try {
            val result = runBlocking { manager.download(spec, forceRedownload = true) }

            assertTrue(result.isFailure)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
            assertFalse(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
            assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
        } finally {
            AiModelFileDurability.syncDirectoryHook = null
        }
    }

    @Test
    fun shouldNotRestoreTruncatedBackup_overPromotedFile_untilBackupIsIntact() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbeBytes = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=910\n".toByteArray()
        val spec = spec(listOf(primary))
        val first = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        first.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(first.modelDir(spec), ".probe.properties").writeBytes(oldProbeBytes)
        first.promotionStageHook = { reached ->
            if (reached == AiModelPromotionStage.MODEL_PROMOTED) {
                throw SimulatedProcessCrashException()
            }
        }
        try {
            runBlocking { first.download(spec, forceRedownload = true) }
        } catch (_: SimulatedProcessCrashException) {
            // Expected crash after promotion but before commit.
        }
        first.promotionStageHook = null
        val backup = first.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
        assertTrue(checkNotNull(backup).isFile)
        backup.writeBytes(oldBytes.copyOf(oldBytes.size / 2))

        val second = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertFalse(second.retryPendingRecovery(spec))
        assertTrue(second.hasPendingRecovery(spec))
        assertTrue(second.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(backup.isFile)

        backup.writeBytes(oldBytes)
        assertTrue(second.retryPendingRecovery(spec))
        assertFalse(second.hasPendingRecovery(spec))
        assertTrue(second.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertFalse(backup.exists())
    }

    @Test
    fun shouldNotTrustFinalAsRecoverySuccess_whenBackupIsCorruptedOrMissing() {
        for (mode in listOf("corrupt", "missing")) {
            val root = File(tempDir, "backup-$mode").apply { mkdirs() }
            val oldBytes = ByteArray(payload.size) { 7 }
            val spec = spec(listOf(primary))
            val first = AiModelDownloadManager(
                modelsRootDir = root,
                http = FakeHttpSource(mapOf(primary to Mirror(payload))),
                ioDispatcher = Dispatchers.Unconfined
            )
            first.modelFile(spec).apply {
                parentFile?.mkdirs()
                writeBytes(oldBytes)
            }
            first.promotionStageHook = { reached ->
                if (reached == AiModelPromotionStage.MODEL_PROMOTED) {
                    throw SimulatedProcessCrashException()
                }
            }
            try {
                runBlocking { first.download(spec, forceRedownload = true) }
            } catch (_: SimulatedProcessCrashException) {
                // Expected crash after promotion but before commit.
            }
            first.promotionStageHook = null
            val backup = first.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
            assertTrue(checkNotNull(backup).isFile)
            if (mode == "corrupt") {
                val corrupt = oldBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
                backup.writeBytes(corrupt)
            } else {
                assertTrue(backup.delete())
            }

            val second = AiModelDownloadManager(
                modelsRootDir = root,
                http = FakeHttpSource(emptyMap()),
                ioDispatcher = Dispatchers.Unconfined
            )
            assertFalse("$mode backup must not be accepted as recovery", second.retryPendingRecovery(spec))
            assertTrue(second.hasPendingRecovery(spec))
            assertTrue(second.modelFile(spec).readBytes().contentEquals(payload))
            if (mode == "corrupt") {
                assertTrue(backup.isFile)
            } else {
                assertFalse(backup.exists())
            }
        }
    }

    @Test
    fun shouldKeepOldModel_whenBackupCorruptedButFinalStillMatchesOldDigest() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val first = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        first.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        first.promotionStageHook = { reached ->
            if (reached == AiModelPromotionStage.BACKUP_CREATED) {
                throw SimulatedProcessCrashException()
            }
        }
        try {
            runBlocking { first.download(spec, forceRedownload = true) }
        } catch (_: SimulatedProcessCrashException) {
            // Expected crash after the durable backup but before promotion.
        }
        first.promotionStageHook = null
        val backup = first.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
        assertTrue(checkNotNull(backup).isFile)
        backup.writeBytes(oldBytes.copyOf(oldBytes.size / 2))

        val second = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertTrue(second.retryPendingRecovery(spec))
        assertFalse(second.hasPendingRecovery(spec))
        assertTrue(second.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertFalse(backup.exists())
    }

    @Test
    fun shouldRetainJournalAndBackup_untilAfterCommittedJournalPersisted() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val first = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        first.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        first.promotionStageHook = { reached ->
            if (reached == AiModelPromotionStage.COMMITTED_PERSISTED) {
                throw SimulatedProcessCrashException()
            }
        }
        try {
            runBlocking { first.download(spec, forceRedownload = true) }
        } catch (_: SimulatedProcessCrashException) {
            // Expected crash after the durable commit journal but before cleanup.
        }
        first.promotionStageHook = null
        val backup = first.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
        assertTrue("backup must still exist before post-commit cleanup", checkNotNull(backup).isFile)
        assertTrue(first.hasPendingRecovery(spec))
        assertTrue(first.modelFile(spec).readBytes().contentEquals(payload))

        val second = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertTrue(second.retryPendingRecovery(spec))
        assertFalse(second.hasPendingRecovery(spec))
        assertTrue(second.modelFile(spec).readBytes().contentEquals(payload))
        assertFalse(backup.exists())
    }

    @Test
    fun shouldKeepCommittedModelAndRetryPostCommitCleanup_whenCleanupFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        AiModelPathInspector.deleteOverride = { target ->
            if (target.name.contains(".bak-")) {
                AiModelDeleteOutcome.Failed(IOException("backup cleanup denied"))
            } else {
                null
            }
        }
        try {
            val result = runBlocking { manager.download(spec, forceRedownload = true) }

            assertTrue(result.isSuccess)
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
            assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
            assertTrue(manager.hasPendingRecovery(spec))
            val backup = manager.modelDir(spec).listFiles()?.firstOrNull { it.name.contains(".bak-") }
            assertTrue(checkNotNull(backup).isFile)

            AiModelPathInspector.deleteOverride = null
            assertTrue(manager.retryPendingRecovery(spec))
            assertFalse(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
            assertFalse(backup.exists())
        } finally {
            AiModelPathInspector.deleteOverride = null
        }
    }

    @Test
    fun shouldKeepCommittedModelAndCleanup_whenCancelledBeforeCleanup() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val jobRef = AtomicReference<Job?>()
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        manager.promotionStageHook = { reached ->
            if (reached == AiModelPromotionStage.COMMITTED_PERSISTED) {
                jobRef.get()?.cancel()
            }
        }
        try {
            runBlocking {
                jobRef.set(currentCoroutineContext()[Job])
                manager.download(spec, forceRedownload = true)
            }
        } catch (_: CancellationException) {
            // Cancellation after the durable commit must not roll the new model back.
        }

        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, manager.lastProbeResult(spec).outcome)
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldQuarantineUnknownJournalAndAllowInstall() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        val journal = File(modelDir, ".recovery.properties")
        journal.writeText(
            "version=999\nphase=PROMOTED\nfinalName=${spec.fileName}\n" +
                "oldModelExisted=false\naction=REMOVE_FINAL\nprobeExisted=false\n"
        )

        val result = runBlocking {
            manager.importLocal(spec, ByteArrayInputStream(payload))
        }

        assertTrue(result.isSuccess)
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
    }

    @Test
    fun shouldQuarantineCorruptJournalAndAllowInstall() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        File(modelDir, ".recovery.properties").writeText(
            "version=2\nphase=NOT_A_PHASE\nfinalName=${spec.fileName}\n" +
                "oldModelExisted=false\naction=REMOVE_FINAL\nprobeExisted=false\n"
        )

        val result = runBlocking {
            manager.importLocal(spec, ByteArrayInputStream(payload))
        }

        assertTrue(result.isSuccess)
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
    }

    @Test
    fun shouldNeverOverwriteOriginalWithUntrustedLegacyBackup() {
        val original = ByteArray(payload.size) { 7 }
        val truncated = original.copyOf(original.size / 2)
        val oldProbe = "outcome=SUCCEEDED\nprobedAt=11\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(original)
        val probeFile = File(modelDir, ".probe.properties").apply { writeBytes(oldProbe) }
        val backup = File(modelDir, "${spec.fileName}.bak-legacy").apply { writeBytes(truncated) }
        File(modelDir, ".recovery.properties").writeText(
            "phase=PROMOTED\nfinalName=${spec.fileName}\n" +
                "stagingName=.download-legacy.part\nbackupName=${backup.name}\n" +
                "oldModelExisted=true\naction=RESTORE_BACKUP\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(original))
        assertTrue(probeFile.readBytes().contentEquals(oldProbe))
        assertTrue(backup.readBytes().contentEquals(truncated))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
        assertTrue(manager.retryPendingRecovery(spec))
    }

    @Test
    fun shouldNotRestoreUntrustedLegacyBackup_whenOriginalIsMissing() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        val backup = File(modelDir, "${spec.fileName}.bak-legacy").apply { writeBytes(oldBytes) }
        File(modelDir, ".recovery.properties").writeText(
            "phase=PROMOTED\nfinalName=${spec.fileName}\n" +
                "stagingName=.download-legacy.part\nbackupName=${backup.name}\n" +
                "oldModelExisted=true\naction=RESTORE_BACKUP\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertFalse(manager.modelFile(spec).exists())
        assertTrue(backup.isFile)
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
    }

    @Test
    fun shouldMigrateCompleteLegacyJournalWithoutOldModel() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(payload)
        val staging = File(tempDir, ".download-legacy.part").apply { writeBytes(payload) }
        File(modelDir, ".recovery.properties").writeText(
            "phase=PROMOTED\nfinalName=${spec.fileName}\n" +
                "stagingName=${staging.name}\noldModelExisted=false\naction=REMOVE_FINAL\n" +
                "probeExisted=false\n"
        )

        assertTrue(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertFalse(manager.modelFile(spec).exists())
        assertFalse(staging.exists())
        assertTrue(
            modelDir.listFiles()?.none { it.name.startsWith(".recovery.quarantine-") } != false
        )
    }

    @Test
    fun shouldPreserveOriginalAndBackupAndQuarantine_whenLegacyBackupHasNoTrustedEvidence() {
        val original = ByteArray(payload.size) { 7 }
        val truncated = original.copyOf(original.size / 3)
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(original)
        val backup = File(modelDir, "${spec.fileName}.bak-legacy").apply { writeBytes(truncated) }
        val staging = File(tempDir, ".download-legacy.part").apply { writeBytes(payload) }
        File(modelDir, ".recovery.properties").writeText(
            "phase=BACKUP_READY\nfinalName=${spec.fileName}\n" +
                "stagingName=${staging.name}\nbackupName=${backup.name}\n" +
                "oldModelExisted=true\naction=RESTORE_BACKUP\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(original))
        assertTrue(backup.readBytes().contentEquals(truncated))
        assertTrue(staging.isFile)
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
        assertTrue(manager.retryPendingRecovery(spec))
    }

    @Test
    fun shouldPreserveBackupAndOriginalAndFailForV0RollbackWithTruncatedBackup() {
        val original = ByteArray(payload.size) { 7 }
        val truncated = original.copyOf(original.size / 2)
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(original)
        val backup = File(modelDir, "${spec.fileName}.bak-legacy").apply { writeBytes(truncated) }
        val stale = File(modelDir, "${spec.fileName}.old-version").apply {
            writeBytes(ByteArray(8) { 3 })
        }
        File(modelDir, ".recovery.properties").writeText(
            "removeFinal=false\nbackupName=${backup.name}\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(original))
        assertTrue(backup.readBytes().contentEquals(truncated))
        assertTrue(stale.isFile)
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
        assertEquals(AiModelProbeOutcome.NOT_PROBED, manager.lastProbeResult(spec).outcome)
        val next = runBlocking { manager.download(spec, forceRedownload = true) }
        assertTrue(next.isSuccess)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue("quarantined backup must survive later install", backup.isFile)
        assertTrue(backup.readBytes().contentEquals(truncated))
        assertFalse(stale.exists())
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
    }

    @Test
    fun shouldPreserveAllFilesAndFailForV0RemoveFinalTrueWithoutEvidence() {
        val original = ByteArray(payload.size) { 4 }
        val oldProbe = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=77\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(original)
        val probeFile = File(modelDir, ".probe.properties").apply { writeBytes(oldProbe) }
        val backup = File(modelDir, "${spec.fileName}.bak-keep").apply {
            writeBytes(original.copyOfRange(0, original.size / 2))
        }
        val backupBytes = backup.readBytes()
        val staging = File(tempDir, ".download-legacy-keep.part").apply { writeBytes(payload) }
        File(modelDir, ".recovery.properties").writeText(
            "removeFinal=true\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(original))
        assertTrue(probeFile.readBytes().contentEquals(oldProbe))
        assertTrue(backup.readBytes().contentEquals(backupBytes))
        assertTrue(staging.isFile)
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )

        val next = runBlocking { manager.download(spec, forceRedownload = true) }
        assertTrue(next.isSuccess)
        assertTrue(backup.isFile)
        assertTrue(backup.readBytes().contentEquals(backupBytes))
        assertTrue(staging.isFile)
    }

    @Test
    fun shouldRefuseDeletingProtectedFileAliasDuringRecovery() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(payload)
        val probeFile = File(modelDir, ".probe.properties").apply {
            writeBytes("outcome=SUCCEEDED\nprobedAt=88\n".toByteArray())
        }
        val originalProbe = probeFile.readBytes()
        val backup = File(modelDir, "${spec.fileName}.bak-alias")
        Files.createLink(backup.toPath(), manager.modelFile(spec).toPath())
        val digest = sha256Of(payload)
        File(modelDir, ".recovery.properties").writeText(
            "version=2\nphase=COMMITTED\nfinalName=${spec.fileName}\n" +
                "stagingName=.download-alias.part\nbackupName=${backup.name}\n" +
                "oldModelExisted=true\noldModelSize=${payload.size}\n" +
                "oldModelDigest=$digest\naction=FINISH_COMMIT\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertTrue(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(probeFile.readBytes().contentEquals(originalProbe))
        assertTrue(backup.isFile)
    }

    @Test
    fun shouldPreserveOnlyBackupAndFail_whenV0RollbackHasNoOriginal() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        val backup = File(modelDir, "${spec.fileName}.bak-legacy").apply { writeBytes(oldBytes) }
        File(modelDir, ".recovery.properties").writeText(
            "removeFinal=false\nbackupName=${backup.name}\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertFalse(manager.modelFile(spec).exists())
        assertTrue(backup.readBytes().contentEquals(oldBytes))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
        assertTrue(manager.retryPendingRecovery(spec))
    }

    @Test
    fun shouldQuarantineConflictingTransactionPathsWithoutDeletingBackupOrModel() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(payload)
        val probeFile = File(modelDir, ".probe.properties").apply {
            writeBytes("outcome=SUCCEEDED\nprobedAt=55\n".toByteArray())
        }
        val originalProbe = probeFile.readBytes()
        val backup = File(modelDir, "${spec.fileName}.bak-conflict").apply {
            writeBytes(ByteArray(payload.size) { 9 })
        }
        val digest = "0123456789abcdef".repeat(4)
        File(modelDir, ".recovery.properties").writeText(
            "version=2\nphase=PROMOTED\nfinalName=${spec.fileName}\n" +
                "stagingName=.download-conflict.part\nbackupName=${backup.name}\n" +
                "backupTempName=${backup.name}\noldModelExisted=true\n" +
                "oldModelSize=${payload.size}\noldModelDigest=$digest\n" +
                "action=RESTORE_BACKUP\nprobeExisted=false\n"
        )

        assertTrue(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(probeFile.readBytes().contentEquals(originalProbe))
        assertTrue(backup.isFile)
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
    }

    @Test
    fun shouldQuarantineIncompleteLegacyJournalWithoutTouchingModelOrProbe() {
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(payload)
        val probeFile = File(modelDir, ".probe.properties").apply {
            writeBytes("outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=22\n".toByteArray())
        }
        val originalProbe = probeFile.readBytes()
        File(modelDir, ".recovery.properties").writeText(
            "removeFinal=false\nbackupName=${spec.fileName}.bak-legacy\n"
        )

        assertTrue(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(probeFile.readBytes().contentEquals(originalProbe))
        assertTrue(
            modelDir.listFiles()?.any { it.name.startsWith(".recovery.quarantine-") } == true
        )
    }

    @Test
    fun shouldQuarantineSuspiciousLegacyJournalsAndPreserveExistingModels() {
        val spec = spec(listOf(primary))
        val otherSpec = spec(listOf(primary), id = "other-model", fileName = "other_v2.onnx")
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        val otherDir = manager.modelDir(otherSpec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(payload)
        manager.modelFile(otherSpec).writeBytes(payload)
        val probeFile = File(modelDir, ".probe.properties").apply {
            writeBytes("outcome=SUCCEEDED\nprobedAt=33\n".toByteArray())
        }
        val originalProbe = probeFile.readBytes()
        val journals = listOf(
            "oldModelExisted=false\n",
            "phase=PROMOTED\nfinalName=${spec.fileName}\nstagingName=.download-legacy.part\n" +
                "backupName=${spec.fileName}.bak-legacy\noldModelExisted=maybe\n" +
                "action=RESTORE_BACKUP\nprobeExisted=false\n",
            "phase=PROMOTED\nfinalName=../other-model/${otherSpec.fileName}\n" +
                "stagingName=.download-legacy.part\nbackupName=${spec.fileName}.bak-legacy\n" +
                "oldModelExisted=true\naction=RESTORE_BACKUP\nprobeExisted=false\n",
            "phase=PROMOTED\nfinalName=${otherSpec.fileName}\n" +
                "stagingName=.download-legacy.part\nbackupName=${spec.fileName}.bak-legacy\n" +
                "oldModelExisted=true\naction=RESTORE_BACKUP\nprobeExisted=false\n",
            "OldModelExisted=false\n"
        )
        for (journal in journals) {
            File(modelDir, ".recovery.properties").writeText(journal)
            assertTrue(manager.retryPendingRecovery(spec))
            assertFalse(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
            assertTrue(probeFile.readBytes().contentEquals(originalProbe))
            assertTrue(manager.modelFile(otherSpec).readBytes().contentEquals(payload))
        }
        assertTrue(
            modelDir.listFiles()?.count { it.name.startsWith(".recovery.quarantine-") } ==
                journals.size
        )
        assertTrue(otherDir.listFiles()?.none { it.name.startsWith(".recovery") } != false)
    }

    @Test
    fun shouldNotTreatLegacyFinalRegularAsCommittedRecoverySuccess() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(emptyMap()))
        val modelDir = manager.modelDir(spec).apply { mkdirs() }
        manager.modelFile(spec).writeBytes(payload)
        val backup = File(modelDir, "${spec.fileName}.bak-legacy").apply { writeBytes(oldBytes) }
        File(modelDir, ".recovery.properties").writeText(
            "phase=COMMITTING\nfinalName=${spec.fileName}\n" +
                "stagingName=.download-legacy.part\nbackupName=${backup.name}\n" +
                "oldModelExisted=true\naction=FINISH_COMMIT\nprobeExisted=false\n"
        )

        assertFalse(manager.retryPendingRecovery(spec))
        assertTrue(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(backup.isFile)

        File(modelDir, ".probe.properties").writeText("outcome=SUCCEEDED\nprobedAt=100\n")
        assertTrue(manager.retryPendingRecovery(spec))
        assertFalse(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertFalse(backup.exists())
    }

    @Test
    fun shouldAbortWithoutCommitOrDeletingOldVersion_whenStagingFsyncFails() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbe = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=44\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val probeFile = File(manager.modelDir(spec), ".probe.properties").apply {
            writeBytes(oldProbe)
        }
        AiModelFileDurability.syncFileHook = { file ->
            if (file.name.startsWith(".download-")) throw IOException("staging fsync failed")
        }
        try {
            val result = runBlocking { manager.download(spec, forceRedownload = true) }

            assertTrue(result.isFailure)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
            assertTrue(probeFile.readBytes().contentEquals(oldProbe))
            assertEquals(AiModelProbeOutcome.FAILED, manager.lastProbeResult(spec).outcome)
            assertFalse(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
            assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
        } finally {
            AiModelFileDurability.syncFileHook = null
        }
    }

    @Test
    fun shouldRestoreOldVersion_whenDirectorySyncFailsAfterPromote() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        var armed = false
        var dirFailures = 0
        AiModelFileDurability.atomicReplaceHook = { source, target ->
            val moved = try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
                true
            } catch (_: AtomicMoveNotSupportedException) {
                false
            } catch (_: IOException) {
                false
            }
            if (moved && target.absoluteFile == manager.modelFile(spec).absoluteFile) armed = true
            moved
        }
        AiModelFileDurability.syncDirectoryHook = { dir ->
            if (armed && dir.absoluteFile == manager.modelDir(spec).absoluteFile && dirFailures == 0) {
                dirFailures++
                throw IOException("target directory fsync failed")
            }
        }
        try {
            val result = runBlocking { manager.download(spec, forceRedownload = true) }

            assertTrue(result.isFailure)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(oldBytes))
            val probe = manager.lastProbeResult(spec)
            assertEquals(AiModelProbeOutcome.FAILED, probe.outcome)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, probe.failureReason)
            assertFalse(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
            assertTrue(tempDir.listFiles()?.none { it.name.startsWith(".download-") } != false)
        } finally {
            AiModelFileDurability.atomicReplaceHook = null
            AiModelFileDurability.syncDirectoryHook = null
        }
    }

    @Test
    fun shouldRetryToOldVersion_whenDirectorySyncFailurePersistsAcrossRollback() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbe = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=45\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        val probeFile = File(manager.modelDir(spec), ".probe.properties").apply {
            writeBytes(oldProbe)
        }
        var armed = false
        AiModelFileDurability.atomicReplaceHook = { source, target ->
            val moved = try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
                true
            } catch (_: AtomicMoveNotSupportedException) {
                false
            } catch (_: IOException) {
                false
            }
            if (moved && target.absoluteFile == manager.modelFile(spec).absoluteFile) armed = true
            moved
        }
        AiModelFileDurability.syncDirectoryHook = { dir ->
            if (armed && dir.absoluteFile == manager.modelDir(spec).absoluteFile) {
                throw IOException("directory fsync failed")
            }
        }
        try {
            val result = runBlocking { manager.download(spec, forceRedownload = true) }

            assertTrue(result.isFailure)
            assertEquals(AiModelFailureReason.STORAGE_FAILURE, failureReason(result))
            assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
            assertTrue(manager.hasPendingRecovery(spec))
            assertTrue(manager.modelDir(spec).listFiles()?.any { it.name.contains(".bak-") } == true)

            AiModelFileDurability.atomicReplaceHook = null
            AiModelFileDurability.syncDirectoryHook = null
            val restarted = AiModelDownloadManager(
                modelsRootDir = tempDir,
                http = FakeHttpSource(emptyMap()),
                ioDispatcher = Dispatchers.Unconfined
            )
            assertTrue(restarted.retryPendingRecovery(spec))
            assertFalse(restarted.hasPendingRecovery(spec))
            assertTrue(restarted.modelFile(spec).readBytes().contentEquals(oldBytes))
            assertTrue(probeFile.readBytes().contentEquals(oldProbe))
            assertTrue(restarted.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
        } finally {
            AiModelFileDurability.atomicReplaceHook = null
            AiModelFileDurability.syncDirectoryHook = null
        }
    }

    @Test
    fun shouldRetainOldVersionBackup_whenPowerLostAfterPromoteBeforeCommit() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbe = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=46\n".toByteArray()
        val spec = spec(listOf(primary))
        val first = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        first.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(first.modelDir(spec), ".probe.properties").writeBytes(oldProbe)
        first.promotionStageHook = { reached ->
            if (reached == AiModelPromotionStage.MODEL_PROMOTED) {
                throw SimulatedProcessCrashException()
            }
        }
        try {
            runBlocking { first.download(spec, forceRedownload = true) }
        } catch (_: SimulatedProcessCrashException) {
            // Expected crash after promotion and before commit.
        }
        first.promotionStageHook = null
        assertTrue(first.hasPendingRecovery(spec))
        assertTrue(first.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(first.modelDir(spec).listFiles()?.any { it.name.contains(".bak-") } == true)

        val second = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertTrue(second.retryPendingRecovery(spec))
        assertFalse(second.hasPendingRecovery(spec))
        assertTrue(second.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(second.modelDir(spec), ".probe.properties").readBytes().contentEquals(oldProbe)
        )
        assertTrue(second.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldRecoverCommittedState_whenPostRenameJournalFsyncFailsAndRollbackCrashes() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        var armed = false
        var dirSyncCalls = 0
        manager.beforeBackupDeleteHook = { armed = true }
        AiModelFileDurability.syncDirectoryHook = { dir ->
            if (armed && dir.absoluteFile == manager.modelDir(spec).absoluteFile) {
                dirSyncCalls++
                if (dirSyncCalls == 2) throw IOException("post-rename journal dir sync failed")
            }
        }
        manager.beforeRecoveryJournalWriteHook = { phase ->
            if (phase == AiModelRecoveryPhase.ROLLBACK_INTENT) {
                throw SimulatedProcessCrashException()
            }
        }
        var crashed = false
        try {
            runBlocking { manager.download(spec, forceRedownload = true) }
        } catch (_: SimulatedProcessCrashException) {
            crashed = true
        } finally {
            AiModelFileDurability.syncDirectoryHook = null
        }
        assertTrue(crashed)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(manager.hasPendingRecovery(spec))
        assertTrue(manager.modelDir(spec).listFiles()?.any { it.name.contains(".bak-") } == true)

        val restarted = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertTrue(restarted.retryPendingRecovery(spec))
        assertFalse(restarted.hasPendingRecovery(spec))
        assertTrue(restarted.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, restarted.lastProbeResult(spec).outcome)
        assertTrue(restarted.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldRecoverRollback_whenCrashAfterRollbackIntentPersisted() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val oldProbe = "outcome=FAILED\nreason=SOURCE_GONE\nprobedAt=47\n".toByteArray()
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(oldProbe)
        var armed = false
        var dirSyncCalls = 0
        manager.beforeBackupDeleteHook = { armed = true }
        AiModelFileDurability.syncDirectoryHook = { dir ->
            if (armed && dir.absoluteFile == manager.modelDir(spec).absoluteFile) {
                dirSyncCalls++
                if (dirSyncCalls == 2) throw IOException("post-rename journal dir sync failed")
            }
        }
        manager.promotionStageHook = { stage ->
            if (stage == AiModelPromotionStage.ROLLBACK_INTENT_PERSISTED) {
                throw SimulatedProcessCrashException()
            }
        }
        var crashed = false
        try {
            runBlocking { manager.download(spec, forceRedownload = true) }
        } catch (_: SimulatedProcessCrashException) {
            crashed = true
        } finally {
            AiModelFileDurability.syncDirectoryHook = null
        }
        assertTrue(crashed)
        val journal = AiModelProbeStore(tempDir).readRecovery(spec).getOrThrow()
        assertEquals(AiModelRecoveryPhase.ROLLBACK_INTENT, journal?.phase)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(manager.modelDir(spec).listFiles()?.any { it.name.contains(".bak-") } == true)

        val restarted = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertTrue(restarted.retryPendingRecovery(spec))
        assertFalse(restarted.hasPendingRecovery(spec))
        assertTrue(restarted.modelFile(spec).readBytes().contentEquals(oldBytes))
        assertTrue(
            File(restarted.modelDir(spec), ".probe.properties").readBytes().contentEquals(oldProbe)
        )
        assertTrue(restarted.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldRecoverCommittedState_whenCancelledBeforeRollbackIntent() {
        val oldBytes = ByteArray(payload.size) { 7 }
        val spec = spec(listOf(primary))
        val manager = manager(FakeHttpSource(mapOf(primary to Mirror(payload))))
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(oldBytes)
        }
        var armed = false
        var dirSyncCalls = 0
        manager.beforeBackupDeleteHook = { armed = true }
        AiModelFileDurability.syncDirectoryHook = { dir ->
            if (armed && dir.absoluteFile == manager.modelDir(spec).absoluteFile) {
                dirSyncCalls++
                if (dirSyncCalls == 2) throw IOException("post-rename journal dir sync failed")
            }
        }
        manager.beforeRecoveryJournalWriteHook = { phase ->
            if (phase == AiModelRecoveryPhase.ROLLBACK_INTENT) {
                throw CancellationException("cancelled before rollback intent")
            }
        }
        var cancelled = false
        try {
            runBlocking { manager.download(spec, forceRedownload = true) }
        } catch (_: CancellationException) {
            cancelled = true
        } finally {
            AiModelFileDurability.syncDirectoryHook = null
        }
        assertTrue(cancelled)
        assertTrue(manager.modelFile(spec).readBytes().contentEquals(payload))
        assertTrue(manager.hasPendingRecovery(spec))

        val restarted = AiModelDownloadManager(
            modelsRootDir = tempDir,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertTrue(restarted.retryPendingRecovery(spec))
        assertFalse(restarted.hasPendingRecovery(spec))
        assertTrue(restarted.modelFile(spec).readBytes().contentEquals(payload))
        assertEquals(AiModelProbeOutcome.SUCCEEDED, restarted.lastProbeResult(spec).outcome)
        assertTrue(restarted.modelDir(spec).listFiles()?.none { it.name.contains(".bak-") } != false)
    }

    @Test
    fun shouldDeleteModel_whenAncestorOfModelsRootIsSearchOnly() {
        val privateParent = File(tempDir, "private-parent").apply { mkdirs() }
        val modelsRoot = File(privateParent, "models").apply { mkdirs() }
        val spec = spec(listOf(primary))
        val manager = AiModelDownloadManager(
            modelsRootDir = modelsRoot,
            http = FakeHttpSource(emptyMap()),
            ioDispatcher = Dispatchers.Unconfined
        )
        manager.modelFile(spec).apply {
            parentFile?.mkdirs()
            writeBytes(payload)
        }
        File(manager.modelDir(spec), ".probe.properties").writeBytes(
            "outcome=SUCCEEDED\nprobedAt=66\n".toByteArray()
        )
        Files.setPosixFilePermissions(
            privateParent.toPath(),
            PosixFilePermissions.fromString("--x------")
        )
        try {
            assertTrue(manager.delete(spec))
            assertFalse(manager.modelDir(spec).exists())
        } finally {
            Files.setPosixFilePermissions(
                privateParent.toPath(),
                PosixFilePermissions.fromString("rwx------")
            )
        }
    }

    private class RecordingBarHost : AiInferenceBarController.Host {
        var barVisible = false
        var labelText: CharSequence = ""
        var progressValue = -1
        var failedState = false

        override fun setVisible(visible: Boolean) {
            barVisible = visible
        }

        override fun setLabel(label: CharSequence) {
            labelText = label
        }

        override fun setProgress(percent: Int) {
            progressValue = percent
        }

        override fun setFailed(failed: Boolean) {
            failedState = failed
        }
    }

    private fun spec(
        mirrors: List<String>,
        id: String = "test-model",
        fileName: String = "model_v2.onnx",
        byteSize: Long = payload.size.toLong(),
        sha256: String = sha256Of(payload)
    ): AiModelSpec = AiModelSpec(
        id = id,
        version = "2",
        fileName = fileName,
        mirrorUrls = mirrors,
        byteSize = byteSize,
        sha256 = sha256,
        license = AiModelLicense("Apache-2.0", "https://example.invalid/LICENSE")
    )

    private fun manager(source: ModelHttpSource): AiModelDownloadManager = AiModelDownloadManager(
        modelsRootDir = tempDir,
        http = source,
        ioDispatcher = Dispatchers.Unconfined
    )

    private fun failureReason(result: Result<File>): AiModelFailureReason? =
        (result.exceptionOrNull() as? AiModelInstallException)?.reason

    private fun awaitWaitingForModelFileLock(
        manager: AiModelDownloadManager,
        spec: AiModelSpec,
        thread: Thread,
        message: String
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!manager.isWaitingForModelFileLock(spec, thread) && System.nanoTime() < deadline) {
            Thread.onSpinWait()
        }
        assertTrue(message, manager.isWaitingForModelFileLock(spec, thread))
    }

    private fun statusOnly(
        statusCode: Int,
        body: ByteArray = payload,
        failure: IOException? = null
    ): Map<String, Mirror> = linkedMapOf(
        primary to Mirror(body, failure = failure, statusCode = statusCode),
        secondary to Mirror(body, failure = failure, statusCode = statusCode)
    )

    private class Mirror(
        val payload: ByteArray = ByteArray(0),
        val failure: IOException? = null,
        val statusCode: Int = 200,
        val onOpen: (() -> Unit)? = null,
        val bodyOverride: ((Long) -> InputStream)? = null
    )

    private class FakeHttpSource(
        private val mirrors: Map<String, Mirror>,
        private val supportsRange: Boolean = true
    ) : ModelHttpSource {

        val requests = mutableListOf<Pair<String, Long>>()

        /** Mirrors registered by helper builders, in request order. */
        val urls: List<String>
            get() = mirrors.keys.toList()

        override fun open(url: String, rangeStart: Long): ModelHttpResponse {
            requests += url to rangeStart
            val mirror = mirrors[url] ?: throw IOException("No mirror registered for $url")
            mirror.onOpen?.invoke()
            mirror.failure?.let { throw it }
            if (mirror.statusCode !in 200..299) {
                return ModelHttpResponse(
                    statusCode = mirror.statusCode,
                    totalBytes = 0L,
                    body = streamOf(ByteArray(0))
                )
            }
            mirror.bodyOverride?.let { factory ->
                return ModelHttpResponse(200, mirror.payload.size.toLong(), factory(rangeStart))
            }
            if (!supportsRange || rangeStart <= 0L) {
                return ModelHttpResponse(
                    statusCode = 200,
                    totalBytes = mirror.payload.size.toLong(),
                    body = streamOf(mirror.payload)
                )
            }
            val sliced = mirror.payload.copyOfRange(rangeStart.toInt(), mirror.payload.size)
            return ModelHttpResponse(206, sliced.size.toLong(), streamOf(sliced))
        }

        private fun streamOf(bytes: ByteArray): InputStream = ByteArrayInputStream(bytes)
    }

    /**
     * Delivers [limit] bytes, then requests a pause, so the manager must keep exactly what it wrote.
     */
    private class CancellingBody(
        private val payload: ByteArray,
        private val limit: Int,
        private val cancellation: AiModelDownloadCancellation
    ) : InputStream() {

        private var index = 0

        override fun read(): Int = read(ByteArray(1), 0, 1)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (index >= limit) {
                cancellation.cancel()
                return -1
            }
            val count = minOf(length, limit - index)
            payload.copyInto(buffer, offset, index, index + count)
            index += count
            return count
        }
    }

    private companion object {
        fun sha256Of(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }
}
