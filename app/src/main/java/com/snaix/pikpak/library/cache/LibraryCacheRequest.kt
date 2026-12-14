package com.snaix.pikpak.library.cache

import com.snaix.pikpak.account.AccountSession

internal data class LibraryCacheRequest(val id: String, val stamp: AccountSession, val sourceId: String?) {
    var retryUnmatched = false
    var discardOnStop = false
    @Volatile var checkpoint: LibraryCheckpoint.Run? = null
}
