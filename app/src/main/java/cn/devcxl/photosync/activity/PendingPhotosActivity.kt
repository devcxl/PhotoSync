package cn.devcxl.photosync.activity

import android.content.Context
import android.content.Intent
import android.os.Bundle

import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager

import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

import cn.devcxl.photosync.R
import cn.devcxl.photosync.adapter.PendingPhotoRow
import cn.devcxl.photosync.adapter.PendingPhotosAdapter
import cn.devcxl.photosync.databinding.ActivityPendingPhotosBinding

/**
 * Batch decision screen for suspected photos the new sync stack could not confirm on its own.
 *
 * The user can import, mark handled or leave with "later"; nothing here deletes a camera
 * original, and leaving never mutates the queue. An empty queue closes the screen, so no empty
 * page is left behind. The screen consumes [PendingPhotosSource] installed by the integration
 * (see [PendingPhotosSourceBinding]); until then it reports the queue as unavailable.
 */
class PendingPhotosActivity : AppCompatActivity(), PendingPhotosView {

    private lateinit var binding: ActivityPendingPhotosBinding
    private lateinit var adapter: PendingPhotosAdapter
    private var presenter: PendingPhotosPresenter? = null
    private var source: PendingPhotosSource? = null
    private var collectJob: Job? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPendingPhotosBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = PendingPhotosAdapter(onToggle = ::onItemToggled)
        binding.pendingPhotoList.layoutManager = LinearLayoutManager(this)
        binding.pendingPhotoList.adapter = adapter

        wireActions()
        registerBackGuard()
        attachBoundSource()
    }

    private fun wireActions() {
        binding.pendingBackButton.setOnClickListener { presenter?.onLater() }
        binding.pendingLaterButton.setOnClickListener { presenter?.onLater() }
        binding.pendingSelectAllCheck.setOnClickListener { presenter?.onSelectAll() }
        binding.pendingImportButton.setOnClickListener {
            lifecycleScope.launch { presenter?.importSelected() }
        }
        binding.pendingMarkHandledButton.setOnClickListener {
            lifecycleScope.launch { presenter?.markHandledSelected() }
        }
        binding.pendingRetryButton.setOnClickListener {
            if (presenter == null) {
                attachBoundSource()
            } else {
                lifecycleScope.launch { presenter?.retry() }
            }
        }
    }

    private fun registerBackGuard() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Leaving is always safe; it merely reads the queue again on re-entry.
                if (busy) return
                val active = presenter
                if (active != null) active.onLater() else finish()
            }
        })
    }

    private fun attachBoundSource() {
        if (source != null) return
        val bound = PendingPhotosSourceBinding.obtain()
        if (bound == null) {
            showUnavailable()
            return
        }
        source = bound
        presenter = PendingPhotosPresenter(
            source = bound,
            view = this,
            onClose = ::finish
        )
        hideStatus()
        collectJob?.cancel()
        collectJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                bound.pendingPhotos.collect { presenter?.onItemsChanged(it) }
            }
        }
    }

    private fun onItemToggled(id: String) {
        presenter?.onToggle(id)
    }

    // region PendingPhotosView

    override fun renderItems(items: List<PendingPhotoItem>, selectedIds: Set<String>) {
        adapter.submit(
            items.map { item ->
                PendingPhotoRow(
                    id = item.id,
                    name = item.name,
                    meta = formatPendingPhotoMeta(item.folder, item.sizeBytes)
                )
            },
            selectedIds
        )
        binding.pendingPhotoList.isVisible = items.isNotEmpty()
    }

    override fun renderCount(total: Int, selected: Int) {
        binding.pendingCountText.text = getString(R.string.pending_photos_count, total, selected)
    }

    override fun renderSelectAll(checked: Boolean, enabled: Boolean) {
        binding.pendingSelectAllCheck.isChecked = checked
        binding.pendingSelectAllCheck.isEnabled = enabled
    }

    override fun renderActions(busy: Boolean, hasSelection: Boolean) {
        this.busy = busy
        binding.pendingBackButton.isEnabled = !busy
        binding.pendingLaterButton.isEnabled = !busy
        binding.pendingImportButton.isEnabled = !busy && hasSelection
        binding.pendingMarkHandledButton.isEnabled = !busy && hasSelection
        binding.pendingProgress.isVisible = busy
    }

    override fun renderStatus(messageRes: Int?, isError: Boolean, retryable: Boolean) {
        if (messageRes == null) {
            hideStatus()
            return
        }
        binding.pendingStatusText.isVisible = true
        binding.pendingStatusText.text = getString(messageRes)
        binding.pendingStatusText.setTextColor(
            ContextCompat.getColor(
                this,
                if (isError) R.color.danger_text else R.color.darkroom_text_secondary
            )
        )
        binding.pendingRetryButton.isVisible = retryable
    }

    override fun closeScreen() {
        finish()
    }

    // endregion

    private fun showUnavailable() {
        binding.pendingPhotoList.isVisible = false
        binding.pendingCountText.text = getString(R.string.pending_photos_unavailable)
        binding.pendingSelectAllCheck.isEnabled = false
        binding.pendingImportButton.isEnabled = false
        binding.pendingMarkHandledButton.isEnabled = false
        binding.pendingStatusText.isVisible = false
        binding.pendingRetryButton.isVisible = true
    }

    private fun hideStatus() {
        binding.pendingStatusText.isVisible = false
        binding.pendingRetryButton.isVisible = false
    }

    companion object {
        /**
         * Entry point for the integration to open the queue screen, e.g. from a count badge or
         * the connected-camera affordance. Only launch it when the queue is non-empty.
         */
        fun newIntent(context: Context): Intent =
            Intent(context, PendingPhotosActivity::class.java)
    }
}
