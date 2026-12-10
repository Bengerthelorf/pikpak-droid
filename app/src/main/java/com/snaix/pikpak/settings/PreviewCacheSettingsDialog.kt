package com.snaix.pikpak.settings

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.preview.PreviewCacheLimits
import com.snaix.pikpak.ui.positiveIntegerDialog

internal const val CACHE_ACTION_RESULT = "preview_cache_action"
internal const val CACHE_ACTION_KEY = "key"
internal const val CACHE_ACTION_VALUE = "value"

class PreviewCacheSettingsDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val key = requireNotNull(requireArguments().getString(CACHE_ACTION_KEY))
        val builder = AlertDialog.Builder(requireContext()).setNegativeButton(R.string.preview_cache_cancel, null)
        val limits = PreviewCacheLimits.read(requireContext().appearancePreferences())
        val isSize = key == PreviewCacheLimits.SIZE_KEY
        val title = if (isSize) R.string.preview_cache_size_dialog_title else R.string.preview_cache_count_dialog_title
        return builder.setTitle(title)
            .setMessage(R.string.preview_cache_limit_description)
            .positiveIntegerDialog(title, R.string.preview_cache_positive_integer, R.string.preview_cache_save,
                initial = if (isSize) limits.maxMiB else limits.maxEntries,
            ) { value ->
                submit(key, value)
            }
    }

    private fun submit(key: String, value: Int) {
        parentFragmentManager.setFragmentResult(CACHE_ACTION_RESULT, bundleOf(CACHE_ACTION_KEY to key, CACHE_ACTION_VALUE to value))
    }

    companion object {
        fun newInstance(key: String) = PreviewCacheSettingsDialog().apply {
            arguments = bundleOf(CACHE_ACTION_KEY to key)
        }
    }
}
