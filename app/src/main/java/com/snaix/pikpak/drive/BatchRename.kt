package com.snaix.pikpak.drive

import java.text.Normalizer
import java.util.Locale

internal enum class RenameRule { Replace, Regex, Affix, Number }

internal data class RenameOptions(
    val rule: RenameRule,
    val first: String,
    val second: String,
    val protectExtension: Boolean,
) {
    fun names(files: List<BatchItem>): List<String> {
        val pattern = if (rule == RenameRule.Regex) Regex(first) else null
        val number = if (rule == RenameRule.Number) second.toLong().also { require(it >= 0) } else 0L
        if (rule == RenameRule.Replace || rule == RenameRule.Regex) require(first.isNotEmpty())
        return files.mapIndexed { index, file ->
            val name = file.position.name
            val dot = name.lastIndexOf('.')
            val split = if (protectExtension && !file.folder && dot > 0 && dot < name.lastIndex) dot else name.length
            val stem = name.substring(0, split)
            val result = when (rule) {
                RenameRule.Replace -> stem.replace(first, second)
                RenameRule.Regex -> checkNotNull(pattern).replace(stem, second)
                RenameRule.Affix -> first + stem + second
                RenameRule.Number -> first + Math.addExact(number, index.toLong()).toString()
            }
            result + name.substring(split)
        }
    }
}

internal fun renameKey(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFC).lowercase(Locale.ROOT)

internal fun validDriveName(name: String): Boolean =
    name.isNotBlank() && name == name.trim() && !name.endsWith('.') &&
        name.none { it in "\\/:*?\"<>|" || it.isISOControl() } && name.encodeToByteArray().size <= 255

internal enum class RenameProblem { Invalid, Occupied, Duplicate, Changed }

internal data class RenameRow(
    val source: BatchItem,
    val name: String,
    val problem: RenameProblem? = null,
) {
    val changed get() = source.position.name != name
}

internal fun checkRename(
    sources: List<BatchItem>,
    names: List<String>,
    listings: Map<String, List<BatchItem>>,
): List<RenameRow> {
    require(sources.size == names.size && sources.map(BatchItem::id).distinct().size == sources.size)
    val destinationCounts = sources.zip(names).groupingBy { (file, target) -> file.position.parent to renameKey(target) }.eachCount()
    val occupants = listings.mapValues { (_, items) -> items.groupBy { renameKey(it.position.name) } }
    fun occupied(row: RenameRow, movable: Map<String, RenameRow>): Boolean =
        occupants[row.source.position.parent]?.get(renameKey(row.name)).orEmpty().any { file ->
            file.id != row.source.id && movable[file.id]?.let { renameKey(it.name) != renameKey(it.source.position.name) } != true
        }
    var rows = sources.zip(names).map { (source, name) ->
        val problem = when {
            listings[source.position.parent].orEmpty().none { source.matches(it) } -> RenameProblem.Changed
            !validDriveName(name) -> RenameProblem.Invalid
            source.position.name == name -> null
            destinationCounts.getValue(source.position.parent to renameKey(name)) > 1 -> RenameProblem.Duplicate
            else -> null
        }
        RenameRow(source, name, problem)
    }
    // If a name cannot be vacated, its dependent rows must also remain blocked.
    do {
        val movable = rows.filter { it.changed && it.problem == null }.associateBy { it.source.id }
        val resolved = rows.map { row ->
            if (row.source.id in movable && occupied(row, movable)) row.copy(problem = RenameProblem.Occupied) else row
        }
        if (resolved == rows) return rows
        rows = resolved
    } while (true)
}

internal fun renameSteps(
    rows: List<RenameRow>,
    listings: Map<String, List<BatchItem>>,
    temporaryPrefix: String,
): List<BatchStep> {
    val changed = rows.filter { it.changed && it.problem == null }
    val parked = mutableListOf<BatchStep>()
    val final = mutableListOf<BatchStep>()
    for ((parent, group) in changed.groupBy { it.source.position.parent }) {
        val occupied = listings[parent].orEmpty().mapTo(mutableSetOf()) { renameKey(it.position.name) }
        val needsParking = group.any { renameKey(it.name) in occupied }
        occupied += group.map { renameKey(it.name) }
        for ((index, row) in group.withIndex()) {
            val source = row.source
            val before = if (needsParking) {
                var number = index
                var temp: String
                do {
                    temp = temporaryPrefix + "-" + number++
                } while (!occupied.add(renameKey(temp)))
                val intermediate = source.position.copy(name = temp)
                parked += BatchStep(BatchKind.Rename, source, intermediate, temporary = true)
                source.copy(position = intermediate, revision = BatchRevision())
            } else source
            final += BatchStep(BatchKind.Rename, before, source.position.copy(name = row.name))
        }
    }
    return parked + final
}
