package com.snaix.pikpak.drive.preview

import android.os.Bundle

/** The system saves only indexes into an identical document, never names or file handles. */
internal class MemberSelection(saved: Bundle? = null) {
    data class Level(val index: Int, var first: Int = 0, var top: Int = 0)

    private var document = saved?.getByteArray("document")
    val checked = saved?.getIntArray("checked")?.toMutableSet() ?: linkedSetOf<Int>()
    val levels = mutableListOf<Level>().apply {
        saved?.getIntArray("levels")?.asList()?.chunked(3)?.forEach {
            if (it.size == 3) add(Level(it[0], it[1], it[2]))
        }
        if (isEmpty()) add(Level(-1))
    }

    fun bind(identity: ByteArray, count: Int) {
        if (!identity.contentEquals(document)) {
            checked.clear()
            levels.clear()
            levels.add(Level(-1))
            document = identity
        }
        checked.removeAll { it !in 0 until count }
    }

    fun save() = Bundle().apply {
        putByteArray("document", document)
        putIntArray("checked", checked.toIntArray())
        putIntArray("levels", levels.flatMap { listOf(it.index, it.first, it.top) }.toIntArray())
    }
}
