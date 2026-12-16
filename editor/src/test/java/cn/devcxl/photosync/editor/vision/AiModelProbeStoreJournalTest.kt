package cn.devcxl.photosync.editor.vision

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.Properties

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam under test: durable journal persistence and legacy/unknown format handling in
 * [AiModelProbeStore].
 */
class AiModelProbeStoreJournalTest {

    private val root: File = Files.createTempDirectory("probe-journal").toFile()
    private val spec = AiModelSpec(
        id = "journal-model",
        version = "2",
        fileName = "model_v2.onnx",
        mirrorUrls = emptyList(),
        byteSize = 4L,
        sha256 = "00",
        license = AiModelLicense("Apache-2.0", "https://example.invalid/LICENSE")
    )

    @After
    fun tearDown() {
        AiModelFileDurability.syncFileHook = null
        AiModelFileDurability.syncDirectoryHook = null
        AiModelFileDurability.atomicReplaceHook = null
        AiModelPathInspector.deleteRecursivelyIfExists(root)
    }

    @Test
    fun shouldParseLegacyRound8JournalWithMissingFields() {
        val store = AiModelProbeStore(root)
        val probeBytes = "outcome=FAILED\nreason=SOURCE_GONE\n".toByteArray()
        writeProperties(
            store.recoveryFile(spec),
            mapOf(
                "removeFinal" to "false",
                "backupName" to "model_v2.onnx.bak-legacy",
                "probeExisted" to "true",
                "probeBytesHex" to probeBytes.toHex()
            )
        )

        val state = store.readRecovery(spec).getOrThrow()

        assertTrue(state != null)
        assertEquals(0, state!!.version)
        assertEquals(AiModelRecoveryPhase.LEGACY_UNVERIFIED, state.phase)
        assertEquals(spec.fileName, state.finalFileName)
        assertTrue(state.oldModelExisted)
        assertEquals(AiModelRecoveryAction.RESTORE_BACKUP, state.action)
        assertTrue(state.probeSnapshot.existed)
        assertTrue(state.probeSnapshot.bytes!!.contentEquals(probeBytes))
    }

    @Test
    fun shouldParseLegacyV1JournalMissingIntegrityFields() {
        val store = AiModelProbeStore(root)
        val probeBytes = "outcome=SUCCEEDED\n".toByteArray()
        writeProperties(
            store.recoveryFile(spec),
            mapOf(
                "phase" to "PROMOTED",
                "finalName" to spec.fileName,
                "stagingName" to ".download-legacy.part",
                "backupName" to "model_v2.onnx.bak-legacy",
                "oldModelExisted" to "true",
                "action" to "RESTORE_BACKUP",
                "probeExisted" to "true",
                "probeBytesHex" to probeBytes.toHex()
            )
        )

        val state = store.readRecovery(spec).getOrThrow()

        assertTrue(state != null)
        assertEquals(1, state!!.version)
        assertTrue(state.isLegacy)
        assertEquals(AiModelRecoveryPhase.PROMOTED, state.phase)
        assertEquals(spec.fileName, state.finalFileName)
        assertEquals(AiModelRecoveryAction.RESTORE_BACKUP, state.action)
        assertEquals(-1L, state.oldModelSize)
        assertEquals(null, state.oldModelDigest)
    }

