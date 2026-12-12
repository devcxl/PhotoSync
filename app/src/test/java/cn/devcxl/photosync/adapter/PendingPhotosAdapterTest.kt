package cn.devcxl.photosync.adapter

import android.app.Application
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.TextView

import androidx.appcompat.view.ContextThemeWrapper

import cn.devcxl.photosync.R

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PendingPhotosAdapterTest {

    private lateinit var parent: FrameLayout
    private lateinit var adapter: PendingPhotosAdapter
    private val toggled = mutableListOf<String>()

    private val first = PendingPhotoRow(
        id = "a",
        name = "DSC0001.ARW",
        meta = "100CANON · 24.0 MB"
    )
    private val second = PendingPhotoRow(
        id = "b",
        name = "DSC0002.JPG",
        meta = "—"
    )

    @Before
    fun setUp() {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_PhotoSync
        )
        parent = FrameLayout(context)
        toggled.clear()
        adapter = PendingPhotosAdapter { id -> toggled += id }
        adapter.submit(listOf(first, second), emptySet())
    }

    @Test
    fun shouldRenderNameAndMeta_whenBound() {
        val holder = bind(position = 0)

        assertEquals("DSC0001.ARW", text(holder.itemView, R.id.pendingItemName))
        assertEquals("100CANON · 24.0 MB", text(holder.itemView, R.id.pendingItemMeta))
    }

    @Test
    fun shouldRenderUnknownMeta_whenRowHasFallback() {
        val holder = bind(position = 1)

        assertEquals("DSC0002.JPG", text(holder.itemView, R.id.pendingItemName))
        assertEquals("—", text(holder.itemView, R.id.pendingItemMeta))
    }

    @Test
    fun shouldShowChecked_whenItemIsSelected() {
        adapter.setSelectedIds(setOf(first.id))
        val holder = bind(position = 0)

        assertTrue(checkBox(holder.itemView).isChecked)
    }

    @Test
    fun shouldShowUnchecked_whenItemIsNotSelected() {
        val holder = bind(position = 1)

        assertFalse(checkBox(holder.itemView).isChecked)
    }

    @Test
    fun shouldDispatchToggle_whenRowTapped() {
        val holder = bind(position = 1)

        holder.itemView.performClick()

        assertEquals(listOf(second.id), toggled)
    }

    @Test
    fun shouldUpdateCheckbox_whenSelectionChanges() {
        val holder = bind(position = 0)
        assertFalse(checkBox(holder.itemView).isChecked)

        adapter.setSelectedIds(setOf(first.id))

        val bound = bind(position = 0)
        assertTrue(checkBox(bound.itemView).isChecked)
    }

    @Test
    fun shouldDropRow_whenSubmitRemovesItem() {
        adapter.submit(listOf(second), emptySet())

        assertEquals(1, adapter.itemCount)
        val holder = bind(position = 0)
        assertEquals("DSC0002.JPG", text(holder.itemView, R.id.pendingItemName))
    }

    private fun bind(position: Int): PendingPhotosAdapter.VH {
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, position)
        return holder
    }

    private fun text(root: View, id: Int): String =
        root.findViewById<TextView>(id).text.toString()

    private fun checkBox(root: View): CheckBox = root.findViewById(R.id.pendingItemCheck)
}
