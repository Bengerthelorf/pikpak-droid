package com.snaix.pikpak.drive

import com.snaix.pikpak.cloud.CloudFile
import com.snaix.pikpak.cloud.Folder
import kotlinx.coroutines.isActive

internal enum class DriveSearchScope { EntireDrive, CurrentFolder }
internal class DriveSearch(val origin: Folder, var term: String, var scope: DriveSearchScope = DriveSearchScope.EntireDrive,
    var filters: DriveSearchFilters = DriveSearchFilters()) {
    val cursors = mutableListOf<CloudFile>()
    var indexedAt: Long? = null
    var indexedSnapshot: String? = null

    val indexed: Boolean get() = scope == DriveSearchScope.EntireDrive || filters.isActive

    fun resetPagination() {
        cursors.clear()
        indexedAt = null
        indexedSnapshot = null
    }
}

internal data class DriveSearchStatus(
    val count: Int,
    val complete: Boolean,
    val cached: Boolean = false,
    val updating: Boolean = false,
    val failure: String? = null,
    val page: Int = 0,
    val hasNextPage: Boolean = false,
    val sessionOnly: Boolean = false,
)
