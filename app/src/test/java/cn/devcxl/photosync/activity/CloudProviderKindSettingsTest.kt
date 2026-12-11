package cn.devcxl.photosync.activity

import android.app.Application

import org.junit.Assert.assertArrayEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

import cn.devcxl.photosync.R
import cn.devcxl.photosync.editor.cloud.CloudProviderKind

/**
 * Seam under test: the provider spinner of the cloud settings page.
 *
 * `CloudSettingsFormBinder` maps a spinner position straight onto [CloudProviderKind.entries], so the
 * string array and the enum must stay in the same order — otherwise picking "Ark" would persist
 * another provider's kind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CloudProviderKindSettingsTest {

    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @Test
    fun shouldListEveryProviderKindInEnumOrder_whenTheSpinnerIsBuilt() {
        val expected = CloudProviderKind.entries.map { kind ->
            context.getString(
                when (kind) {
                    CloudProviderKind.OPENAI_COMPATIBLE -> R.string.cloud_kind_openai
                    CloudProviderKind.GEMINI -> R.string.cloud_kind_gemini
                    CloudProviderKind.COMFY_UI -> R.string.cloud_kind_comfy
                    CloudProviderKind.ARK -> R.string.cloud_kind_ark
                }
            )
        }

        assertArrayEquals(
            expected.toTypedArray(),
            context.resources.getStringArray(R.array.cloud_provider_kinds)
        )
    }
}
