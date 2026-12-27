package com.tarkovdrops.auto.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val tagName: String,
    val title: String,
    val notes: String,
    val releaseUrl: String,
    val apkDownloadUrl: String?
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String, val latestTag: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object UpdateChecker {
    const val GITHUB_REPO_URL = "https://github.com/gyges573-hash/tarkov-drops-android"
    const val GITHUB_RELEASES_URL = "$GITHUB_REPO_URL/releases/latest"
    private const val LATEST_API_URL =
        "https://api.github.com/repos/gyges573-hash/tarkov-drops-android/releases/latest"

    suspend fun checkLatestRelease(currentVersion: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(LATEST_API_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 6_000
                    readTimeout = 6_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "TarkovDropsAuto/$currentVersion")
                }

                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    return@withContext UpdateCheckResult.Error("GitHub 응답 오류 (HTTP $code)")
                }

                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name", "").trim()
                if (tag.isEmpty()) {
                    return@withContext UpdateCheckResult.Error("릴리스 버전 정보를 찾을 수 없습니다.")
                }

                val htmlUrl = json.optString("html_url", GITHUB_RELEASES_URL).ifBlank { GITHUB_RELEASES_URL }
                val title = json.optString("name", tag).ifBlank { tag }
                val notes = json.optString("body", "").trim()

                var apkUrl: String? = null
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name", "").lowercase()
                        if (name.endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                            if (apkUrl != null) break
                        }
                    }
                }

                if (isNewerVersion(tag, currentVersion)) {
                    UpdateCheckResult.UpdateAvailable(
                        ReleaseInfo(
                            tagName = tag,
                            title = title,
                            notes = notes,
                            releaseUrl = htmlUrl,
                            apkDownloadUrl = apkUrl
                        )
                    )
                } else {
                    UpdateCheckResult.UpToDate(currentVersion, tag)
                }
            } catch (e: Exception) {
                UpdateCheckResult.Error("업데이트 확인 실패: ${e.message ?: "네트워크 오류"}")
            } finally {
                conn?.disconnect()
            }
        }

    internal fun isNewerVersion(latestTag: String, currentVersion: String): Boolean {
        val latest = parseSemver(latestTag)
        val current = parseSemver(currentVersion)
        if (latest.isEmpty() || current.isEmpty()) return false
        val len = maxOf(latest.size, current.size)
        for (i in 0 until len) {
            val l = latest.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (l != c) return l > c
        }
        return false
    }

    private fun parseSemver(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        val parts = cleaned.split(".")
        val nums = mutableListOf<Int>()
        for (p in parts) {
            val v = p.toIntOrNull() ?: return emptyList()
            nums.add(v)
        }
        return nums
    }
}
