package cn.devcxl.photosync.editor.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Seam under test: [CloudEndpointDisplay] — the confirmation sheet is shareable, so an endpoint must
 * never expose inline credentials or query parameters that look like tokens.
 */
class CloudEndpointDisplayTest {

    @Test
    fun shouldStripInlineCredentialsAndQuery_whenTheUrlCarriesThem() {
        val display = CloudEndpointDisplay.of(
            "https://api-key:api-secret@gateway.example.test:8443/v1?token=SECRET#fragment"
        )

        assertEquals("https://gateway.example.test:8443/v1", display)
        assertFalse(display.contains("api-secret"))
        assertFalse(display.contains("SECRET"))
    }

    @Test
    fun shouldKeepThePlainEndpointUnchanged() {
        assertEquals(
            "https://gateway.example.test/v1",
            CloudEndpointDisplay.of("https://gateway.example.test/v1")
        )
        assertEquals(
            "http://192.168.1.10:8188",
            CloudEndpointDisplay.of("http://192.168.1.10:8188/")
        )
    }

    @Test
    fun shouldStripCredentialsFromAnUnparsableValueInsteadOfEchoingIt() {
        val display = CloudEndpointDisplay.of("gateway.example.test@not a uri?key=SECRET")

        assertFalse(display.contains("SECRET"))
        assertFalse(display.contains("?"))
    }

    @Test
    fun shouldRenderNothing_whenTheEndpointIsBlank() {
        assertEquals("", CloudEndpointDisplay.of("   "))
    }
}
