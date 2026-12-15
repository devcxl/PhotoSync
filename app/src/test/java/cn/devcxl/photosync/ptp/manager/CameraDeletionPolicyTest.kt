package cn.devcxl.photosync.ptp.manager

import cn.devcxl.photosync.data.sync.PtpHandleIdentity
import cn.devcxl.photosync.data.sync.SyncObjectDescriptor
import cn.devcxl.photosync.ptp.protocol.PtpStatus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraDeletionPolicyTest {

    @Test
    fun shouldBlockDeletion_whenNoSessionIsOpen() {
        val blocker = cameraDeleteBlockedBy(
            connected = false,
            cameraSupportsDelete = true,
            hasObjectHandle = true
        )

        assertEquals(CameraDeleteBlocker.NotConnected, blocker)
    }

    @Test
    fun shouldBlockDeletion_whenCameraDoesNotImplementDeleteObject() {
        val blocker = cameraDeleteBlockedBy(
            connected = true,
            cameraSupportsDelete = false,
            hasObjectHandle = true
        )

        assertEquals(CameraDeleteBlocker.NotSupported, blocker)
    }

    @Test
    fun shouldBlockDeletion_whenPhotoHasNoObjectHandle() {
        val blocker = cameraDeleteBlockedBy(
            connected = true,
            cameraSupportsDelete = true,
            hasObjectHandle = false
        )

        assertEquals(CameraDeleteBlocker.NoHandle, blocker)
    }

    @Test
    fun shouldOfferDeletion_whenSessionCameraAndHandleAreAllPresent() {
        val blocker = cameraDeleteBlockedBy(
            connected = true,
            cameraSupportsDelete = true,
            hasObjectHandle = true
        )

        assertNull(blocker)
    }

    @Test
    fun shouldAcceptIdentity_whenEveryFieldMatches() {
        val expected = SyncObjectDescriptor(
            storageKey = "/store_00010001",
            strongId = PtpHandleIdentity.strongId(0x10042),
            folder = "/store_00010001/DCIM",
            fileName = "IMG_0042.CR3",
            sizeBytes = 100,
            modifiedAtEpochSeconds = 500,
            objectFormat = 0xB108,
        )
        val snapshot = CameraObjectSnapshot(
            storageId = 0x00010001,
            isFolder = false,
            isProtected = false,
            name = "IMG_0042.CR3",
            folder = "/store_00010001/DCIM",
            sizeBytes = 100,
            modifiedEpochSeconds = 500,
            objectFormat = 0xB108,
        )

        assertNull(cameraDeleteIdentityProblem(0x10042, expected, snapshot))
    }

    @Test
    fun shouldRejectIdentity_whenMetadataIsMissingOrMismatched() {
        val expected = SyncObjectDescriptor(
            storageKey = "/store_00010001",
            strongId = PtpHandleIdentity.strongId(0x10042),
            folder = "/store_00010001/DCIM",
            fileName = "IMG_0042.CR3",
            sizeBytes = 100,
            modifiedAtEpochSeconds = 500,
            objectFormat = 0xB108,
        )
        val snapshot = CameraObjectSnapshot(
            storageId = 0x00010001,
            isFolder = false,
            isProtected = false,
            name = "IMG_0042.CR3",
            folder = "/store_00010001/DCIM",
            sizeBytes = 100,
            modifiedEpochSeconds = 500,
            objectFormat = 0xB108,
        )
        val canonical = SyncObjectDescriptor(
            storageKey = "/store_00010001",
            strongId = PtpHandleIdentity.strongId(0x10042),
        )

        assertEquals("metadata_unavailable", cameraDeleteIdentityProblem(0x10042, null, snapshot))
        assertEquals("metadata_incomplete", cameraDeleteIdentityProblem(0x10042, canonical, snapshot))
        assertEquals("metadata_incomplete", cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(sizeBytes = null)))
        assertEquals(
            "metadata_incomplete",
            cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(modifiedEpochSeconds = 0)),
        )
        assertEquals(
            "metadata_incomplete",
            cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(modifiedEpochSeconds = -1)),
        )
        assertEquals(
            "metadata_incomplete",
            cameraDeleteIdentityProblem(0x10042, expected.copy(modifiedAtEpochSeconds = 0), snapshot),
        )
        assertEquals("name_mismatch", cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(name = "other")))
        assertEquals("size_mismatch", cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(sizeBytes = 101)))
        assertEquals("mtime_mismatch", cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(modifiedEpochSeconds = 501)))
        assertEquals("format_mismatch", cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(objectFormat = 0x3801)))
        assertEquals("folder_mismatch", cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(folder = "/store_00010001/OTHER")))
        assertEquals("storage_mismatch", cameraDeleteIdentityProblem(0x10042, expected, snapshot.copy(storageId = 2)))
    }

    @Test
    fun shouldRequireLocalPhotoNameAndSizeBinding_whenRequested() {
        val expected = SyncObjectDescriptor(
            storageKey = "/store_00010001",
            strongId = PtpHandleIdentity.strongId(0x10042),
            folder = "/store_00010001/DCIM",
            fileName = "IMG_0042.CR3",
            sizeBytes = 100,
            modifiedAtEpochSeconds = 500,
            objectFormat = 0xB108,
        )
        val snapshot = CameraObjectSnapshot(
            storageId = 0x00010001,
            isFolder = false,
            isProtected = false,
            name = "IMG_0042.CR3",
            folder = "/store_00010001/DCIM",
            sizeBytes = 100,
            modifiedEpochSeconds = 500,
            objectFormat = 0xB108,
        )

        assertNull(
            cameraDeleteIdentityProblem(
                0x10042,
                expected,
                snapshot,
                localFileName = "IMG_0042.CR3",
                localSizeBytes = 100,
                requireLocalBinding = true,
            ),
        )
        assertEquals(
            "local_name_mismatch",
            cameraDeleteIdentityProblem(
                0x10042, expected, snapshot,
                localFileName = "other.CR3", localSizeBytes = 100, requireLocalBinding = true,
            ),
        )
        assertEquals(
            "local_size_mismatch",
            cameraDeleteIdentityProblem(
                0x10042, expected, snapshot,
                localFileName = "IMG_0042.CR3", localSizeBytes = 99, requireLocalBinding = true,
            ),
        )
        assertEquals(
            "local_name_missing",
            cameraDeleteIdentityProblem(
                0x10042, expected, snapshot,
                localFileName = null, localSizeBytes = 100, requireLocalBinding = true,
            ),
        )
    }

    @Test
    fun shouldReportDeleted_whenResponseIsOk() {
        assertEquals(CameraDeleteResult.Deleted, cameraDeleteResultOf(PtpStatus.OK))
    }

    @Test
    fun shouldReportNotFound_whenHandleIsInvalid() {
        assertEquals(
            CameraDeleteResult.NotFound,
            cameraDeleteResultOf(PtpStatus.INVALID_OBJECT_HANDLE)
        )
    }

    @Test
    fun shouldReportProtected_whenObjectIsWriteProtected() {
        assertEquals(
            CameraDeleteResult.Protected,
            cameraDeleteResultOf(PtpStatus.OBJECT_WRITE_PROTECTED)
        )
    }

    @Test
    fun shouldReportReadOnly_whenStoreIsReadOnly() {
        assertEquals(CameraDeleteResult.ReadOnly, cameraDeleteResultOf(PtpStatus.STORE_READ_ONLY))
    }

    @Test
    fun shouldReportReadOnly_whenAccessIsDenied() {
        assertEquals(CameraDeleteResult.ReadOnly, cameraDeleteResultOf(PtpStatus.ACCESS_DENIED))
    }

    @Test
    fun shouldReportNotSupported_whenCameraRejectsTheOperation() {
        assertEquals(
            CameraDeleteResult.NotSupported,
            cameraDeleteResultOf(PtpStatus.OPERATION_NOT_SUPPORTED)
        )
    }

    @Test
    fun shouldReportFailureWithTheCodeName_whenResponseIsUnexpected() {
        val result = cameraDeleteResultOf(PtpStatus.GENERAL_ERROR)

        assertEquals(CameraDeleteResult.Failed("GeneralError"), result)
    }
}
