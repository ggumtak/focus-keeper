package com.ggumtak.focuskeeper

import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.coroutineContext

private const val LATEST = "https://api.github.com/repos/ggumtak/focus-keeper/releases/latest"
private const val SUM_LIMIT = 1024L

/** The metadata endpoint is fixed. Only asset requests may redirect and every hop is checked. */
private suspend fun <T> request(
    address: String,
    metadata: Boolean = false,
    read: suspend (InputStream) -> T,
): T {
    var uri = URI(address)
    repeat(6) {
        coroutineContext.ensureActive()
        if (!metadata && !trustedAsset(uri)) throw UpdateFailure(UpdateProblem.LINK)
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 12_000
            connection.setRequestProperty("User-Agent", "Focus-Keeper")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (metadata) connection.setRequestProperty("Accept", "application/vnd.github+json")
            when (connection.responseCode) {
                200 -> return connection.inputStream.use { read(it) }
                301, 302, 303, 307, 308 -> {
                    if (metadata) throw UpdateFailure(UpdateProblem.LINK)
                    val location = connection.getHeaderField("Location") ?: throw UpdateFailure(UpdateProblem.LINK)
                    uri = try {
                        uri.resolve(location)
                    } catch (_: IllegalArgumentException) {
                        throw UpdateFailure(UpdateProblem.LINK)
                    }
                }
                403, 429 -> throw UpdateFailure(UpdateProblem.LIMIT)
                else -> throw UpdateFailure(UpdateProblem.RELEASE)
            }
        } finally {
            connection.disconnect()
        }
    }
    throw UpdateFailure(UpdateProblem.LINK)
}

private suspend fun copyLimited(
    input: InputStream,
    output: OutputStream,
    limit: Long,
    overflow: UpdateProblem = UpdateProblem.INVALID,
    onBytes: suspend (Long) -> Unit = {},
): Long {
    val buffer = ByteArray(64 * 1024)
    var count = 0L
    while (true) {
        coroutineContext.ensureActive()
        val size = input.read(buffer)
        if (size < 0) return count
        count += size
        if (count > limit) throw UpdateFailure(overflow)
        output.write(buffer, 0, size)
        onBytes(count)
    }
}

internal suspend fun checkUpdate(): Release? {
    val json = request(LATEST, metadata = true) { input ->
        val bytes = ByteArrayOutputStream()
        copyLimited(input, bytes, 1024L * 1024, UpdateProblem.RELEASE)
        JSONObject(bytes.toString("UTF-8"))
    }
    val tag = json.getString("tag_name")
    if (!isNewer(tag, BuildConfig.VERSION_CODE)) return null
    val assets = json.getJSONArray("assets")
    val release = Release(tag, if (json.isNull("body")) "" else shortNotes(json.optString("body")), 0)
    fun sizeOf(name: String): Long {
        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            if (asset.optString("name") == name && asset.optString("browser_download_url") == release.url(name))
                return asset.optLong("size", -1L)
        }
        return -1L
    }
    val bytes = sizeOf(APK_NAME)
    if (bytes !in 1..MAX_APK_BYTES || sizeOf(SUM_NAME) !in 1..SUM_LIMIT)
        throw UpdateFailure(UpdateProblem.RELEASE)
    return release.copy(bytes = bytes)
}

internal class UpdateFiles(private val dir: File) {
    val apk = File(dir, APK_NAME)
    private val sum = File(dir, SUM_NAME)
    private val partial = File(dir, "download.part")

    fun clean() {
        partial.delete()
        sum.delete()
        apk.delete()
    }

    fun checksum(): String? = if (sum.length() in 1..SUM_LIMIT) parseChecksum(sum.readText()) else null

    fun holds(release: Release) = apk.length() == release.bytes && checksum() != null

    suspend fun download(release: Release, progress: suspend (Int) -> Unit) {
        clean()
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
        if (dir.usableSpace < release.bytes + SUM_LIMIT) throw UpdateFailure(UpdateProblem.SPACE)
        var complete = false
        try {
            request(release.url(SUM_NAME)) { input ->
                partial.outputStream().use { copyLimited(input, it, SUM_LIMIT, UpdateProblem.CHECKSUM) }
            }
            if (!partial.renameTo(sum)) throw IOException()
            if (checksum() == null) throw UpdateFailure(UpdateProblem.CHECKSUM)
            var last = 0
            val count = request(release.url(APK_NAME)) { input ->
                partial.outputStream().use { output ->
                    copyLimited(input, output, release.bytes) { bytes ->
                        val percent = (bytes * 100 / release.bytes).toInt()
                        if (percent > last) {
                            last = percent
                            progress(percent)
                        }
                    }
                }
            }
            if (count != release.bytes) throw UpdateFailure(UpdateProblem.INTERRUPTED)
            coroutineContext.ensureActive()
            if (!partial.renameTo(apk)) throw IOException()
            complete = true
        } finally {
            if (!complete) clean()
        }
    }
}
