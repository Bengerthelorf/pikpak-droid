package com.snaix.pikpak.drive

import com.snaix.pikpak.cloud.*
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal data class BatchAccess(val owner: String, val generation: Int)

internal data class BatchRenamePreview(
    val access: BatchAccess,
    val rows: List<RenameRow>,
    val record: BatchRecord?,
)

internal class DriveMutationRemote(
    private val read: suspend (String, Pair<String, Any?>?) -> Any?,
    private val write: suspend (String, Array<out Pair<String, Any?>>) -> Unit,
    private val route: suspend (String, Set<String>) -> FolderRoute,
) : BatchRemote {
    suspend fun sources(files: List<CloudFile>, parentHint: String?): List<BatchItem> {
        val listings = mutableMapOf<String, Map<String, BatchItem>>()
        return files.distinctBy(CloudFile::id).map { file ->
            val info = read("info", "id" to file.id) as? JSONObject ?: throw BatchCheck(BatchProblem.Unverified)
            if (info.stringOrNull("id")?.let { it != file.id } == true) throw BatchCheck(BatchProblem.Changed)
            val expectedParent = file.parentId ?: parentHint
            val parent = if (info.isNull("parent_id")) expectedParent.orEmpty() else info.getString("parent_id")
            if (parent == "*") throw BatchCheck(BatchProblem.Unverified)
            if (expectedParent != null && parent != expectedParent) throw BatchCheck(BatchProblem.Changed)
            val listing = listings.getOrPut(parent) { directory(parent).associateBy(BatchItem::id) }
            val actual = listing[file.id] ?: throw BatchCheck(BatchProblem.Changed)
            if (!file.asBatchItem(parent).matches(actual)) throw BatchCheck(BatchProblem.Changed)
            actual
        }
    }

    suspend fun directory(parent: String): List<BatchItem> {
        require(parent != "*")
        return list("files", "parent" to parent).map { it.asBatchItem(parent) }
    }

    override suspend fun inspect(step: BatchStep): BatchItem? {
        val positions = listOf(step.before.position, step.after)
        val matches = mutableListOf<BatchItem>()
        for (parent in positions.filterNot(BatchPosition::inTrash).map(BatchPosition::parent).distinct()) {
            directory(parent).filterTo(matches) { it.id == step.before.id }
        }
        if (positions.any(BatchPosition::inTrash)) {
            val original = positions.first(BatchPosition::inTrash).parent
            list("trash", null).filter { it.id == step.before.id }.mapTo(matches) { row ->
                row.asBatchItem(row.parentId ?: original, inTrash = true)
            }
        }
        return matches.singleOrNull()
    }

    override suspend fun validate(step: BatchStep, retained: List<BatchItem>): BatchProblem? {
        val parent = step.after.parent
        val excluded = if (step.before.folder) setOf(step.before.id) else emptySet()
        try {
            route(parent, excluded)
            if (step.kind == BatchKind.Move && step.before.position.parent != parent) {
                route(step.before.position.parent, excluded)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return BatchProblem.ParentUnavailable
        }
        if (!step.after.inTrash && directory(parent).any { row ->
                row.id != step.before.id && renameKey(row.position.name) == renameKey(step.after.name)
            }) return BatchProblem.Occupied
        for ((parentId, keepers) in retained.groupBy { it.position.parent }) {
            val actual = directory(parentId).associateBy(BatchItem::id)
            if (keepers.any { keeper -> actual[keeper.id]?.let(keeper::matches) != true }) return BatchProblem.RetainedChanged
        }
        if (step.kind == BatchKind.Trash && retained.isNotEmpty()) {
            if (!verifyContent(step.before)) return BatchProblem.ContentChanged
            for (keeper in retained) {
                if (!verifyContent(keeper)) return BatchProblem.RetainedChanged
            }
        }
        return null
    }

    private suspend fun verifyContent(expected: BatchItem): Boolean {
        val gcid = expected.gcid ?: return false
        val parent = route(expected.position.parent, emptySet())
        val path = (parent.folders.map(Folder::name) + expected.position.name).joinToString("/", prefix = "/")
        if (path != expected.reviewedPath) return false
        val info = read("info", "id" to expected.id) as? JSONObject ?: return false
        return info.stringOrNull("id") == expected.id && info.stringOrNull("parent_id").orEmpty() == expected.position.parent &&
            info.stringOrNull("kind")?.endsWith("file", ignoreCase = true) == true &&
            info.stringOrNull("phase")?.let { it == "PHASE_TYPE_COMPLETE" } != false &&
            info.getString("name") == expected.position.name &&
            info.stringOrNull("size")?.toULongOrNull()?.toString() == expected.revision.size &&
            info.stringOrNull("modified_time")?.cloudInstant()?.toString() == expected.revision.modified &&
            info.stringOrNull("hash")?.let(::normalizeDuplicateGcid) == gcid
    }

    override suspend fun submit(step: BatchStep) {
        val ids = "ids" to listOf(step.before.id)
        when (step.kind) {
            BatchKind.Rename -> write("rename", arrayOf("id" to step.before.id, "name" to step.after.name))
            BatchKind.Move -> write("move", arrayOf(ids, "parent" to step.after.parent))
            BatchKind.Trash -> write("remove", arrayOf(ids))
            BatchKind.Restore -> write("restore", arrayOf(ids))
        }
    }

    suspend fun previewRename(access: BatchAccess, sources: List<BatchItem>, names: List<String>): BatchRenamePreview {
        val listings = sources.map { it.position.parent }.distinct().associateWith { directory(it) }
        val rows = checkRename(sources, names, listings)
        val steps = if (rows.any { it.problem != null }) emptyList() else renameSteps(rows, listings, temporaryPrefix())
        val record = steps.takeIf(List<BatchStep>::isNotEmpty)?.let { BatchRecord(BatchKind.Rename, it) }
        return BatchRenamePreview(access, rows, record)
    }

    suspend fun reverse(original: BatchRecord): BatchRecord {
        require(original.undoOf == null && !original.hasInFlight)
        val kind = when (original.kind) {
            BatchKind.Rename -> BatchKind.Rename
            BatchKind.Move -> BatchKind.Move
            BatchKind.Trash -> BatchKind.Restore
            BatchKind.Restore -> error("A restore record cannot be undone")
        }
        val renamed = mutableListOf<BatchStep>()
        val next = mutableListOf<BatchStep>()
        val skipped = mutableListOf<BatchStep>()
        val claimed = mutableSetOf<Pair<String, String>>()
        val past = original.steps.groupBy { it.before.id }
        for ((id, steps) in past) {
            val last = steps.asReversed().firstNotNullOfOrNull(BatchStep::applied) ?: continue
            val target = steps.first().before.position
            if (target == last.position) continue
            val candidate = BatchStep(kind, last, target)
            check(id == last.id)
            // Check the original route before reading both locations.
            val problem = undoCheck(BatchProblem.ParentUnavailable) {
                route(target.parent, if (last.folder) setOf(id) else emptySet())
                null
            } ?: undoCheck(BatchProblem.Unverified) {
                val current = inspect(candidate)
                when {
                    current == null -> BatchProblem.Unverified
                    !last.matches(current) -> BatchProblem.Changed
                    kind == BatchKind.Rename -> null
                    else -> validate(candidate, emptyList())
                }
            }
            when {
                problem != null -> skipped += candidate.blocked(problem)
                kind == BatchKind.Rename -> renamed += candidate
                !claimed.add(target.parent to renameKey(target.name)) -> skipped += candidate.blocked(BatchProblem.Occupied)
                else -> next += candidate
            }
        }
        if (renamed.isNotEmpty()) {
            for ((parent, candidates) in renamed.groupBy { it.before.position.parent }) {
                val listing = try {
                    mapOf(parent to directory(parent))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    skipped += candidates.map { it.blocked(BatchProblem.Unverified) }
                    continue
                }
                val rows = checkRename(candidates.map(BatchStep::before), candidates.map { it.after.name }, listing)
                for ((step, row) in candidates.zip(rows)) {
                    val problem = row.problem ?: continue
                    skipped += step.blocked(if (problem == RenameProblem.Changed) BatchProblem.Changed else BatchProblem.Occupied)
                }
                next += renameSteps(rows, listing, temporaryPrefix())
            }
        }
        return BatchRecord(kind, next, undoOf = original.id, skipped = skipped)
    }

    private suspend fun list(operation: String, arg: Pair<String, Any?>?): List<CloudFile> {
        val raw = read(operation, arg) as? JSONArray ?: throw BatchCheck(BatchProblem.Unverified)
        return (0 until raw.length()).map { CloudFile.from(raw.getJSONObject(it)) }
    }

    private inline fun undoCheck(fallback: BatchProblem, check: () -> BatchProblem?): BatchProblem? = try {
        check()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: CloudError) {
        if (error.code in listOf("connect", "network", "timeout", "unavailable", "auth")) throw error
        fallback
    } catch (_: Exception) {
        fallback
    }

    private fun temporaryPrefix() = "PikPakDroid-" + UUID.randomUUID().toString().take(12)
}

internal fun CloudFile.asBatchItem(parent: String, inTrash: Boolean = false) = BatchItem(
    id, folder, BatchPosition(parent, name, inTrash),
    BatchRevision(fileSize?.toString(), modifiedAt?.toString() ?: modified.takeIf(String::isNotBlank)),
)

internal class BatchCheck(val problem: BatchProblem) : Exception()

private fun BatchStep.blocked(reason: BatchProblem) = copy(state = StepState.Blocked, problem = reason)
