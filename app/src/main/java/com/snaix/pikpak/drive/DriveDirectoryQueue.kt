package com.snaix.pikpak.drive

/** Schedules each directory once, in discovery order, for a single drive scan. */
internal class DriveDirectoryQueue(first: String = "") {
    private val pending = ArrayDeque<String>().apply { addLast(first) }
    private val discovered = hashSetOf(first)

    fun enqueue(id: String) {
        if (discovered.add(id)) pending.addLast(id)
    }

    fun takeNext(): String? = pending.removeFirstOrNull()
}
