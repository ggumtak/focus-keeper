package com.ggumtak.focuskeeper

internal data class KeyDelivery(
    val requested: Boolean = false,
    val capable: Boolean = false,
    val applied: Boolean = false,
    val seen: Boolean = false,
) {
    val needsRestart get() = requested && (!capable || !applied || !seen)
}

/** Only fixed shortcut names and metadata. Update the originating DOWN in place
 * so the matching UP or a different foreground app cannot hide the outcome. */
internal class ShortcutHistory {
    internal data class Entry(
        val id: Long, val time: Long, val pkg: String, val key: String, val outcome: String,
        val search: String? = null,
    )

    private val rows = mutableMapOf<String, ArrayDeque<Entry>>()
    private var sequence = 0L

    @Synchronized
    fun record(
        pkg: String, selected: Boolean, key: ShortcutKey, modifiers: KeyModifiers, down: Boolean,
        repeat: Boolean, reason: String, time: Long = System.currentTimeMillis(),
    ): Long? {
        if (!modifiers.modified || key == ShortcutKey.OTHER) return null
        val group = if (selected) AppAliases.canonical(pkg) else ""
        val history = rows.getOrPut(group) { ArrayDeque() }
        val direction = if (!down) "UP" else if (repeat) "반복" else "DOWN"
        val entry = Entry(++sequence, time, pkg, "${key.label} $direction ${modifiers.summary()}", reason)
        history.addLast(entry)
        val limit = if (selected) 5 else 1
        if (history.size > limit) history.removeFirst()
        return entry.id
    }

    @Synchronized
    fun update(id: Long?, reason: String, search: String? = null) {
        if (id == null) return
        for (history in rows.values) {
            val index = history.indexOfFirst { it.id == id }
            if (index >= 0) {
                val entry = history[index]
                history[index] = entry.copy(outcome = reason, search = search ?: entry.search)
                return
            }
        }
    }

    @Synchronized
    fun retain(selected: Set<String>) { rows.keys.retainAll(selected + "") }

    @Synchronized
    fun snapshot() = rows.values.flatten().sortedByDescending { it.id }
}
