package cn.devcxl.photosync.gphoto

import java.util.ServiceLoader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

import cn.devcxl.photosync.BuildConfig
import cn.devcxl.photosync.ptp.manager.CameraStackGatewayProvider

/** Release must keep the legacy stack and carry neither the provider nor its native session. */
class GphotoStackReleaseExclusionTest {

    @Test
    fun shouldKeepNewStackDisabled_whenReleaseVariantIsBuilt() {
        assertFalse(BuildConfig.GPHOTO2_NEW_STACK)
    }

    @Test
    fun shouldNotBundleGphotoStackProvider_whenReleaseVariantIsBuilt() {
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("cn.devcxl.photosync.gphoto.GphotoCameraStackGatewayProvider")
        }
    }

    @Test
    fun shouldNotRegisterGphotoStackProvider_whenReleaseVariantIsBuilt() {
        val providers = ServiceLoader.load(
            CameraStackGatewayProvider::class.java,
            javaClass.classLoader,
        ).toList()

        assertEquals(0, providers.size)
    }
}
