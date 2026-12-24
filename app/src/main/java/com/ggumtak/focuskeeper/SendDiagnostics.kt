package com.ggumtak.focuskeeper

/** Caller serializes access. Reasons are fixed SendIssue strings, never node data. */
internal class SkipLogLimit {
    private val last = mutableMapOf<String, Long>()

    fun allow(reason: String, elapsed: Long): Boolean {
        val previous = last[reason]
        if (previous != null && elapsed - previous < 30_000L) return false
        last[reason] = elapsed
        return true
    }
}

internal object SendDiagnostics {
    private val words = setOf(
        "보내기", "전송", "제출", "마이크", "음성", "중지", "Send", "Submit", "Stop", "Mic", "Voice", "Live", "추가", "더보기",
    )
    private val identifier = Regex("[A-Za-z_][A-Za-z0-9_$]{0,79}")

    private val classPattern = Regex("[A-Za-z_][A-Za-z0-9_.$]{0,119}")

    fun className(value: CharSequence?) = value?.toString()?.takeIf(classPattern::matches) ?: "?"

    // Match the entire description first. Never leak a prefix of a private
    // phrase such as "Send to ...", or a free-form Compose test tag.
    fun description(value: CharSequence?): String {
        if (value.isNullOrBlank()) return "설명 없음"
        val trimmed = value.toString().trim()
        return if (words.any { it.equals(trimmed, ignoreCase = true) }) trimmed.take(12) else "설명 있음"
    }

    // Web pages and Compose may report any string as an ID. Show only names of the app's own resources.
    fun idName(resource: String?, pkg: CharSequence?): String = when {
        resource == null -> "-"
        pkg.isNullOrEmpty() || !resource.startsWith("$pkg:id/") -> "웹·태그"
        else -> resource.substringAfter(":id/").takeIf(identifier::matches) ?: "-"
    }

    fun control(
        className: CharSequence?, resource: String?, pkg: CharSequence?, spoken: CharSequence?,
        box: BoxBounds, enabled: Boolean,
    ): String {
        val type = className?.toString()?.substringAfterLast('.')?.takeIf(identifier::matches) ?: "?"
        val bounds = "[${box.left},${box.top}][${box.right},${box.bottom}]"
        return "$type #${idName(resource, pkg)} ${description(spoken)} $bounds enabled=${if (enabled) 1 else 0}"
    }

    fun nearby(lines: Sequence<String>): String {
        val list = lines.take(12).toList()
        return if (list.isEmpty()) "주변 버튼 없음" else list.joinToString("\n")
    }
}
