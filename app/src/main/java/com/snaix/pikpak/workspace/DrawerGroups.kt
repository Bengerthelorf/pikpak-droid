package com.snaix.pikpak.workspace

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Picture
import android.graphics.Rect
import android.graphics.drawable.PictureDrawable
import android.transition.Fade
import android.transition.Slide
import android.transition.Transition
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.transition.Visibility
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewStub
import android.view.ViewTreeObserver
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.view.menu.SubMenuBuilder
import androidx.core.animation.doOnEnd
import androidx.core.view.ViewCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.FileCategory
import com.snaix.pikpak.player.WatchHistory
import com.snaix.pikpak.settings.appearancePreferences
import com.snaix.pikpak.ui.*
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import dev.oneuiproject.oneui.navigation.widget.DrawerNavigationView
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.launch

internal val drawerMoreDestinations = mapOf(
    R.id.nav_recent to Page.Recent,
    R.id.nav_shares to Page.Shares,
    R.id.nav_trash to Page.Trash,
    R.id.nav_watch_history to Page.WatchHistory,
)

@SuppressLint("RestrictedApi", "PrivateResource")
internal class DrawerGroups(
    private val activity: AppCompatActivity,
    private val root: NavDrawerLayout,
    private val drawer: DrawerNavigationView,
    private val model: CloudModel,
) {
    // DrawerNavigationView exposes findMenuItem but no public mutable Menu accessor.
    private val menu = (drawer.findMenuItem(R.id.nav_favorites_menu)!!.subMenu as SubMenuBuilder).parentMenu as MenuBuilder
    private val prefs = model.getApplication<Application>().appearancePreferences()
    private val list = drawer.getChildAt(0) as RecyclerView
    private class Group(val header: MenuItem, val preference: String, var expanded: Boolean) {
        var row: View? = null
        var chevron: ImageView? = null
        var angle = if (expanded) 180f else 0f
        var arrowMotion: ValueAnimator? = null
    }
    private fun item(id: Int) = checkNotNull(drawer.findMenuItem(id))
    private fun group(id: Int, preference: String, initiallyExpanded: Boolean) =
        Group(item(id), preference, prefs.getBoolean(preference, initiallyExpanded))

    private val more = group(R.id.nav_more_destinations, "drawer_more_expanded", false)
    private val favorites = group(R.id.nav_stars_header, "drawer_favorites_expanded", true)
    private val groups = listOf(more, favorites)
    private val moreItems = drawerMoreDestinations.keys.associateWith(::item)
    private val all = item(R.id.nav_favorites)
    private var destination: Page? = null
    private var libraryFirst = false
    private val rows = linkedMapOf<Int, Pair<CloudFile, MenuItem>>()
    private val icons = FileCategory.entries.associateWith { activity.icon(it.symbol) }
    private val pending = linkedSetOf<Group>()
    private var movingGroup: Group? = null
    private var footerMotion: ValueAnimator? = null
    private var startFooterDistance = 0f
    private var footerProgress = 1f
    private var toggleNumber = 0
    private var movingFooter: View? = null
    private var outgoing: ImageView? = null
    private val motionRows = mutableSetOf<View>()
    private val position = IntArray(2)
    private val clip = Rect()
    private val bindHeaders = ViewTreeObserver.OnPreDrawListener {
        groups.forEach { group ->
            val current = drawer.findViewById<View>(group.header.itemId)
            if (current !== group.row) {
                // Clear both stale holders before reusing either one for another header.
                group.chevron?.visibility = View.GONE
                group.row?.let { ViewCompat.setStateDescription(it, null) }
                group.row = current
                group.chevron = null
            }
        }
        groups.forEach { group ->
            val row = group.row ?: return@forEach
            if (group.chevron == null) {
                group.chevron = row.findViewById<ImageView>(R.id.drawer_group_chevron)
                    ?: (row.findViewById<ViewStub>(dev.oneuiproject.oneui.design.R.id.drawer_menu_expand_button_stub)
                        .inflate() as ImageView).apply {
                        id = R.id.drawer_group_chevron
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                applyDisclosureState(group)
            }
            group.chevron?.showWhen(!root.isLargeScreenMode || root.drawerOffset > 0f)
        }
        movingGroup?.let(::clipRowsAboveFooter)
        true
    }

    init {
        favorites.header.icon = activity.icon(Symbol.Star)
        more.header.icon = activity.icon(Symbol.More)
        all.icon = activity.icon(Symbol.ListView)
        drawerMoreDestinations.forEach { (id, page) -> moreItems.getValue(id).icon = activity.icon(page.icon) }
        groups.forEach(::applyChildVisibility)
        drawer.viewTreeObserver.addOnPreDrawListener(bindHeaders)
    }

    private val observer = activity.lifecycleScope.launch {
        model.observe { model.drawerFavorites }.collect { files ->
            menu.stopDispatchingItemsChanged()
            try {
                val shared = rows.values.asSequence().map { it.first }.zip(files.asSequence())
                    .takeWhile { (old, next) -> old == next }.count()
                rows.keys.drop(shared).forEach { id -> menu.removeItem(id); rows.remove(id) }
                files.drop(shared).forEach { file ->
                    val id = View.generateViewId()
                    val item = menu.add(R.id.nav_stars, id, 32, file.name).apply {
                        icon = icons[file.category]
                        contentDescription = activity.getString(R.string.drawer_starred_item, file.name, file.category.label)
                        tooltipText = file.name
                        isVisible = favorites.expanded
                        setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    }
                    rows[id] = file to item
                }
                updateSelection()
            } finally {
                menu.startDispatchingItemsChanged()
            }
        }
    }

    fun orderPrimaryDestinations(startupPage: Page) {
        val next = startupPage == Page.Library
        if (libraryFirst == next) return
        libraryFirst = next
        val drive = item(R.id.nav_files)
        val library = item(R.id.nav_media_library)
        val ordered = if (next) listOf(library, drive) else listOf(drive, library)
        val group = drive.groupId
        val order = minOf(drive.order, library.order)
        menu.stopDispatchingItemsChanged()
        try {
            ordered.forEach { menu.removeItem(it.itemId) }
            ordered.forEachIndexed { index, previous ->
                menu.add(group, previous.itemId, order + index, previous.title).apply {
                    icon = previous.icon
                    isVisible = previous.isVisible
                    isEnabled = previous.isEnabled
                    contentDescription = previous.contentDescription
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
            }
            menu.setGroupCheckable(group, true, true)
        } finally {
            menu.startDispatchingItemsChanged()
        }
    }

    fun select(page: Page) {
        if (destination == page) return
        destination = page
        updateSelection()
    }

    private fun updateSelection() {
        fun update(group: Group, destinationItem: MenuItem?, items: Collection<MenuItem>) {
            val target = destinationItem?.let { if (it.isVisible) it else group.header }
            (items + group.header).forEach { item ->
                if (item !== target && item.isChecked) item.isChecked = false
            }
            if (target?.isChecked == false) target.isChecked = true
        }
        update(favorites, all.takeIf { destination == Page.Favorites }, listOf(all))
        val activeChild = drawerMoreDestinations.entries.firstOrNull { it.value == destination }?.key?.let(moreItems::get)
        update(more, activeChild, moreItems.values)
    }

    private fun isGroupChild(group: Group, id: Int) = if (group === more) id in moreItems else id == all.itemId || id in rows
    private fun children(group: Group): Collection<MenuItem> = if (group === more) moreItems.values
        else rows.values.map { it.second } + all

    private fun applyChildVisibility(group: Group) {
        children(group).forEach { it.isVisible = group.expanded }
    }

    private fun applyDisclosureState(group: Group) {
        group.chevron?.rotation = group.angle
        group.row?.let { row ->
            ViewCompat.setStateDescription(row, activity.getString(
                if (group.expanded) R.string.drawer_stars_expanded else R.string.drawer_stars_collapsed
            ))
        }
    }

    private fun animateArrow(group: Group) {
        group.arrowMotion?.cancel()
        val target = if (group.expanded) 180f else 0f
        if (!canAnimate(group) || group.angle == target) {
            group.angle = target
            applyDisclosureState(group)
            return
        }
        applyDisclosureState(group)
        group.arrowMotion = ValueAnimator.ofFloat(group.angle, target).apply {
            duration = (150L * abs(target - group.angle) / 180f).roundToLong()
            interpolator = ARROW_CURVE
            addUpdateListener {
                group.angle = it.animatedValue as Float
                group.chevron?.rotation = group.angle
            }
            start()
        }
    }

    private fun canAnimate(group: Group) = ValueAnimator.areAnimatorsEnabled() && list.isLaidOut &&
        list.isShown && root.drawerOffset > 0f && group.row?.isAttachedToWindow == true

    private fun clipRowsAboveFooter(group: Group) {
        // Disappearing rows can remain in Android's transition overlay after the menu rebind.
        for (index in 0 until list.childCount) {
            val row = list.getChildAt(index)
            if (isGroupChild(group, row.id)) motionRows.add(row)
        }
        list.findViewById<View>(R.id.drawer_quota_host)?.let { host ->
            movingFooter = host
            // RecyclerView can rebind a frame after the menu notification. Apply the
            // visual position *after each layout* so the new endpoint never flashes.
            group.row?.let { anchor ->
                host.translationY = (startFooterDistance - (host.top - anchor.top)) * (1f - footerProgress)
            }
        }
        val footer = movingFooter?.takeIf { it.isAttachedToWindow && it.height > 0 }
        footer?.getLocationInWindow(position)
        val boundary = if (footer != null) position[1] else Int.MAX_VALUE
        motionRows.forEach { row ->
            if (footer == null || !isGroupChild(group, row.id)) {
                row.clipBounds = null
            } else {
                row.getLocationInWindow(position)
                val height = (boundary - position[1]).coerceIn(0, row.height)
                if (height < row.height) {
                    clip.set(0, 0, row.width, height)
                    row.clipBounds = clip
                } else row.clipBounds = null
            }
        }
        outgoing?.let { row ->
            row.getLocationInWindow(position)
            clip.set(0, 0, row.width, if (footer == null) row.height else (boundary - position[1]).coerceIn(0, row.height))
            row.clipBounds = clip
        }
    }

    private fun clearRowClips() {
        movingGroup = null
        movingFooter?.translationY = 0f
        list.findViewById<View>(R.id.drawer_quota_host)?.translationY = 0f
        movingFooter = null
        motionRows.forEach { it.clipBounds = null }
        motionRows.clear()
    }

    private fun removeOutgoing() {
        outgoing?.let {
            it.animate().cancel()
            list.overlay.remove(it)
        }
        outgoing = null
    }

    private fun fadeOutVisibleRows(group: Group) {
        // The SESL menu immediately reuses the removed holders for other destinations.
        // Record just the visible strip before rebinding, including its current opacity
        // if the user reverses direction. Never render a recycled holder into the overlay.
        val bounds = Rect()
        for (index in 0 until list.childCount) {
            val row = list.getChildAt(index)
            if (isGroupChild(group, row.id)) bounds.union(row.left, row.top, row.right, row.bottom)
        }
        val footer = list.findViewById<View>(R.id.drawer_quota_host)
        val bottom = if (footer != null && footer.height > 0) minOf(list.height, footer.y.toInt()) else list.height
        if (!bounds.intersect(0, 0, list.width, bottom) || bounds.isEmpty) return
        val picture = Picture()
        val canvas = picture.beginRecording(bounds.width(), bounds.height())
        canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
        list.draw(canvas)
        picture.endRecording()
        val copy = ImageView(activity).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(PictureDrawable(picture))
            layout(bounds.left, bounds.top, bounds.right, bounds.bottom)
        }
        outgoing = copy
        list.overlay.add(copy)
        copy.animate().alpha(0f).setDuration(120).setInterpolator(ROW_CURVE).withEndAction {
            list.overlay.remove(copy)
            if (outgoing === copy) outgoing = null
        }.start()
    }

    private val updateVisibility = Runnable {
        val changed = pending.filter { group -> children(group).any { it.isVisible != group.expanded } }
        pending.clear()
        val group = changed.lastOrNull() ?: run {
            if (movingGroup != null) TransitionManager.endTransitions(list)
            footerMotion?.cancel()
            clearRowClips()
            removeOutgoing()
            return@Runnable
        }
        val menuRow = group.row?.takeIf { canAnimate(group) }
        if (menuRow != null) {
            val host = list.findViewById<View>(R.id.drawer_quota_host)
            startFooterDistance = (host?.y?.coerceAtMost(list.height.toFloat()) ?: list.height.toFloat()) - menuRow.top
        }
        // Preserve the position on screen, then let only the new transition move the footer.
        if (movingGroup != null) TransitionManager.endTransitions(list)
        footerMotion?.cancel()
        clearRowClips()
        removeOutgoing()
        if (menuRow != null) {
            footerProgress = 0f
            movingGroup = group
            clipRowsAboveFooter(group)
            if (!group.expanded) fadeOutVisibleRows(group)
            val generation = toggleNumber
            // SESL refreshes the entire menu. Match the real rows by menu ID across rebinds.
            val transition = TransitionSet().apply {
                setMatchOrder(Transition.MATCH_ID)
                if (group.expanded) addTransition(Fade(Fade.IN).apply { addTarget(menuRow.javaClass); duration = 120 })
                // If the expanded list pushes the footer off screen, animate its departing copy.
                addTransition(Slide(Gravity.BOTTOM).apply {
                    mode = Visibility.MODE_OUT
                    addTarget(R.id.drawer_quota_host)
                    duration = 330
                })
                interpolator = ROW_CURVE
            }
            TransitionManager.beginDelayedTransition(list, transition)
            footerMotion = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 330
                interpolator = ROW_CURVE
                addUpdateListener {
                    footerProgress = it.animatedValue as Float
                    list.invalidate()
                }
                doOnEnd {
                    if (generation == toggleNumber) {
                        clearRowClips()
                        if (group.expanded) list.post { if (group.expanded && generation == toggleNumber) revealFirstChild(group) }
                    }
                }
                start()
            }
        }
        menu.stopDispatchingItemsChanged()
        try {
            changed.forEach(::applyChildVisibility)
            updateSelection()
        } finally {
            menu.startDispatchingItemsChanged()
        }
        if (group.expanded && menuRow == null) revealFirstChild(group)
    }

    private fun revealFirstChild(group: Group) {
        list.doOnPreDraw {
            if (!group.expanded || list.scrollState != RecyclerView.SCROLL_STATE_IDLE || root.drawerOffset <= 0f) return@doOnPreDraw
            val headerRow = list.findViewById<View>(group.header.itemId) ?: return@doOnPreDraw
            val manager = list.layoutManager ?: return@doOnPreDraw
            val viewport = Rect()
            if (!list.getLocalVisibleRect(viewport)) return@doOnPreDraw
            val bottom = minOf(viewport.bottom, list.height - list.paddingBottom)
            val firstItem = children(group).firstOrNull { it.isVisible } ?: return@doOnPreDraw
            val first = list.findViewById<View>(firstItem.itemId)
            if (first != null) {
                val clipped = manager.getDecoratedBottom(first) - bottom
                if (clipped > 0) {
                    if (ValueAnimator.areAnimatorsEnabled()) list.smoothScrollBy(0, clipped) else list.scrollBy(0, clipped)
                }
            } else {
                // The next row is below the RecyclerView's bound range. Its layout manager
                // scrolls only until the target enters at the bottom of the viewport.
                val holder = list.findContainingItemView(headerRow) ?: return@doOnPreDraw
                val headerPosition = list.getChildAdapterPosition(holder)
                if (headerPosition != RecyclerView.NO_POSITION) {
                    if (ValueAnimator.areAnimatorsEnabled()) list.smoothScrollToPosition(headerPosition + 1)
                    else list.scrollToPosition(headerPosition + 1)
                }
            }
        }
        list.postInvalidateOnAnimation()
    }

    fun favorite(item: MenuItem): CloudFile? {
        if (!favorites.expanded || !item.isVisible) return null
        val id = rows[item.itemId]?.first?.id ?: return null
        return model.drawerFavorites.firstOrNull { it.id == id }
    }

    fun toggle(id: Int): Boolean {
        val group = groups.firstOrNull { it.header.itemId == id } ?: return false
        group.expanded = !group.expanded
        toggleNumber++
        prefs.edit().putBoolean(group.preference, group.expanded).apply()
        animateArrow(group)
        // The SESL presenter suppresses its own adapter updates during the click callback.
        pending.add(group)
        drawer.removeCallbacks(updateVisibility)
        drawer.post(updateVisibility)
        return true
    }

    fun dispose() {
        toggleNumber++
        drawer.removeCallbacks(updateVisibility)
        groups.forEach { it.arrowMotion?.cancel() }
        footerMotion?.cancel()
        TransitionManager.endTransitions(list)
        removeOutgoing()
        clearRowClips()
        drawer.viewTreeObserver.removeOnPreDrawListener(bindHeaders)
        observer.cancel()
    }

    private companion object {
        val ARROW_CURVE = PathInterpolator(0.33f, 0f, 0.4f, 1f)
        val ROW_CURVE = AccelerateDecelerateInterpolator()
    }
}
