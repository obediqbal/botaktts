package dev.botak.core.update

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Reads the latest published release from the GitHub Releases API.
 *
 * Uses `/releases/latest`, which returns the most recent published, non-draft, non-prerelease
 * release — exactly the stable build the updater wants. Unauthenticated (GitHub allows 60
 * requests/hour/IP, far above a manual button).
 *
 * @param client The okhttp client to issue requests with.
 * @param baseUrl API base URL; overridable so tests can target a mock server.
 * @param owner Repository owner.
 * @param repo Repository name.
 */
class GitHubReleaseClient(
    private val client: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = "https://api.github.com",
    private val owner: String = "obediqbal",
    private val repo: String = "botaktts",
) {
    private val mapper = ObjectMapper()

    /** Returns the string at [field], or `null` when it is absent, JSON `null`, or not a string. */
    private fun JsonNode.textOrNull(field: String): String? = path(field).takeIf { it.isTextual }?.asText()

    /**
     * Fetches and parses the latest release.
     *
     * @return the parsed [ReleaseInfo].
     * @throws RuntimeException on a non-2xx response, an empty body, or an unparseable `tag_name`.
     */
    fun fetchLatest(): ReleaseInfo {
        val request =
            Request
                .Builder()
                .url("$baseUrl/repos/$owner/$repo/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "BotakTTS-Updater")
                .get()
                .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw RuntimeException("GitHub API returned HTTP ${response.code}")
            }
            val body = response.body?.string() ?: throw RuntimeException("Empty response body")
            val release = mapper.readTree(body)

            val tag = release.textOrNull("tag_name") ?: throw RuntimeException("Release is missing tag_name")
            val version =
                SemVer.parseOrNull(tag)
                    ?: throw RuntimeException("Unparseable release tag: '$tag'")

            val setupUrl =
                release
                    .path("assets")
                    .firstOrNull { it.textOrNull("name")?.endsWith("-Setup.exe") == true }
                    ?.textOrNull("browser_download_url")

            val htmlUrl =
                release.textOrNull("html_url")
                    ?: throw IllegalStateException("Release missing html_url (needed for fallback 'Open release page' action)")

            return ReleaseInfo(
                version = version,
                changelog = release.textOrNull("body") ?: "",
                setupAssetUrl = setupUrl,
                htmlUrl = htmlUrl,
            )
        }
    }
}
