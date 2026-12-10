package com.snaix.pikpak.library

import android.content.Context
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.SplittableRandom
import org.json.JSONObject

internal enum class LibraryCollection(val label: Int) {
    All(R.string.library_all), Recent(R.string.library_collection_recent),
    Unfinished(R.string.library_collection_unfinished), Unwatched(R.string.library_collection_unwatched),
    Custom(R.string.library_collection_custom),
}

internal enum class LibraryWatchCondition(val label: Int) {
    Any(R.string.library_watch_any), Unwatched(R.string.library_collection_unwatched),
    InProgress(R.string.library_collection_unfinished), Finished(R.string.watch_finished),
    Unknown(R.string.library_watch_unknown),
}

internal data class LibraryRule(
    val title: String,
    val category: LibraryCategory = LibraryCategory.All,
    val label: MediaLabel? = null,
    val watch: LibraryWatchCondition = LibraryWatchCondition.Any,
    val days: Int? = null,
)

internal data class LibraryCollections(val selected: LibraryCollection = LibraryCollection.All, val custom: LibraryRule? = null)

internal class LibraryCollectionStore(private val context: Context) {
    private fun name(owner: String) = "library-collections-${digestKey(owner)}"
    private fun prefs(owner: String) = context.getSharedPreferences(name(owner), Context.MODE_PRIVATE)

    fun read(owner: String): LibraryCollections {
        val value = prefs(owner).getString("collections", null) ?: return LibraryCollections()
        return runCatching {
            val row = JSONObject(value)
            val rule = row.optJSONObject("custom")?.let {
                LibraryRule(it.getString("title"), LibraryCategory.valueOf(it.getString("kind")),
                    it.stringOrNull("color")?.let(MediaLabel::valueOf), LibraryWatchCondition.valueOf(it.getString("watch")),
                    it.optInt("days").takeIf { days -> days in setOf(7, 30, 90) })
            }
            val selected = LibraryCollection.valueOf(row.getString("selected"))
            LibraryCollections(selected.takeUnless { it == LibraryCollection.Custom && rule == null } ?: LibraryCollection.All, rule)
        }.getOrDefault(LibraryCollections())
    }

    fun write(owner: String, selected: LibraryCollection, custom: LibraryRule?) {
        val rule = custom ?: read(owner).custom
        require(selected != LibraryCollection.Custom || rule != null)
        val value = JSONObject().put("selected", selected.name).put("custom", rule?.let {
            JSONObject().put("title", it.title).put("kind", it.category.name).put("color", it.label?.name)
                .put("watch", it.watch.name).put("days", it.days)
        })
        check(prefs(owner).edit().putString("collections", value.toString()).commit())
    }

    fun forget(owner: String) { context.deleteSharedPreferences(name(owner)) }
}

internal fun LibraryPresentation.watchStatus(file: String): LibraryWatchCondition {
    val evidence = history[file]
    return when {
        file in finishedLocally || evidence?.finished == true -> LibraryWatchCondition.Finished
        evidence?.positionMs == 0L -> LibraryWatchCondition.Unwatched
        (evidence?.positionMs ?: 0L) > 0L -> LibraryWatchCondition.InProgress
        else -> LibraryWatchCondition.Unknown
    }
}

/** Rules match the same media file for every condition, including within a multi-version work. */
internal fun LibraryPresentation.collectionWorks(
    category: LibraryCategory,
    color: MediaLabel?,
    now: Instant = Instant.now(),
    randomSeed: Long? = null,
): List<LibraryWork> {
    val custom = collections.custom.takeIf { collections.selected == LibraryCollection.Custom }
    val days = if (collections.selected == LibraryCollection.Recent) 30 else custom?.days
    val after = days?.let { now.minus(it.toLong(), ChronoUnit.DAYS) }
    val watch = when (collections.selected) {
        LibraryCollection.Unfinished -> LibraryWatchCondition.InProgress
        LibraryCollection.Unwatched -> LibraryWatchCondition.Unwatched
        else -> custom?.watch ?: LibraryWatchCondition.Any
    }
    val filtered = if (category == LibraryCategory.All && color == null && custom == null &&
        after == null && watch == LibraryWatchCondition.Any) works else works.mapNotNull { work ->
        val kind = categoryOf(work)
        if (!category.matches(kind) || (custom != null && !custom.category.matches(kind))) return@mapNotNull null
        val files = work.media.filter { media ->
            val id = media.file.id
            val tag = annotations[id]?.label
            val created = media.file.createdAt
            (color == null || color == tag) && (custom?.label == null || custom.label == tag) &&
                (after == null || created != null && !created.isBefore(after) && !created.isAfter(now)) &&
                (watch == LibraryWatchCondition.Any || watchStatus(id) == watch)
        }
        when (files.size) {
            0 -> null
            work.media.size -> work
            else -> work.copy(media = files)
        }
    }
    if (randomSeed != null) return filtered.map { work ->
        val file = work.media.first().file.id
        work to SplittableRandom(randomSeed xor file.hashCode().toLong()).nextLong()
    }.sortedBy { it.second }.map { it.first }
    if (after != null) return filtered.sortedByDescending { work -> work.media.mapNotNull { it.file.createdAt }.maxOrNull() }
    return filtered
}

private fun LibraryCategory.matches(kind: LibraryCategory) = this == LibraryCategory.All || this == kind
