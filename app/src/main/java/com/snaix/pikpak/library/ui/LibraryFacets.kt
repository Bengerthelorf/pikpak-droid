package com.snaix.pikpak.library.ui

import com.snaix.pikpak.library.metadata.ActorPortraits
import android.animation.ValueAnimator
import android.content.Context
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import android.icu.text.AlphabeticIndex
import android.icu.text.Collator
import android.icu.util.ULocale
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.HapticFeedbackConstants
import android.view.accessibility.AccessibilityManager
import android.widget.*
import kotlinx.coroutines.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.widget.doAfterTextChanged
import androidx.indexscroll.widget.SeslIndexScrollView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.ChipGroup
import com.snaix.pikpak.R
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.library.*
import com.snaix.pikpak.settings.AppLanguages
import com.snaix.pikpak.ui.*
import java.util.Locale

internal class FacetHolder(context: Context) : RecyclerView.ViewHolder(ChipGroup(context).apply {
    chipSpacingHorizontal = context.dp(6)
    chipSpacingVertical = context.dp(8)
    setPaddingRelative(context.dp(16), 0, context.dp(16), context.dp(8))
}) {
    fun bind(values: Map<String, () -> Unit>) = with(itemView as ChipGroup) {
        removeAllViews()
        values.forEach { (name, open) ->
            addView(context.button(name, open).apply {
                minimumHeight = context.dp(48)
                setPaddingRelative(context.dp(14), 0, context.dp(14), 0)
            })
        }
    }
}

/** Use the same ICU buckets for ordering and for the destinations on the index bar. */
internal class NameIndex private constructor(locale: Locale) {
    companion object {
        private var cached: Pair<Locale, NameIndex>? = null
        fun current(): NameIndex {
            val locale = AppLanguages.locale
            return cached?.takeIf { it.first == locale }?.second ?: NameIndex(locale).also { cached = locale to it }
        }
    }

    private val language = ULocale.addLikelySubtags(ULocale.forLocale(locale))
    private val order = if (language.language == "zh") language.setKeywordValue("collation",
        if (language.script == "Hant") "stroke" else "pinyin") else language
    private val collator = Collator.getInstance(order)
    private val index = AlphabeticIndex<String>(order).addLabels(Locale.ENGLISH, Locale.JAPANESE).buildImmutableIndex()

    private fun bucket(name: String): Int {
        val n = index.getBucketIndex(name)
        return if (index.getBucket(n).labelType == AlphabeticIndex.Bucket.LabelType.NORMAL) n else Int.MAX_VALUE
    }

    val comparator = Comparator<String> { a, b ->
        bucket(a).compareTo(bucket(b)).takeIf { it != 0 } ?: collator.compare(a, b)
    }

    fun label(name: String): String {
        val n = bucket(name)
        return if (n == Int.MAX_VALUE) "#" else index.getBucket(n).label.removeSuffix("劃").removeSuffix("画")
    }
}

/** Pull the trailing edge only while crossing a boundary. Both ends settle on a round dot. */
internal fun indexStretch(position: Float, target: Int): Float {
    val delta = target - position
    val phase = abs(delta).coerceIn(0f, 1f)
    return kotlin.math.sign(delta) * 2.4f * phase * (1f - phase)
}

/** The previous cell has a short hold zone to avoid toggling on finger jitter. */
internal fun indexCell(position: Float, previous: Int, count: Int): Int {
    if (count <= 0) return -1
    if (previous in 0 until count && position >= previous - .08f && position < previous + 1.08f) return previous
    return position.toInt().coerceIn(0, count - 1)
}

internal class NameRail(context: Context) : SeslIndexScrollView(context) {
    private var active = 0
    private var dragging = false
    // Several short sections can occupy the same row. A programmatic jump must not
    // immediately select the first item of that row, or the final bucket near the end.
    private var fromIndex = false
    private var markerPosition = 0f
    private val snap = ValueAnimator().apply {
        addUpdateListener {
            markerPosition = it.animatedValue as Float
            invalidate()
        }
    }
    private val magnet = OvershootInterpolator(.85f)
    private val fastSnap = android.view.animation.DecelerateInterpolator(1.8f)