    @Test
    fun shouldRejectIncompleteTypeWrongOrOutOfScopeLegacyJournals() {
        val store = AiModelProbeStore(root)
        val cases = listOf(
            mapOf("oldModelExisted" to "false"),
            mapOf("backupName" to "model_v2.onnx.bak-legacy", "removeFinal" to "false"),
            mapOf("removeFinal" to "maybe", "probeExisted" to "false"),
            mapOf("removeFinal" to "false", "probeExisted" to "true"),
            mapOf(
                "phase" to "PROMOTED",
                "finalName" to spec.fileName,
                "stagingName" to ".download-legacy.part",
                "backupName" to "model_v2.onnx.bak-legacy",
                "oldModelExisted" to "true",
                "probeExisted" to "false"
            ),
            mapOf(
                "phase" to "PROMOTED",
                "finalName" to spec.fileName,
                "stagingName" to ".download-legacy.part",
                "backupName" to "model_v2.onnx.bak-legacy",
                "oldModelExisted" to "not-a-bool",
                "action" to "RESTORE_BACKUP",
                "probeExisted" to "false"
            ),
            mapOf(
                "phase" to "PROMOTED",
                "finalName" to "../other/model_v2.onnx",
                "stagingName" to ".download-legacy.part",
                "backupName" to "model_v2.onnx.bak-legacy",
                "oldModelExisted" to "true",
                "action" to "RESTORE_BACKUP",
                "probeExisted" to "false"
            ),
            mapOf(
                "phase" to "PROMOTED",
                "finalName" to "another-model.onnx",
                "stagingName" to ".download-legacy.part",
                "backupName" to "model_v2.onnx.bak-legacy",
                "oldModelExisted" to "true",
                "action" to "RESTORE_BACKUP",
                "probeExisted" to "false"
            ),
            mapOf(
                "phase" to "PROMOTED",
                "finalName" to spec.fileName,
                "stagingName" to ".download-legacy.part",
                "backupName" to "../outside.bak",
                "oldModelExisted" to "true",
                "action" to "RESTORE_BACKUP",
                "probeExisted" to "false"
            ),
            mapOf(
                "phase" to "PROMOTED",
                "finalName" to spec.fileName,
                "stagingName" to ".download-legacy.part",
                "backupName" to "model_v2.onnx.bak-legacy",
                "oldModelExisted" to "false",
                "action" to "REMOVE_FINAL",
                "probeExisted" to "false",
                "unexpected" to "1"
            )
        )
        for (entries in cases) {
            writeProperties(store.recoveryFile(spec), entries)
            assertTrue("must reject $entries", store.readRecovery(spec).isFailure)
        }
    }

    @Test
    fun shouldParseCompleteLegacyV0MigrationJournal() {
        val store = AiModelProbeStore(root)
        writeProperties(
            store.recoveryFile(spec),
            mapOf(
                "removeFinal" to "true",
                "probeExisted" to "false"
            )
        )
        val state = store.readRecovery(spec).getOrThrow()
        assertEquals(0, state!!.version)
        assertEquals(AiModelRecoveryPhase.LEGACY_UNVERIFIED, state.phase)
        assertFalse(state.oldModelExisted)
        assertEquals(AiModelRecoveryAction.REMOVE_FINAL, state.action)
    }

    @Test
    fun shouldAcceptTrustedV2JournalWithoutOptionalTempOrStagingNames() {
        val store = AiModelProbeStore(root)
        writeProperties(
            store.recoveryFile(spec),
            mapOf(
                "version" to "2",
                "phase" to "PROMOTED",
                "finalName" to spec.fileName,
                "backupName" to "model_v2.onnx.bak-trusted",
                "oldModelExisted" to "true",
                "oldModelSize" to "4",
                "oldModelDigest" to "0123456789ABCDEF0123456789abcdef0123456789ABCDEF0123456789abcdef",
                "action" to "RESTORE_BACKUP",
                "probeExisted" to "false"
            )
        )
        val state = store.readRecovery(spec).getOrThrow()
        assertEquals(AiModelRecoveryPhase.PROMOTED, state?.phase)
        assertEquals(4L, state?.oldModelSize)
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", state?.oldModelDigest)
        assertTrue(state?.stagingFileName == null)
        assertTrue(state?.backupTempFileName == null)
    }

    @Test
    fun shouldRejectUnknownVersionAndPartialCurrentJournal() {
        val store = AiModelProbeStore(root)
        writeProperties(
            store.recoveryFile(spec),
            mapOf(
                "version" to "999",
                "phase" to "PREPARED",
                "finalName" to spec.fileName,
                "oldModelExisted" to "false",
                "action" to "REMOVE_FINAL",
                "probeExisted" to "false"
            )
        )
        assertTrue(store.readRecovery(spec).isFailure)

        writeProperties(
            store.recoveryFile(spec),
            mapOf(
                "version" to "2",
                "phase" to "PROMOTED",
                "finalName" to spec.fileName,
                "oldModelExisted" to "true",
                "action" to "RESTORE_BACKUP",
                "probeExisted" to "false",
                "oldModelSize" to "4"
            )
        )
        assertTrue(store.readRecovery(spec).isFailure)
    }

