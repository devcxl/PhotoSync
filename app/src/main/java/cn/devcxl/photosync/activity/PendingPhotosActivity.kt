package cn.devcxl.photosync.activity

import android.content.Context
import android.content.Intent
import android.os.Bundle

import androidx.activity.OnBackPressedCallback
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

import cn.devcxl.photosync.App
import cn.devcxl.photosync.R
import cn.devcxl.photosync.adapter.PendingPhotoRow
import cn.devcxl.photosync.adapter.PendingPhotosAdapter
import cn.devcxl.photosync.databinding.ActivityPendingPhotosBinding

/**
 * Batch decision screen for suspected photos the new sync stack could not confirm on its own.
 *
 * The user can import, backfill records, mark handled or leave with "later"; nothing here
 * deletes a camera original, and leaving never mutates the queue. An empty queue closes the
 * screen. The source is read directly from the process-owned
 * [cn.devcxl.photosync.ptp.manager.UsbPtpConnectionController] held by [App].
 *
 * A running batch can be cancelled explicitly (or by leaving), but the screen waits for the
 * operation to finish its cleanup before it acts, and never starts a second batch meanwhile.
 */
class PendingPhotosActivity : AppCompatActivity(), PendingPhotosView {

    private lateinit var binding: ActivityPendingPhotosBinding
    private lateinit var adapter: PendingPhotosAdapter
    private lateinit var presenter: PendingPhotosPresenter
    private var batchJob: Job? = null
    private var busy = false

