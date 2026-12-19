package com.ggumtak.focuskeeper

internal const val GEMINI = "com.google.android.apps.bard"
internal const val GOOGLE_HOST = "com.google.android.googlequicksearchbox"

internal object AppAliases {
    // Some Gemini launchers open a Google-owned window. Both packages share
    // one switch, including ordinary Google Search, regardless of event source.
    private val groups = mapOf(GEMINI to setOf(GEMINI, GOOGLE_HOST))

    fun canonical(pkg: String): String = groups.entries.firstOrNull { pkg in it.value }?.key ?: pkg

    fun normalize(packages: Set<String>): Set<String> = packages.mapTo(mutableSetOf(), ::canonical)

    fun expand(packages: Set<String>): Set<String> = packages.flatMapTo(mutableSetOf()) {
        groups[canonical(it)] ?: setOf(it)
    }

    fun matches(id: String, query: String): Boolean =
        groups[id]?.any { it.contains(query, ignoreCase = true) }
            ?: id.contains(query, ignoreCase = true)
}

internal data class WindowKey(val app: String, val id: Int) {
    fun owns(pkg: String?, windowId: Int) =
        id == windowId && pkg != null && AppAliases.canonical(pkg) == app
}
