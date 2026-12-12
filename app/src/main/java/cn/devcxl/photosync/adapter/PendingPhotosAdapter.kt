package cn.devcxl.photosync.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox

import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

import cn.devcxl.photosync.R
import cn.devcxl.photosync.databinding.ItemPendingPhotoBinding

/**
 * Display row for one suspected photo.
 *
 * [meta] is pre-formatted by the screen so the adapter carries no formatting or identity rules.
 */
internal data class PendingPhotoRow(
    val id: String,
    val name: String,
    val meta: String
)

/**
 * Applies checkbox semantics to a row so TalkBack announces the selected state and can toggle it
 * with the standard control. Kept as a standalone function so it is testable without a window.
 */
internal fun populatePendingRowAccessibility(
    info: AccessibilityNodeInfoCompat,
    description: String,
    checked: Boolean
) {
    info.className = CheckBox::class.java.name
    info.contentDescription = description
    info.isCheckable = true
    info.isChecked = checked
    info.isClickable = true
    info.isFocusable = true
    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
}

/**
 * Renders the suspected-photo queue with one checkbox per row.
 *
 * The row (not the checkbox) owns the tap so a checkbox tap can never desync from the modeled
 * selection. There is no delete affordance by design.
 */
class PendingPhotosAdapter(
    private val onToggle: (String) -> Unit
) : RecyclerView.Adapter<PendingPhotosAdapter.VH>() {

    private val rows = mutableListOf<PendingPhotoRow>()
    private var selectedIds: Set<String> = emptySet()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = rows[position].id.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemPendingPhotoBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding, onToggle)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = rows[position]
        holder.bind(row, selectedIds.contains(row.id))
    }

    override fun getItemCount(): Int = rows.size

    internal fun submit(newRows: List<PendingPhotoRow>, newSelectedIds: Set<String>) {
        val oldRows = rows.toList()
        val oldSelectedIds = selectedIds
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldRows.size
            override fun getNewListSize(): Int = newRows.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldRows[oldPos].id == newRows[newPos].id

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldRows[oldPos] == newRows[newPos] &&
                    oldSelectedIds.contains(oldRows[oldPos].id) ==
                    newSelectedIds.contains(newRows[newPos].id)
        })
        rows.clear()
        rows.addAll(newRows)
        selectedIds = newSelectedIds
        diff.dispatchUpdatesTo(this)
    }

    internal fun setSelectedIds(newSelectedIds: Set<String>) {
        if (selectedIds == newSelectedIds) return
        val old = selectedIds
        selectedIds = newSelectedIds
        rows.forEachIndexed { index, row ->
            if (old.contains(row.id) != newSelectedIds.contains(row.id)) {
                notifyItemChanged(index)
            }
        }
    }

    class VH(
        private val binding: ItemPendingPhotoBinding,
        private val onToggle: (String) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        internal fun bind(row: PendingPhotoRow, selected: Boolean) {
            binding.pendingItemName.text = row.name
            binding.pendingItemMeta.text = row.meta
            binding.pendingItemCheck.isChecked = selected
            binding.pendingItemCheck.contentDescription = binding.root.context.getString(
                R.string.pending_photos_item_check,
                row.name
            )
            val description = binding.root.context.getString(
                R.string.pending_photos_row_description,
                row.name,
                row.meta
            )
            ViewCompat.setAccessibilityDelegate(
                binding.root,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        populatePendingRowAccessibility(info, description, selected)
                    }
                }
            )
            binding.root.setOnClickListener { onToggle(row.id) }
        }
    }
}