    @Test
    fun shouldKeepOldJournalAndTemp_whenFileFsyncFails() {
        val store = AiModelProbeStore(root)
        val target = store.recoveryFile(spec)
        val oldBytes = "old-journal".toByteArray()
        target.parentFile?.mkdirs()
        target.writeBytes(oldBytes)
        AiModelFileDurability.syncFileHook = { throw IOException("fsync failed") }

        val written = store.writeRecovery(spec, validState(AiModelRecoveryPhase.PROMOTED))

        assertFalse(written)
        assertTrue(target.readBytes().contentEquals(oldBytes))
        assertTrue(hasTempJournal(target.parentFile))
    }

    @Test
    fun shouldKeepOldJournalAndTemp_whenAtomicRenameFails() {
        val store = AiModelProbeStore(root)
        val target = store.recoveryFile(spec)
        val oldBytes = "old-journal".toByteArray()
        target.parentFile?.mkdirs()
        target.writeBytes(oldBytes)
        AiModelFileDurability.atomicReplaceHook = { _, _ -> false }

        val written = store.writeRecovery(spec, validState(AiModelRecoveryPhase.PROMOTED))

        assertFalse(written)
        assertTrue(target.readBytes().contentEquals(oldBytes))
        assertTrue(hasTempJournal(target.parentFile))

        AiModelFileDurability.atomicReplaceHook = null
        assertTrue(store.writeRecovery(spec, validState(AiModelRecoveryPhase.PROMOTED)))
        val parsed = store.readRecovery(spec).getOrThrow()
        assertEquals(AiModelRecoveryPhase.PROMOTED, parsed?.phase)
    }

    @Test
    fun shouldKeepOldJournalAndTemp_whenPreRenameDirectoryFsyncFails() {
        val store = AiModelProbeStore(root)
        val target = store.recoveryFile(spec)
        val oldBytes = "old-journal".toByteArray()
        target.parentFile?.mkdirs()
        target.writeBytes(oldBytes)
        AiModelFileDurability.syncDirectoryHook = { throw IOException("dir fsync failed") }

        val written = store.writeRecovery(spec, validState(AiModelRecoveryPhase.PROMOTED))

        assertFalse(written)
        assertTrue(target.readBytes().contentEquals(oldBytes))
        assertTrue(hasTempJournal(target.parentFile))
    }

    @Test
    fun shouldNotTruncateJournal_whenPostRenameDirectoryFsyncFails() {
        val store = AiModelProbeStore(root)
        val target = store.recoveryFile(spec)
        target.parentFile?.mkdirs()
        target.writeBytes("old-journal".toByteArray())
        var syncCalls = 0
        AiModelFileDurability.syncDirectoryHook = {
            syncCalls++
            if (syncCalls == 2) throw IOException("post-rename dir fsync failed")
        }

        val written = store.writeRecovery(spec, validState(AiModelRecoveryPhase.PROMOTED))

        assertFalse(written)
        val parsed = store.readRecovery(spec).getOrThrow()
        assertEquals(AiModelRecoveryPhase.PROMOTED, parsed?.phase)
        AiModelFileDurability.syncDirectoryHook = null
        assertTrue(store.writeRecovery(spec, validState(AiModelRecoveryPhase.COMMITTED)))
    }

    @Test
    fun shouldReportReplacedNotDurableAfterPostRenameDirectorySyncFailure() {
        val store = AiModelProbeStore(root)
        val target = store.recoveryFile(spec)
        target.parentFile?.mkdirs()
        target.writeBytes("old-journal".toByteArray())
        var syncCalls = 0
        AiModelFileDurability.syncDirectoryHook = {
            syncCalls++
            if (syncCalls == 2) throw IOException("post-rename dir fsync failed")
        }

        val outcome = store.writeRecoveryOutcome(spec, validState(AiModelRecoveryPhase.COMMITTED))

        assertEquals(AiModelJournalWriteOutcome.REPLACED_NOT_DURABLE, outcome)
        val parsed = store.readRecovery(spec).getOrThrow()
        assertEquals(AiModelRecoveryPhase.COMMITTED, parsed?.phase)
    }