    // SESL supplies the actual track bounds, including its end padding. Paint behind
    // the current bucket so the marker and the touch targets share the same scale.
    // SESL 8 reserves 4dp at each end of its index bar.
    private val inset = context.dp(4).toFloat()
    private val trackBackground = object : GradientDrawable() {
        private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = androidx.core.graphics.ColorUtils.setAlphaComponent(context.accentColor(), 105)
        }
        init {
            cornerRadius = context.dp(24).toFloat()
            setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(context.label().currentTextColor, 10))
        }

        override fun draw(canvas: Canvas) {
            super.draw(canvas)
            if (labels.isEmpty()) return
            val step = (bounds.height() - 2 * inset) / labels.size
            // Only the highlight moves. Rows and the destinations remain discrete ICU buckets.
            val center = bounds.top + inset + (markerPosition + .5f) * step
            val radius = minOf(step * .5f, bounds.width() * .5f)
            if (radius <= 0f) return
            val stretch = indexStretch(markerPosition, active) * radius
            val x = bounds.exactCenterX()
            canvas.drawRoundRect(x - radius, center - radius - maxOf(0f, stretch),
                x + radius, center + radius - minOf(0f, stretch), radius, radius, marker)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // This view's overlay contains the SESL magnified letter preview.
        overlay.clear()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(dispatch)
        pending = null
        dragging = false
        fromIndex = false
        snap.cancel()
        markerPosition = active.toFloat()
        super.onDetachedFromWindow()
    }

    fun followList() { fromIndex = false }

    fun track(label: String?) {
        // RecyclerView can have NO_POSITION for one layout pass. Never bounce to the first letter.
        if (dragging || fromIndex || pending != null) return
        val index = labels.indexOf(label)
        if (index >= 0) highlight(index)
    }

    private fun highlight(index: Int, animate: Boolean = true) {
        if (index !in labels.indices || (animate && active == index)) return
        snap.cancel()
        active = index
        val distance = abs(index - markerPosition)
        if (!animate || !isLaidOut || !isShown || !ValueAnimator.areAnimatorsEnabled() || distance < .01f) {
            markerPosition = index.toFloat()
            invalidate()
            return
        }
        // Retarget from the drawn location, including halfway through the preceding step.
        // A fling should never queue one animation per skipped group.
        snap.setFloatValues(markerPosition, index.toFloat())
        snap.duration = if (distance <= 1.4f) 168L else 115L
        snap.interpolator = if (distance <= 1.4f) magnet else fastSnap
        snap.start()
    }

    private var targets = emptyList<Int>()
    private var labels = emptyList<String>()
    private var jump: (Int) -> Unit = {}
    private var pending: Int? = null
    private val dispatch = Runnable {
        val target = pending
        pending = null
        if (target != null && isShown) jump(target)
    }

    private var touchIndex = -1
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)

    private fun selectIndex(index: Int) {
        val target = targets.getOrNull(index) ?: return
        fromIndex = true
        highlight(index)
        if (pending == null) postOnAnimation(dispatch)
        pending = target
    }

    private fun releaseIndex() {
        dragging = false
        touchIndex = -1
        removeCallbacks(dispatch)
        dispatch.run()
    }

    // SESL delays a stationary press by 200ms, so a short tap without MOVE can be lost.
    // Handle a single contact on the painted rail directly. Keep SESL accessibility navigation.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (accessibility?.isTouchExplorationEnabled == true) return super.onTouchEvent(event)
        val bounds = trackBackground.bounds
        val height = bounds.height() - 2f * inset
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val edge = context.dp(5)
            if (labels.size < 2 || height <= 0 || event.x < bounds.left - edge || event.x > bounds.right + edge ||
                event.y < bounds.top || event.y > bounds.bottom) return false
            parent?.requestDisallowInterceptTouchEvent(true)
            dragging = true
            touchIndex = -1
        } else if (!dragging) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || height <= 0 || labels.isEmpty()) {
            pending = null
            releaseIndex()
            parent?.requestDisallowInterceptTouchEvent(false)
            return true
        }
        val index = indexCell((event.y - bounds.top - inset) * labels.size / height, touchIndex, labels.size)
        if (index != touchIndex) {
            touchIndex = index
            if (index != active) {
                performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 34)
                    HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK)
            }
            selectIndex(index)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            releaseIndex()
            parent?.requestDisallowInterceptTouchEvent(false)
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    init {
        visibility = GONE
        setIndexBarTextMode(true)
        setIndexBarBackgroundDrawable(trackBackground)
        enableScrollThumb(false)
        setOnIndexBarEventListener(object : OnIndexBarEventListener {
            override fun onIndexChanged(index: Int) = selectIndex(index)
            override fun onPressed(y: Float) { dragging = true }
            override fun onReleased(y: Float) = releaseIndex()
        })
    }

    fun bind(entries: Map<String, Int>, select: (Int) -> Unit) {
        jump = select
        val next = entries.values.toList()
        val names = entries.keys.toList()
        if (targets != next || names != labels) {
            removeCallbacks(dispatch)
            pending = null
            dragging = false
            fromIndex = false
            targets = next
        }
        visibility = if (entries.size > 1) VISIBLE else GONE
        if (names != labels) {
            snap.cancel()
            labels = names
            highlight(0, animate = false)
            if (labels.size > 1) setSimpleIndexScroll(labels.toTypedArray(), context.dp(26))
        }
    }
}

