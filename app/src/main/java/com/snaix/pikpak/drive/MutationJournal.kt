package com.snaix.pikpak.drive

import android.content.Context
import android.util.AtomicFile
import com.snaix.pikpak.cloud.CloudError
import com.snaix.pikpak.cloud.objects
import com.snaix.pikpak.cloud.stringOrNull
import com.snaix.pikpak.drive.preview.digestKey
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal enum class BatchKind { Rename, Move, Trash, Restore }
internal enum class StepState { Ready, Sent, Retryable, Confirmed, Blocked }
internal enum class BatchProblem { Changed, Occupied, ParentUnavailable, Unverified, Pending, Rejected, RetainedChanged, ContentChanged }

internal data class BatchPosition(val parent: String, val name: String, val inTrash: Boolean = false) {
    fun json() = JSONObject().put("parent", parent).put("name", name).put("trash", inTrash)
    companion object {
        fun from(row: JSONObject) = BatchPosition(row.getString("parent"), row.getString("name"), row.getBoolean("trash"))
    }
}

internal data class BatchRevision(val size: String? = null, val modified: String? = null) {
    fun matches(actual: BatchRevision): Boolean = (size == null || size == actual.size) && (modified == null || modified == actual.modified)
    fun json() = JSONObject().put("size", size).put("modified", modified)
    companion object {
        fun from(row: JSONObject) = BatchRevision(row.stringOrNull("size"), row.stringOrNull("modified"))
    }
}

internal data class BatchItem(
    val id: String,
    val folder: Boolean,
    val position: BatchPosition,
    val revision: BatchRevision = BatchRevision(),
    val gcid: String? = null,
    val reviewedPath: String? = null,
) {
    fun matches(actual: BatchItem) =
        id == actual.id && folder == actual.folder && position == actual.position && revision.matches(actual.revision)

    fun json() = JSONObject().put("id", id).put("folder", folder).put("position", position.json()).put("revision", revision.json())
        .put("gcid", gcid).put("reviewed_path", reviewedPath)
    companion object {
        fun from(row: JSONObject) = BatchItem(row.getString("id"), row.getBoolean("folder"),
            BatchPosition.from(row.getJSONObject("position")), BatchRevision.from(row.getJSONObject("revision")),
            row.stringOrNull("gcid"), row.stringOrNull("reviewed_path"))
    }
}

internal data class BatchStep(
    val kind: BatchKind,
    val before: BatchItem,
    val after: BatchPosition,
    val temporary: Boolean = false,
    val state: StepState = StepState.Ready,
    val problem: BatchProblem? = null,
    val applied: BatchItem? = null,
) {
    fun json() = JSONObject().put("kind", kind.name).put("before", before.json()).put("after", after.json())
        .put("temporary", temporary).put("state", state.name).put("problem", problem?.name).put("applied", applied?.json())
    companion object {
        fun from(row: JSONObject) = BatchStep(BatchKind.valueOf(row.getString("kind")), BatchItem.from(row.getJSONObject("before")),
            BatchPosition.from(row.getJSONObject("after")), row.getBoolean("temporary"), StepState.valueOf(row.getString("state")),
            row.stringOrNull("problem")?.let(BatchProblem::valueOf), row.optJSONObject("applied")?.let(BatchItem::from))
    }
}

internal data class BatchRecord(
    val kind: BatchKind,
    val steps: List<BatchStep>,
    val retained: List<BatchItem> = emptyList(),
    val undoOf: String? = null,
    val skipped: List<BatchStep> = emptyList(),
    val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = System.currentTimeMillis(),
) {
    val completed: Boolean get() = steps.all { it.state == StepState.Confirmed }
    val hasInFlight: Boolean get() = steps.any { it.state == StepState.Sent }
    val changedItems: List<BatchItem> get() = steps.mapNotNull(BatchStep::applied).associateBy(BatchItem::id).values.toList()
    val remainingItems: Int get() = (steps.filter { it.state != StepState.Confirmed } + skipped).map { it.before.id }.distinct().size

    fun json() = JSONObject().put("id", id).put("kind", kind.name).put("created", createdAt).put("undo", undoOf)
        .put("steps", JSONArray(steps.map(BatchStep::json))).put("retained", JSONArray(retained.map(BatchItem::json)))
        .put("skipped", JSONArray(skipped.map(BatchStep::json)))

    companion object {
        fun from(row: JSONObject) = BatchRecord(BatchKind.valueOf(row.getString("kind")),
            row.getJSONArray("steps").objects().map(BatchStep::from),
            row.getJSONArray("retained").objects().map(BatchItem::from),
            row.stringOrNull("undo"), row.getJSONArray("skipped").objects().map(BatchStep::from),
            row.getString("id"), row.getLong("created"))
    }
}