    @Test
    fun shouldRejectTruncatedNonHexOrTooLongSha256Digests() {
        val store = AiModelProbeStore(root)
        val valid = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val invalidDigests = listOf(
            "abcd",
            valid.dropLast(1),
            valid + "0",
            valid.dropLast(1) + "g",
            " $valid",
            valid + " "
        )
        for (digest in invalidDigests) {
            writeProperties(
                store.recoveryFile(spec),
                mapOf(
                    "version" to "2",
                    "phase" to "PROMOTED",
                    "finalName" to spec.fileName,
                    "backupName" to "model_v2.onnx.bak-trusted",
                    "oldModelExisted" to "true",
                    "oldModelSize" to "4",
                    "oldModelDigest" to digest,
                    "action" to "RESTORE_BACKUP",
                    "probeExisted" to "false"
                )
            )
            assertTrue("must reject digest '$digest'", store.readRecovery(spec).isFailure)
        }
        assertFalse(store.writeRecovery(spec, validState(AiModelRecoveryPhase.PROMOTED).copy(
            oldModelDigest = "abcd"
        )))
        assertFalse(store.writeRecovery(spec, validState(AiModelRecoveryPhase.PROMOTED).copy(
            oldModelDigest = valid.dropLast(1) + "z"
        )))
    }

    @Test
    fun shouldRejectConflictingEquivalentOrNestedTransactionPaths() {
        val store = AiModelProbeStore(root)
        val base = mapOf(
            "version" to "2",
            "phase" to "PROMOTED",
            "finalName" to spec.fileName,
            "stagingName" to ".download-path-test.part",
            "backupName" to "model_v2.onnx.bak-path",
            "oldModelExisted" to "true",
            "oldModelSize" to "4",
            "oldModelDigest" to "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            "action" to "RESTORE_BACKUP",
            "probeExisted" to "false"
        )
        val conflicts = listOf(
            base + ("backupTempName" to "model_v2.onnx.bak-path"),
            base + ("backupTempName" to "model_v2.onnx.BAK-PATH"),
            base + ("backupTempName" to "model_v2.onnx.bak-path/child"),
            base + ("backupTempName" to "model_v2.onnx.bak-path/."),
            base + ("backupTempName" to "./model_v2.onnx.bak-path"),
            base + ("backupTempName" to "model_v2.onnx.bak-path.tmp") +
                ("backupName" to "model_v2.onnx.bak-path.tmp"),
            base + ("backupName" to "model_v2.onnx.bak-path/child"),
            base + ("backupName" to "model_v2.onnx.bak-ß") +
                ("backupTempName" to "model_v2.onnx.bak-ss"),
            base + ("backupName" to "model_v2.onnx.bak-ς") +
                ("backupTempName" to "model_v2.onnx.bak-σ"),
            base + ("backupName" to "model_v2.onnx.bak-e\u0301") +
                ("backupTempName" to "model_v2.onnx.bak-\u00e9")
        )
        for (entries in conflicts) {
            writeProperties(store.recoveryFile(spec), entries)
            assertTrue("must reject conflicting paths $entries", store.readRecovery(spec).isFailure)
        }
    }

    private fun validState(phase: AiModelRecoveryPhase): AiModelRecoveryState =
        AiModelRecoveryState(
            phase = phase,
            finalFileName = spec.fileName,
            stagingFileName = ".download-test.part",
            backupFileName = "model_v2.onnx.bak-test",
            oldModelExisted = true,
            action = if (phase == AiModelRecoveryPhase.COMMITTED) {
                AiModelRecoveryAction.FINISH_COMMIT
            } else {
                AiModelRecoveryAction.RESTORE_BACKUP
            },
            probeSnapshot = AiModelProbeSnapshot(existed = false, bytes = null),
            version = 2,
            oldModelSize = 4L,
            oldModelDigest = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            backupTempFileName = "model_v2.onnx.bak-test.tmp"
        )

    private fun hasTempJournal(directory: File?): Boolean =
        directory?.listFiles()?.any { it.name.startsWith("recovery-") && it.name.endsWith(".tmp") } == true

    private fun writeProperties(file: File, entries: Map<String, String>) {
        file.parentFile?.mkdirs()
        val properties = Properties().apply {
            entries.forEach { (key, value) -> setProperty(key, value) }
        }
        FileOutputStream(file).use { properties.store(it, null) }
    }

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}
