package com.snaix.pikpak.transfer

import androidx.documentfile.provider.DocumentFile
import com.snaix.pikpak.DroidApplication
import com.snaix.pikpak.account.AccountSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/** A confirmed local export belongs to the task. Its dialog can come and go. */
internal class ZipExtraction(val owner: AccountSession) {
    sealed interface Status {
        data class Writing(val percent: Int) : Status
        data object Complete : Status
        data object Stopped : Status
        data object Failed : Status
        data object Partial : Status
    }

    val status = MutableStateFlow<Status>(Status.Writing(0))
    @Volatile private var stopped = false

    fun cancel() { stopped = true }

    suspend fun run(app: DroidApplication, zip: LocalZip, selection: TransferPickerState.Zip, target: DocumentFile) {
        val epoch = app.appPrivacy.accessEpoch
        try {
            withContext(Dispatchers.IO) {
                zip.extract(selection.paths, target, selection.name, app.contentResolver, {
                    ensureActive()
                    if (stopped || owner != app.accounts.current.value || app.appPrivacy.state.value.locked ||
                        epoch != app.appPrivacy.accessEpoch) throw CancellationException()
                }) { percent -> status.value = Status.Writing(percent) }
            }
            status.value = Status.Complete
        } catch (cancel: CancellationException) {
            status.value = Status.Stopped
            throw cancel
        } catch (error: Exception) {
            status.value = if ((error as? ZipOutputError)?.partialOutput == true) Status.Partial else Status.Failed
        } finally {
            zip.close()
        }
    }
}
