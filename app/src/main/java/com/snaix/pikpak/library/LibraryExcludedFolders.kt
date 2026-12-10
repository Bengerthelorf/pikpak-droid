package com.snaix.pikpak.library

import androidx.appcompat.app.AppCompatActivity
import com.snaix.pikpak.R
import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import com.snaix.pikpak.drive.CloudActions
import com.snaix.pikpak.drive.CloudFolderPicker
import com.snaix.pikpak.drive.CloudFolderSelection

internal fun showLibraryExcludedFolders(
    activity: AppCompatActivity,
    actions: CloudActions,
    source: Folder,
    excluded: Set<String>,
    readFolder: suspend (String) -> List<CloudFile>,
    isCurrent: () -> Boolean,
    onSave: (Set<String>) -> Unit,
) {
    if (!isCurrent()) return
    val selection = CloudFolderSelection.Exclusions(source, excluded) { ids ->
        if (isCurrent()) onSave(ids)
    }
    actions.show(CloudFolderPicker(
        activity, activity.getString(R.string.library_excluded_folders), selection, readFolder,
        isCurrentAccount = isCurrent,
    ).dialog)
}
