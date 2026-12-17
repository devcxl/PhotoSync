package cn.devcxl.photosync.ptp.camera

import java.io.File

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import cn.devcxl.photosync.ptp.camera.vendor.SonyCaptureTiming
import cn.devcxl.photosync.ptp.camera.vendor.SonyEventChannel
import cn.devcxl.photosync.ptp.camera.vendor.SonyProfile

class SonyPcTransferTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun shouldImportPcTransferObjectWithoutStorage_whenShootingFileInfoIsReady() = runBlocking {
        val downloadDir = tempFolder.newFolder("sony_pc_downloads")
        val payload = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0x00)
        val transport = SonyPcTestTransport(objectPayload = payload)
        val camera = connect(transport)

        val engine = CameraSyncEngine(
            camera = camera,
            downloadDirectory = { downloadDir },
            transferListener = null,
            downloadedListener = null,
            eventPollFastMs = 10L,
            eventPollIdleMs = 10L,
        )
        val job = launch(Dispatchers.Unconfined) { engine.run() }
        val deadline = System.currentTimeMillis() + 3_000L
        while (transport.downloads == 0 && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        job.cancel()

        val files = downloadDir.listFiles().orEmpty()
        assertEquals(1, files.size)
        assertEquals("DSC0001.JPG", files.first().name)
        assertTrue(files.first().readBytes().contentEquals(payload))
        assertEquals(1, transport.downloads)
        camera.close()
    }

    @Test
    fun shouldSendS1S2SequenceAndSaveMedia_whenRemoteCapture() = runBlocking {
        val transport = SonyPcTestTransport(objectPayload = byteArrayOf(1, 2, 3))
        val camera = connect(transport)

        assertTrue(camera.supportsRemoteCapture)
        assertTrue(camera.remoteCapture())

        val controls = transport.exchanges.filter { it.opcode == 0x9207 }
        assertEquals(4, controls.size)
        assertControl(controls[0], 0xd2c1, 0x0002)
        assertControl(controls[1], 0xd2c2, 0x0002)
        assertControl(controls[2], 0xd2c2, 0x0001)
        assertControl(controls[3], 0xd2c1, 0x0001)

        val saveMedia = transport.exchanges
            .filter { it.opcode == 0x9205 && it.params == listOf(0xd222) }
        assertTrue("save destination must be written", saveMedia.isNotEmpty())
        assertEquals(0x0011, saveMedia.last().data?.u16())
        camera.close()
    }

    @Test
    fun shouldEmitOncePerReadyEdge_whenImageIdIsUnavailable() = runBlocking {
        val transport = SonyPcTestTransport(objectPayload = byteArrayOf(1), shootingFileInfo = 0x8000)
        val session = PtpSession(transport)
        session.open(supportsCloseSession = true)
        val channel = SonyEventChannel(session, 0x012c)

        assertEquals(1, channel.poll().size)
        assertEquals(0, channel.poll().size)
        transport.shootingFileInfo = 0
        assertEquals(0, channel.poll().size)
        transport.shootingFileInfo = 0x8000
        assertEquals(1, channel.poll().size)
        session.closeSession()
    }

    @Test
    fun shouldEmitOnlyForNewImageId_whenImageIdIsAvailable() = runBlocking {
        val transport = SonyPcTestTransport(
            objectPayload = byteArrayOf(1),
            shootingFileInfo = 0x8000,
            includeImageId = true,
            imageId = 1,
        )
        val session = PtpSession(transport)
        session.open(supportsCloseSession = true)
        val channel = SonyEventChannel(session, 0x012c)

        assertEquals(1, channel.poll().size)
        assertEquals(0, channel.poll().size)
        transport.imageId = 2
        assertEquals(1, channel.poll().size)
        session.closeSession()
    }

    @Test
    fun shouldDownloadBothJpegAndRaw_whenShootingFileInfoQueuesRawPlusJpegWithSameImageId() = runBlocking {
        val downloadDir = tempFolder.newFolder("sony_raw_jpeg")
        val jpgBytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0x01)
        val arwBytes = byteArrayOf(0x49, 0x49, 0x2a, 0x00, 0x08)
        val transport = SonyPcTestTransport(
            objectPayload = jpgBytes,
            shootingFileInfo = 0x8002,
            includeImageId = true,
            imageId = 42L,
            queuedObjects = listOf("DSC0042.JPG" to jpgBytes, "DSC0042.ARW" to arwBytes),
        )
        val camera = connect(transport)

        val engine = CameraSyncEngine(
            camera = camera,
            downloadDirectory = { downloadDir },
            transferListener = null,
            downloadedListener = null,
            eventPollFastMs = 10L,
            eventPollIdleMs = 10L,
        )
        val job = launch(Dispatchers.Unconfined) { engine.run() }
        val deadline = System.currentTimeMillis() + 3_000L
        while (transport.downloads < 2 && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        job.cancel()

        val files = downloadDir.listFiles().orEmpty().associateBy { it.name }
        assertEquals(setOf("DSC0042.JPG", "DSC0042.ARW"), files.keys)
        assertTrue(files.getValue("DSC0042.JPG").readBytes().contentEquals(jpgBytes))
        assertTrue(files.getValue("DSC0042.ARW").readBytes().contentEquals(arwBytes))
        assertEquals(2, transport.downloads)
        camera.close()
    }

    @Test
    fun shouldCapPairFollowUpImports_whenCountless0x8000StaysStickyWithSameImageId() = runBlocking {
        val transport = SonyPcTestTransport(
            objectPayload = byteArrayOf(1),
            shootingFileInfo = 0x8000,
            includeImageId = true,
            imageId = 7L,
        )
        val session = PtpSession(transport)
        session.open(supportsCloseSession = true)
        val channel = SonyEventChannel(session, 0x012c)

        assertEquals(1, channel.poll().size)
        channel.onObjectImported(0xffffc001.toInt())
        assertEquals(1, channel.poll().size)
        channel.onObjectImported(0xffffc001.toInt())
        assertEquals(0, channel.poll().size)
        session.closeSession()
    }

    private suspend fun connect(transport: SonyPcTestTransport): PtpCamera {
        val camera = PtpCamera.connectWithTransport(
            usbDevice = null,
            transport = transport,
            profile = SonyProfile(SonyCaptureTiming(0, 0, 0)),
            ioDispatcher = Dispatchers.Unconfined,
            settleDelaysMs = longArrayOf(0L),
        )
        camera.openSession()
        assertFalse("Sony PC transfer must not need a storage baseline", camera.profile.requiresStorageForIngest)
        return camera
    }

    private fun assertControl(exchange: SonyExchange, code: Int, value: Int) {
        assertEquals(listOf(code), exchange.params)
        assertEquals(value, exchange.data?.u16())
    }

    private fun ByteArray.u16(): Int =
        (this[0].toInt() and 0xff) or ((this[1].toInt() and 0xff) shl 8)
}
