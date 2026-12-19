package com.ggumtak.focuskeeper

internal fun releaseCode(tag: String): Int? {
    val match = Regex("""v(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)""")
        .matchEntire(tag) ?: return null
    val (x, y, z) = match.destructured
    val code = x.toLong() * 10000 + y.toLong() * 100 + z.toLong()
    return code.takeIf { it in 1L..2_100_000_000L }?.toInt()
}
