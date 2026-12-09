package com.snaix.pikpak

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.R as AppCompatResources
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.view.doOnDetach
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.view.updatePaddingRelative
import com.google.android.material.bottomsheet.BottomSheetDialog
import dev.oneuiproject.oneui.app.SemBottomSheetDialogFragment

internal class CloudActionSheet : SemBottomSheetDialogFragment(R.layout.cloud_action_sheet) {
    var heading: String = ""
    var actions: List<Choice> = emptyList()
    var navigateUp: (() -> Unit)? = null

    override fun getTheme() = R.style.CloudActionSheetDialog

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The commands are scoped to the current screen and are not restored after recreation.
        if (actions.isEmpty()) showsDialog = false
    }

    @SuppressLint("PrivateResource") // Reuse the list row supplied by the app's SESL AppCompat dependency.
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        if (actions.isEmpty()) return
        super.onViewCreated(view, savedInstanceState)

        val sheet = dialog as BottomSheetDialog
        val panel = checkNotNull(sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet))
        val decor = view.rootView
        fun updateBounds(insets: WindowInsetsCompat?) {
            val edge = resources.getDimensionPixelSize(R.dimen.cloud_sheet_edge_inset)
            val bottomSpace = resources.getDimensionPixelSize(R.dimen.cloud_sheet_bottom_space)
            val safe = insets?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val navigation = insets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            val gestures = insets?.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())?.bottom ?: 0
            val left = maxOf(edge, safe?.left ?: 0)
            val right = maxOf(edge, safe?.right ?: 0)
            if (left != decor.paddingLeft || right != decor.paddingRight) decor.updatePadding(left = left, right = right)

            // SESL already positions the panel above the navigation bar. Reserve only
            // the remaining cutout/gesture area and the normal inside breathing room.
            val insideBottom = bottomSpace + maxOf(safe?.bottom ?: 0, gestures, navigation) - navigation
            if (insideBottom != view.paddingBottom) view.updatePadding(bottom = insideBottom)

            // Measure the ListView within the same vertical space that SESL uses for
            // the expanded offset, so a long panel never lays out beyond that viewport.
            if (decor.height > 0) {
                val available = (decor.height - decor.paddingTop - decor.paddingBottom - (safe?.top ?: 0) - navigation)
                    .coerceAtLeast(1)
                if (sheet.behavior.maxHeight != available) {
                    sheet.behavior.maxHeight = available
                    panel.requestLayout()
                }
            }
        }
        val onWindowLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateBounds(ViewCompat.getRootWindowInsets(decor))
        }
        view.doOnAttach {
            decor.addOnLayoutChangeListener(onWindowLayout)
            view.doOnDetach { decor.removeOnLayoutChangeListener(onWindowLayout) }
            updateBounds(ViewCompat.getRootWindowInsets(decor))
            ViewCompat.requestApplyInsets(view)
        }
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            updateBounds(insets)
            insets
        }

        ViewCompat.setAccessibilityPaneTitle(view, heading)
        view.findViewById<TextView>(R.id.cloud_sheet_title).text = heading
        view.findViewById<AppCompatImageButton>(R.id.cloud_sheet_up).apply {
            val up = navigateUp
            isVisible = up != null
            if (up != null) {
                fun openParent() {
                    dismissNow()
                    up()
                }
                setImageDrawable(context.icon(Symbol.Back)?.apply { isAutoMirrored = true })
                setOnClickListener {
                    it.confirmHapticFeedback()
                    openParent()
                }
                sheet.onBackPressedDispatcher.addCallback(viewLifecycleOwner) { openParent() }
            }
        }
        val rowInset = resources.getDimensionPixelSize(R.dimen.cloud_sheet_content_inset) -
            resources.getDimensionPixelSize(R.dimen.cloud_sheet_list_inset)
        view.findViewById<ListView>(R.id.cloud_sheet_actions).apply {
            isNestedScrollingEnabled = true
            adapter = object : ArrayAdapter<Choice>(context, AppCompatResources.layout.sesl_select_dialog_item, actions) {
                override fun getViewTypeCount() = 2

                override fun getItemViewType(position: Int) = if (checkNotNull(getItem(position)).separated) 1 else 0

                override fun getView(position: Int, old: View?, parent: ViewGroup): View {
                    val choice = checkNotNull(getItem(position))
                    val recycled = old?.findViewById<TextView>(android.R.id.text1)
                    val row = super.getView(position, recycled, parent) as TextView
                    // ListView measures detached rows. Resolve their relative padding and
                    // compound icons before line wrapping is used to determine row height.
                    row.layoutDirection = parent.layoutDirection
                    row.bindChoice(choice, rowInset)
                    if (old != null || !choice.separated) return old ?: row
                    return context.column().apply {
                        val divider = View(context).apply {
                            setBackgroundColor(context.themeColor(AppCompatResources.attr.seslDialogDivderColor))
                        }
                        addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1)).apply {
                            marginStart = rowInset
                            marginEnd = rowInset
                        })
                        addFullWidth(row)
                    }
                }
            }
            setOnItemClickListener { _, row, index, _ ->
                val perform = actions[index].action
                row.confirmHapticFeedback()
                dismissNow()
                perform()
            }
        }
    }

    private fun TextView.bindChoice(choice: Choice, rowInset: Int) {
        minimumHeight = maxOf(minimumHeight, context.controlTouchSize)
        isSingleLine = false
        ellipsize = null
        val color = if (choice.dangerous) context.themeColor(com.google.android.material.R.attr.colorError)
            else context.themeColor(android.R.attr.textColorPrimary, currentTextColor)
        val hintColor = context.contentTextColors(secondary = true)?.defaultColor
            ?: context.themeColor(android.R.attr.textColorSecondary, color)
        text = choice.detail?.let { detail ->
            SpannableString("${choice.title}\n$detail").apply {
                val detailStart = choice.title.length + 1
                setSpan(RelativeSizeSpan(0.82f), detailStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(hintColor), detailStart, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        } ?: choice.title
        setTextColor(color)
        updatePaddingRelative(start = rowInset, end = rowInset)
        compoundDrawablePadding = context.dp(12)
        val icon = context.icon(choice.icon, color)?.apply { setBounds(0, 0, context.dp(22), context.dp(22)) }
        val indicator = when {
            choice.opensSubmenu -> context.icon(Symbol.ChevronEnd, hintColor)?.apply { isAutoMirrored = true }
            choice.selected == true -> context.icon(Symbol.Check, color)
            else -> null
        }?.apply { setBounds(0, 0, context.dp(20), context.dp(20)) }
        setCompoundDrawablesRelative(icon, null, indicator, null)
        ViewCompat.setStateDescription(this, choice.selected?.let { if (it) appString(R.string.ui_selected) else appString(R.string.ui_unselected) })
    }

    override fun onStart() {
        super.onStart()
        if (actions.isEmpty()) dismissAllowingStateLoss() else capNativeWidth()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        capNativeWidth()
    }

    private fun capNativeWidth() {
        val sheet = dialog as? BottomSheetDialog ?: return
        val cap = resources.getDimensionPixelSize(R.dimen.cloud_sheet_max_width)
        val nativeWidth = sheet.behavior.maxWidth.takeIf { it > 0 } ?: cap
        sheet.behavior.maxWidth = minOf(nativeWidth, cap)
        sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.requestLayout()
    }

    companion object {
        const val TAG = "cloud-actions"
    }
}