    private val metaLabels: PendingPhotoMetaLabels by lazy {
        PendingPhotoMetaLabels(
            separator = getString(R.string.pending_photos_meta_separator),
            bytes = getString(R.string.pending_photos_size_bytes),
            kilobytes = getString(R.string.pending_photos_size_kilobytes),
            megabytes = getString(R.string.pending_photos_size_megabytes),
            unknown = getString(R.string.pending_photos_unknown)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPendingPhotosBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = PendingPhotosAdapter(onToggle = ::onItemToggled)
        binding.pendingPhotoList.layoutManager = LinearLayoutManager(this)
        binding.pendingPhotoList.adapter = adapter

        val source = ControllerPendingPhotosSource(
            (application as App).usbPtpConnectionController
        )
        presenter = PendingPhotosPresenter(source = source, view = this, onClose = ::finish)

        wireActions()
        registerBackGuard()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                source.pendingPhotos.collect { presenter.onItemsChanged(it) }
            }
        }
    }

    private fun wireActions() {
        binding.pendingBackButton.setOnClickListener { leaveOrCancel() }
        binding.pendingLaterButton.setOnClickListener { presenter.onLater() }
        binding.pendingSelectAllCheck.setOnClickListener { presenter.onSelectAll() }
        binding.pendingImportButton.setOnClickListener {
            launchBatch { presenter.importSelected() }
        }
        binding.pendingMarkHandledButton.setOnClickListener {
            launchBatch { presenter.markHandledSelected() }
        }
        binding.pendingRetryButton.setOnClickListener {
            launchBatch { presenter.retry() }
        }
        binding.pendingCancelButton.setOnClickListener { cancelBatch(closeAfter = false) }
    }

    private fun registerBackGuard() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                leaveOrCancel()
            }
        })
    }

    private fun leaveOrCancel() {
        val job = batchJob
        if (busy || job?.isActive == true) {
            cancelBatch(closeAfter = true)
        } else {
            presenter.onLater()
        }
    }

    /** Starts a batch only when no batch is in flight, so a double tap cannot start another. */
    private fun launchBatch(block: suspend () -> Unit) {
        if (batchJob?.isActive == true) return
        batchJob = lifecycleScope.launch { block() }
    }

    /**
     * Cancels the in-flight batch and waits for its cleanup before leaving or allowing another
     * action. Successful items and the unfinished queue stay with the process-owned source.
     */
    private fun cancelBatch(closeAfter: Boolean) {
        val job = batchJob
        if (job == null || !job.isActive) {
            if (closeAfter) finish()
            return
        }
        job.cancel()
        lifecycleScope.launch {
            job.join()
            if (closeAfter) finish()
        }
    }

    private fun onItemToggled(id: String) {
        presenter.onToggle(id)
    }

    // region PendingPhotosView

    override fun renderItems(items: List<PendingPhotoItem>, selectedIds: Set<String>) {
        adapter.submit(items.map(::toRow), selectedIds)
        binding.pendingPhotoList.isVisible = items.isNotEmpty()
    }

    override fun renderCount(total: Int, selected: Int) {
        binding.pendingCountText.text = getString(R.string.pending_photos_count, total, selected)
    }

    override fun renderSelectAll(checked: Boolean, enabled: Boolean) {
        binding.pendingSelectAllCheck.isChecked = checked
        binding.pendingSelectAllCheck.isEnabled = enabled
    }

    override fun renderActions(
        busy: Boolean,
        hasSelection: Boolean,
        canMarkHandled: Boolean,
        importSelection: PendingImportSelection
    ) {
        this.busy = busy
        // Leaving is always possible; while busy it cancels and waits for cleanup first.
        binding.pendingBackButton.isEnabled = true
        binding.pendingLaterButton.isEnabled = !busy
        binding.pendingCancelButton.isVisible = busy
        binding.pendingImportButton.isEnabled = !busy && hasSelection
        binding.pendingImportButton.setText(
            when (importSelection) {
                PendingImportSelection.SELECTED -> R.string.pending_photos_import_selected
                PendingImportSelection.RECORD_ONLY -> R.string.pending_photos_record_only
                PendingImportSelection.MIXED -> R.string.pending_photos_import_and_record
            }
        )
        binding.pendingMarkHandledButton.isEnabled = !busy && canMarkHandled
        binding.pendingProgress.isVisible = busy
    }

    override fun renderQueueHints(readOnlyVisible: Boolean, selectionHintRes: Int?) {
        binding.pendingReadOnlyHint.isVisible = readOnlyVisible
        if (selectionHintRes != null) {
            binding.pendingSelectionHint.setText(selectionHintRes)
            binding.pendingSelectionHint.isVisible = true
        } else {
            binding.pendingSelectionHint.isVisible = false
        }
    }

    override fun renderStatus(messageRes: Int?, isError: Boolean, retryable: Boolean) {
        if (messageRes == null) {
            hideStatus()
            return
        }
        binding.pendingStatusText.text = getString(messageRes)
        binding.pendingStatusText.setTextColor(
            ContextCompat.getColor(
                this,
                if (isError) R.color.danger_text else R.color.darkroom_text_secondary
            )
        )
        binding.pendingStatusText.isVisible = true
        binding.pendingRetryButton.isVisible = retryable
    }

    override fun closeScreen() {
        finish()
    }

    // endregion

    private fun toRow(item: PendingPhotoItem): PendingPhotoRow {
        val meta = formatPendingPhotoMeta(item.folder, item.sizeBytes, metaLabels)
        val state = resolveRowState(item)
        val description = listOfNotNull(
            item.name,
            meta,
            state?.let { getString(it.labelRes) }
        ).joinToString(getString(R.string.pending_photos_description_separator))
        return PendingPhotoRow(
            id = item.id,
            name = item.name,
            meta = meta,
            description = description,
            selectable = item.actionable,
            stateLabel = state?.let { getString(it.labelRes) },
            stateColorRes = state?.colorRes ?: 0
        )
    }

    private fun resolveRowState(item: PendingPhotoItem): PendingRowState? = when {
        !item.actionable && item.downloadedWaitingForRecord -> PendingRowState(
            R.string.pending_photos_state_read_only_record_pending,
            R.color.darkroom_text_muted
        )
        !item.actionable -> PendingRowState(
            R.string.pending_photos_state_read_only,
            R.color.darkroom_text_muted
        )
        item.downloadedWaitingForRecord -> PendingRowState(
            R.string.pending_photos_state_record_pending,
            R.color.status_busy_text
        )
        else -> null
    }

    private fun hideStatus() {
        binding.pendingStatusText.isVisible = false
        binding.pendingRetryButton.isVisible = false
    }

    private data class PendingRowState(@StringRes val labelRes: Int, @ColorRes val colorRes: Int)

    companion object {
        /**
         * Entry point for the integration to open the queue screen, e.g. from the count badge in
         * `MainActivity`. Only launch it when the queue is non-empty.
         */
        fun newIntent(context: Context): Intent =
            Intent(context, PendingPhotosActivity::class.java)
    }
}
