package cn.devcxl.photosync.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView

import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView

import cn.devcxl.photosync.R
import cn.devcxl.photosync.databinding.ItemPendingPhotoBinding

/**
 * Display row for one suspected photo.
 *
 * The screen supplies all localized strings so the adapter carries no formatting rules.
 * [selectable] is false for a read-only row; [stateLabel] explains a read-only or
 * downloaded-waiting record state.
 */
internal data class PendingPhotoRow(
    val id: String,
    val name: String,
    val meta: String,
    val description: String,
    val selectable: Boolean = true,
    val stateLabel: String? = null,
    @ColorRes val stateColorRes: Int = 0
)

/**
 * Applies checkbox semantics to a selectable row so TalkBack announces the selected state and
 * can toggle it with the standard control. A read-only row is exposed as disabled text with no
 * click action. Kept standalone for testing without a window.
 */
internal fun populatePendingRowAccessibility(
    info: AccessibilityNodeInfoCompat,
    description: String,
    selectable: Boolean,
    checked: Boolean
) {
    info.contentDescription = description
    info.isEnabled = selectable
    info.isClickable = selectable
    info.isFocusable = true
    if (selectable) {
        info.className = CheckBox::class.java.name
        info.isCheckable = true
        info.isChecked = checked
        info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
    } else {
        info.className = TextView::class.java.name
        info.isCheckable = false
    }
}

/**
 * Renders the suspected-photo queue with one checkbox per row.
 *
 * The row (not the checkbox) owns the tap so a checkbox tap can never desync from the modeled
 * selection. Read-only rows are not clickable and their checkbox is disabled. There is no delete
 * affordance by design.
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
            binding.pendingItemCheck.isEnabled = row.selectable
            binding.pendingItemCheck.isChecked = row.selectable && selected
            binding.pendingItemCheck.contentDescription = binding.root.context.getString(
                R.string.pending_photos_item_check,
                row.name
            )
            binding.pendingItemState.isVisible = row.stateLabel != null
            row.stateLabel?.let { binding.pendingItemState.text = it }
            if (row.stateColorRes != 0) {
                binding.pendingItemState.setTextColor(
                    ContextCompat.getColor(binding.root.context, row.stateColorRes)
                )
            }
            binding.root.setOnClickListener(
                if (row.selectable) {
                    { onToggle(row.id) }
                } else {
                    null
                }
            )
            binding.root.isClickable = row.selectable
            binding.root.isFocusable = row.selectable
            binding.root.alpha = if (row.selectable) 1f else 0.65f
            ViewCompat.setAccessibilityDelegate(
                binding.root,
                object : AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(
                        host: View,
                        info: AccessibilityNodeInfoCompat
                    ) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        populatePendingRowAccessibility(
                            info = info,
                            description = row.description,
                            selectable = row.selectable,
                            checked = selected
                        )
                    }
                }
            )
        }
    }
}