internal class MutationJournal(private val directory: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "drive-mutation-journal-v1"))

    private fun ownerDirectory(owner: String) = File(directory, digestKey(owner))
    private fun file(owner: String, id: String) = AtomicFile(File(ownerDirectory(owner), UUID.fromString(id).toString() + ".json"))

    fun load(owner: String, id: String): BatchRecord? = synchronized(lock) {
        val snapshot = try {
            JSONObject(file(owner, id).readFully().decodeToString())
        } catch (_: FileNotFoundException) {
            return@synchronized null
        }
        check(snapshot.getString("owner") == owner)
        BatchRecord.from(snapshot.getJSONObject("record")).also { check(it.id == id) }
    }

    fun history(owner: String): List<BatchRecord> = synchronized(lock) {
        ownerDirectory(owner).list().orEmpty().mapNotNull { name ->
            val stem = name.removeSuffix(".bak").removeSuffix(".new").removeSuffix(".json")
            runCatching { UUID.fromString(stem).toString() }.getOrNull()
        }.distinct().mapNotNull { load(owner, it) }.sortedByDescending(BatchRecord::createdAt)
    }

    fun save(owner: String, record: BatchRecord) = synchronized(lock) {
        val stored = file(owner, record.id)
        val bytes = JSONObject().put("owner", owner).put("record", record.json()).toString().encodeToByteArray()
        val out = stored.startWrite()
        try {
            out.write(bytes)
            out.fd.sync()
            stored.finishWrite(out)
        } catch (failure: Exception) {
            stored.failWrite(out)
            throw failure
        }
        check(load(owner, record.id) == record)
    }

    fun clear(owner: String) = synchronized(lock) { ownerDirectory(owner).deleteRecursively() }

    private companion object { val lock = Any() }
}

internal interface BatchRemote {
    suspend fun inspect(step: BatchStep): BatchItem?
    suspend fun validate(step: BatchStep, retained: List<BatchItem>): BatchProblem?
    suspend fun submit(step: BatchStep)
}

internal class DriveMutationRunner(
    private val remote: BatchRemote,
    private val save: (BatchRecord) -> Unit,
) {
    suspend fun run(record: BatchRecord, reconcileOnly: Boolean = false, stop: () -> Boolean = { false }): BatchRecord {
        var current = record
        val applied = mutableMapOf<String, BatchItem>()
        fun update(index: Int, step: BatchStep) {
            current = current.copy(steps = current.steps.toMutableList().apply { this[index] = step })
            save(current)
        }
        for (index in current.steps.indices) {
            currentCoroutineContext().ensureActive()
            if (stop()) break
            val step = current.steps[index]
            if (step.state == StepState.Confirmed) {
                applied[step.before.id] = checkNotNull(step.applied)
                continue
            }
            if (reconcileOnly && step.state != StepState.Sent) break
            val observed = inspect(step)
            if (step.state == StepState.Sent) {
                if (observed != null && isApplied(step, observed)) {
                    applied[step.before.id] = observed
                    update(index, step.copy(state = StepState.Confirmed, problem = null, applied = observed))
                    continue
                }
                // A pre-state cannot disprove a late remote commit.
                update(index, step.copy(problem = BatchProblem.Pending))
                break
            }
            val expected = applied[step.before.id] ?: step.before
            if (observed == null || !expected.matches(observed)) {
                update(index, step.copy(state = StepState.Blocked,
                    problem = if (observed == null) BatchProblem.Unverified else BatchProblem.Changed))
                break
            }
            val problem = try {
                remote.validate(step, current.retained)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                BatchProblem.Unverified
            }
            if (problem != null) {
                update(index, step.copy(state = StepState.Blocked, problem = problem))
                break
            }
            val latest = inspect(step)
            if (latest == null || !expected.matches(latest)) {
                update(index, step.copy(state = StepState.Blocked,
                    problem = if (latest == null) BatchProblem.Unverified else BatchProblem.Changed))
                break
            }
            if (stop()) break
            val sent = step.copy(state = StepState.Sent, problem = null)
            update(index, sent)
            val rejection = try {
                remote.submit(step)
                false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                error is CloudError && error.code in definiteRejections
            }
            val now = inspect(step)
            when {
                !rejection && now != null && isApplied(step, now) -> {
                    applied[step.before.id] = now
                    update(index, sent.copy(state = StepState.Confirmed, applied = now))
                }
                rejection && now != null && expected.matches(now) -> {
                    update(index, sent.copy(state = StepState.Retryable, problem = BatchProblem.Rejected))
                    break
                }
                else -> {
                    update(index, sent.copy(problem = BatchProblem.Pending))
                    break
                }
            }
        }
        return current
    }

    private suspend fun inspect(step: BatchStep): BatchItem? = try {
        remote.inspect(step)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    private fun isApplied(step: BatchStep, actual: BatchItem) =
        step.before.id == actual.id && step.before.folder == actual.folder && actual.position == step.after &&
            (step.before.revision.size == null || actual.revision.size == null || step.before.revision.size == actual.revision.size)

    private companion object {
        val definiteRejections = setOf("quota", "restricted", "auth")
    }
}