internal fun showCategoryExclusions(context: Context, actions: CloudActions, excluded: Set<LibraryCategory>,
    save: (Set<LibraryCategory>) -> Unit) {
    val options = LibraryCategory.entries.filterNot { it == LibraryCategory.All }
    val checked = BooleanArray(options.size) { options[it] in excluded }
    actions.show(AlertDialog.Builder(context).setTitle(R.string.library_exclude_categories)
        .setMultiChoiceItems(options.map { context.getString(it.label) }.toTypedArray(), checked) { _, i, value -> checked[i] = value }
        .setNegativeButton(R.string.ui_cancel, null)
        .setPositiveButton(android.R.string.ok) { _, _ -> save(options.filterIndexed { i, _ -> checked[i] }.toSet()) }.create())
}

internal fun showFacetPicker(context: Context, actions: CloudActions, actors: Boolean, counts: Map<String, Int>,
    filter: LibraryNsfwFilter, portraits: ActorPortraits?, applyFilter: (LibraryNsfwFilter) -> Unit) {
    val index = NameIndex.current()
    val names = counts.keys.sortedWith(index.comparator)
    val selected = (if (actors) listOfNotNull(filter.actor) else filter.tags).mapTo(linkedSetOf()) { it.lowercase() }
    val search = AppCompatEditText(context).apply { setSingleLine(); setHint(R.string.ui_search) }
    val mode = if (actors) null else TagMatchButton(context, filter.requireAll)
    val list = ListView(context).apply {
        isVerticalScrollBarEnabled = false
        choiceMode = if (actors) ListView.CHOICE_MODE_NONE else ListView.CHOICE_MODE_MULTIPLE
        setPaddingRelative(0, 0, context.dp(30), 0)
    }
    val rail = NameRail(context)
    val layout = context.column().apply {
        setPaddingRelative(context.dp(20), 0, context.dp(12), 0)
        addView(context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(search, LinearLayout.LayoutParams(0, -2, 1f))
            mode?.let {
                addView(it, LinearLayout.LayoutParams(context.dp(48), context.dp(48)).apply {
                    marginStart = context.dp(8)
                })
            }
        })
        addView(FrameLayout(context).apply { addView(list); addView(rail) },
            LinearLayout.LayoutParams(-1, context.dp(360), 1f))
    }
    val scope = MainScope()
    val people = if (actors) ActorAdapter(context, counts, filter.actor, portraits, scope) else null
    val tags = if (actors) null else ArrayAdapter<String>(context, android.R.layout.simple_list_item_multiple_choice)
    list.adapter = people ?: tags
    var visible = names
    fun update(query: String) {
        visible = names.filter { it.contains(query.trim(), ignoreCase = true) }
        list.clearChoices()
        people?.submit(visible)
        tags?.clear()
        tags?.addAll(visible.map { "$it  ·  ${counts.getValue(it)}" })
        val positions = linkedMapOf<String, Int>()
        visible.forEachIndexed { i, name ->
            if (!actors && name.lowercase() in selected) list.setItemChecked(i, true)
            positions.putIfAbsent(index.label(name), i)
        }
        rail.bind(positions, list::setSelection)
        list.setSelection(0)
    }
    list.setOnScrollListener(object : AbsListView.OnScrollListener {
        override fun onScrollStateChanged(view: AbsListView, state: Int) {
            if (state == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) rail.followList()
        }
        override fun onScroll(view: AbsListView, first: Int, count: Int, total: Int) {
            val position = if (first > 0 && !view.canScrollVertically(1)) total - 1 else first
            rail.track(visible.getOrNull(position)?.let(index::label))
        }
    })
    update("")
    search.doAfterTextChanged { update(it.toString()) }
    val builder = AlertDialog.Builder(context)
        .setTitle(if (actors) R.string.library_actor_directory else R.string.library_nsfw_tags)
        .setView(layout)
        .setNegativeButton(R.string.ui_cancel, null)
        .setNeutralButton(if (actors) R.string.library_nsfw_all_actors else R.string.library_nsfw_all_tags) { _, _ ->
            applyFilter(if (actors) filter.copy(actor = null) else filter.copy(tags = emptySet()))
        }
    if (!actors) builder.setPositiveButton(android.R.string.ok) { _, _ ->
        applyFilter(filter.copy(tags = names.filter { it.lowercase() in selected }.toSet(),
            requireAll = mode?.requireAll == true))
    }
    val dialog = builder.create()
    list.setOnItemClickListener { _, _, i, _ ->
        val name = visible[i]
        if (actors) {
            dialog.dismiss()
            applyFilter(filter.copy(actor = name))
        } else if (list.isItemChecked(i)) selected.add(name.lowercase()) else selected.remove(name.lowercase())
    }
    dialog.setOnDismissListener { scope.cancel() }
    actions.show(dialog)
}
