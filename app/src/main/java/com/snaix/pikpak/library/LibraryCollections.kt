package com.snaix.pikpak.library

import android.content.Context
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import com.snaix.pikpak.sync.PERSONAL_LIBRARY
import com.snaix.pikpak.sync.PersonalChanges
import com.snaix.pikpak.sync.PersonalSection
import com.snaix.pikpak.sync.sameRecord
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

    private fun rule(row: JSONObject) =
        LibraryRule(row.getString("title"), LibraryCategory.valueOf(row.getString("kind")),
            row.stringOrNull("color")?.let(MediaLabel::valueOf), LibraryWatchCondition.valueOf(row.getString("watch")),
            row.optInt("days").takeIf { it in setOf(7, 30, 90) })

    private fun LibraryRule.json() = JSONObject().put("title", title).put("kind", category.name)
        .put("color", label?.name).put("watch", watch.name).put("days", days)

    fun read(owner: String): LibraryCollections = synchronized(lock) {
        val value = prefs(owner).getString("collections", null) ?: return@synchronized LibraryCollections()
        runCatching {
            val row = JSONObject(value)
            val custom = row.optJSONObject("custom")?.let(::rule)
            val selected = LibraryCollection.valueOf(row.getString("selected"))
            LibraryCollections(selected.takeUnless { it == LibraryCollection.Custom && custom == null } ?: LibraryCollection.All, custom)
        }.getOrDefault(LibraryCollections())
    }

    private fun save(owner: String, selected: LibraryCollection, custom: LibraryRule?) {
        require(selected != LibraryCollection.Custom || custom != null)
        val value = JSONObject().put("selected", selected.name).put("custom", custom?.json())
        check(prefs(owner).edit().putString("collections", value.toString()).commit())
    }

    fun write(owner: String, selected: LibraryCollection, custom: LibraryRule?) = synchronized(lock) {
        val previous = read(owner)
        val next = custom ?: previous.custom
        save(owner, selected, next)
        if (next != previous.custom) PersonalChanges.notify(owner, "media-library/collection")
    }

    fun personalSection(owner: String) = PersonalSection(PERSONAL_LIBRARY, "collection", snapshot = {
        read(owner).custom?.let { mapOf("custom" to it.json()) }.orEmpty()
    }, validate = { key, value ->
        val parsed = rule(value)
        require(key == "custom" && parsed.title.isNotBlank() && sameRecord(parsed.json(), value))
    }, apply = { edits ->
        edits["custom"]?.let { edit ->
            synchronized(lock) {
                val current = read(owner)
                if (sameRecord(current.custom?.json(), edit.before)) {
                    val custom = edit.after?.let(::rule)
                    val selected = current.selected.takeUnless { it == LibraryCollection.Custom && custom == null }
                    save(owner, selected ?: LibraryCollection.All, custom)
                }
            }
        }
    })

    fun forget(owner: String) = synchronized(lock) { context.deleteSharedPreferences(name(owner)) }
    private companion object { val lock = Any() }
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
