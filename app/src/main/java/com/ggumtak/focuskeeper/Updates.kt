package com.ggumtak.focuskeeper

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal data class UpdateResult(val message: String, val download: String? = null)

private const val REPO = "ggumtak/focus-keeper"
private const val APK = "focus-keeper.apk"
private val invalidRelease = UpdateResult("릴리스 정보를 확인할 수 없어요. 잠시 후 다시 시도해 주세요.")

internal fun checkUpdate(): UpdateResult {
    return try {
        val url = URL("https://api.github.com/repos/$REPO/releases/latest")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "Focus-Keeper")
            when (connection.responseCode) {
                200 -> parseRelease(JSONObject(connection.inputStream.bufferedReader().use { it.readText() }))
                403, 429 -> UpdateResult("GitHub 요청 한도에 도달했어요. 나중에 다시 시도해 주세요.")
                404 -> UpdateResult("공개된 릴리스가 없어요.")
                else -> invalidRelease
            }
        } finally {
            connection.disconnect()
        }
    } catch (_: IOException) {
        UpdateResult("GitHub에 연결할 수 없어요. 인터넷 연결을 확인해 주세요.")
    } catch (_: JSONException) {
        invalidRelease
    }
}

private fun parseRelease(release: JSONObject): UpdateResult {
    val tag = release.getString("tag_name")
    val code = releaseCode(tag) ?: return invalidRelease
    if (code <= BuildConfig.VERSION_CODE) return UpdateResult("최신 버전을 사용하고 있어요.")
    val expected = "https://github.com/$REPO/releases/download/$tag/$APK"
    val assets = release.getJSONArray("assets")
    for (index in 0 until assets.length()) {
        val asset = assets.getJSONObject(index)
        if (asset.optString("name") == APK && asset.optString("browser_download_url") == expected) {
            return UpdateResult("새 버전이 나왔어요 ($tag).", expected)
        }
    }
    return UpdateResult("$tag 설치 파일이 아직 없어요.")
}
