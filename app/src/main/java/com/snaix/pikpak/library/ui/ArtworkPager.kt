package com.snaix.pikpak.library.ui

import android.app.Dialog
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.library.metadata.AdultPoster
import com.snaix.pikpak.library.metadata.AdultPosterView
import com.snaix.pikpak.ui.*

internal class StillPages(private val context: AppCompatActivity, private val images: List<AdultPoster>) :
    RecyclerView.Adapter<StillPages.Still>() {
    class Still(val art: AdultPosterView) : RecyclerView.ViewHolder(art)

    override fun getItemCount() = images.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Still(
        AdultPosterView(context, context.lifecycleScope, gallery = true).apply {
            layoutParams = RecyclerView.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        })
    override fun onBindViewHolder(holder: Still, position: Int) {
        holder.art.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        holder.art.contentDescription = context.getString(R.string.tmdb_gallery_page, position + 1, images.size)
        holder.art.bind(images[position])
    }
    override fun onViewRecycled(holder: Still) = holder.art.bind(null)
}

internal fun showArtworkPager(
    context: AppCompatActivity,
    actions: CloudActions,
    title: String,
    pages: RecyclerView.Adapter<*>,
    start: Int,
    sensitive: Boolean = false,
    select: ((View, Int) -> Unit)? = null,
) {
    if (start !in 0 until pages.itemCount || context.isDestroyed || context.isFinishing) return
    val dialog = Dialog(context, androidx.appcompat.R.style.Theme_AppCompat_DayNight_NoActionBar)
    val layout = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
    val snap = PagerSnapHelper()
    val count = context.label(size = 14f).apply {
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setShadowLayer(context.dp(4).toFloat(), 0f, 1f, Color.BLACK)
        setPadding(0, context.dp(12), 0, context.dp(16))
        visibility = if (pages.itemCount > 1) View.VISIBLE else View.GONE
    }
    val close = context.artworkButton(Symbol.Exit, R.string.ui_close) { dialog.dismiss() }
    val pager = RecyclerView(context).apply {
        layoutManager = layout
        setItemViewCacheSize(0) // Recycle off-screen original bitmaps instead of retaining several large pages.
        adapter = pages
        itemAnimator = null
        overScrollMode = View.OVER_SCROLL_NEVER
        snap.attachToRecyclerView(this)
    }
    val root = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        ViewCompat.setAccessibilityPaneTitle(this, title)
        addView(pager, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(close, FrameLayout.LayoutParams(context.controlTouchSize, context.controlTouchSize, Gravity.TOP or Gravity.END).apply {
            topMargin = context.dp(8)
            marginEnd = context.dp(8)
        })
        val footer = context.column().apply {
            addFullWidth(count)
            if (select != null) addFullWidth(context.button(context.getString(R.string.tmdb_use_image)) {
                snap.findSnapView(layout)?.let { select(it, layout.getPosition(it)) }
            })
        }
        addView(footer, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
    }
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        WindowInsetsCompat.CONSUMED
    }
    fun updateCount(position: Int) { count.text = context.getString(R.string.tmdb_gallery_page, position + 1, pages.itemCount) }
    pager.addOnScrollListener(object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) snap.findSnapView(layout)?.let { updateCount(layout.getPosition(it)) }
        }
    })
    layout.scrollToPosition(start)
    updateCount(start)
    dialog.setContentView(root)
    if (sensitive) dialog.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    actions.show(dialog)
    dialog.window?.apply {
        setLayout(MATCH_PARENT, MATCH_PARENT)
        WindowCompat.setDecorFitsSystemWindows(this, false)
        WindowCompat.getInsetsController(this, root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.requestApplyInsets(root)
    }
}
