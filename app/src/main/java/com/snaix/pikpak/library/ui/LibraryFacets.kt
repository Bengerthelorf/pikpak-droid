package com.snaix.pikpak.library.ui

import com.snaix.pikpak.library.metadata.ActorPortraits
import android.content.Context
import android.icu.text.AlphabeticIndex
import android.icu.text.Collator
import android.icu.util.ULocale
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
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

internal class NameRail(context: Context) : SeslIndexScrollView(context) {
    private var active = 0
    private var dragging = false

    // SESL supplies the actual track bounds, including its end padding. Paint behind
    // the current bucket so the marker and the touch targets share the same scale.
    private val trackBackground = object : GradientDrawable() {
        private val inset = resources.getDimension(androidx.indexscroll.R.dimen.sesl_indexbar_content_padding)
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
            val center = bounds.top + inset + (active + .5f) * step
            val radius = minOf(step * .5f, bounds.width() * .5f)
            if (radius > 0) canvas.drawCircle(bounds.exactCenterX(), center, radius, marker)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // This view's overlay contains the SESL magnified letter preview.
        overlay.clear()
    }

    fun track(label: String?) {
        if (!dragging) highlight(labels.indexOf(label).coerceAtLeast(0))
    }

    private fun highlight(index: Int) {
        if (active == index) return
        active = index
        invalidate()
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

    init {
        visibility = GONE
        setIndexBarTextMode(true)
        setIndexBarBackgroundDrawable(trackBackground)
        enableScrollThumb(false)
        setOnIndexBarEventListener(object : OnIndexBarEventListener {
            override fun onIndexChanged(index: Int) {
                highlight(index)
                // Coalesce jumps while the finger passes over many groups.
                if (pending == null) postDelayed(dispatch, 65)
                pending = targets.getOrNull(index)
            }
            override fun onPressed(y: Float) { dragging = true }
            override fun onReleased(y: Float) {
                dragging = false
                removeCallbacks(dispatch)
                dispatch.run()
            }
        })
    }

    fun bind(entries: Map<String, Int>, select: (Int) -> Unit) {
        jump = select
        val next = entries.values.toList()
        if (targets != next) {
            removeCallbacks(dispatch)
            pending = null
            targets = next
        }
        visibility = if (entries.size > 1) VISIBLE else GONE
        if (entries.keys.toList() != labels) {
            labels = entries.keys.toList()
            highlight(0)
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
        override fun onScrollStateChanged(view: AbsListView, state: Int) = Unit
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
