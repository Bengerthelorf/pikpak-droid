package com.snaix.pikpak.workspace

import kotlin.properties.Delegates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

internal class ViewState {
    private val revision = MutableStateFlow(0L)

    fun <T> property(initial: T) = Delegates.observable(initial) { _, previous, next ->
        if (previous != next) revision.update { it + 1L }
    }

    fun <T> observe(read: () -> T) = revision.map { read() }.distinctUntilChanged()
}
