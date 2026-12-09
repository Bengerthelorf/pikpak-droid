package com.snaix.pikpak

import androidx.appcompat.app.AppCompatActivity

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
