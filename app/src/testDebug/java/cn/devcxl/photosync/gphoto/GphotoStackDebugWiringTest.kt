package cn.devcxl.photosync.gphoto

import java.util.ServiceLoader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

import cn.devcxl.photosync.ptp.manager.CameraStackGatewayProvider

/** The debug variant carries the gphoto2 provider, but selection still needs the build flag. */
class GphotoStackDebugWiringTest {

    @Test
    fun shouldRegisterGphotoStackProvider_whenDebugVariantIsBuilt() {
        val providers = ServiceLoader.load(
            CameraStackGatewayProvider::class.java,
            javaClass.classLoader,
        ).toList()

        assertEquals(1, providers.size)
        assertTrue(providers.single() is GphotoCameraStackGatewayProvider)
    }
}
