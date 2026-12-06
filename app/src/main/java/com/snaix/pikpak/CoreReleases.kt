package com.snaix.pikpak

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

internal data class CoreRelease(val version: String, val sha256: String, val size: Long, val downloadUrl: String)

internal object CoreReleases {
    private const val REPO = "Bengerthelorf/pikpaktui"
    private const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    private const val BINARY = "pikpaktui-android-arm64-v8a-api1.so"
    private const val CHECKSUMS = "sha256sums.txt"
    private const val MAX_BINARY = 64L * 1024 * 1024
    private const val MAX_MANIFEST = 128L * 1024
    private const val MAX_METADATA = 1024L * 1024
    private val hexDigest = Regex("[0-9a-fA-F]{64}")
    private val manifestEntry = Regex("""([0-9a-fA-F]{64}) [ *](.+)""")

    fun latest(): CoreRelease {
        val metadata = GitHubReleaseHttp.get(URI(LATEST), asset = false) { input ->
            JSONObject(GitHubReleaseHttp.readBytes(input, MAX_METADATA).toString(Charsets.UTF_8))
        }
        return parseRelease(metadata) { url, size ->
            GitHubReleaseHttp.get(URI(url), asset = true) { input -> GitHubReleaseHttp.readBytes(input, size) }
        }
    }

    private fun versionParts(version: String): List<String> =
        requireNotNull(stableReleaseVersionParts(version)) { appString(R.string.model_core_bad_version) }

    fun newer(a: String, b: String): Boolean = isNewerRelease(versionParts(a), versionParts(b))

    private fun assetUrl(tag: String, name: String) = "https://github.com/$REPO/releases/download/$tag/$name"

    private fun apiDigest(asset: JSONObject): String? {
        if (asset.isNull("digest")) return null
        val encoded = asset.getString("digest")
        val hex = encoded.removePrefix("sha256:")
        require(hex != encoded && hexDigest.matches(hex)) { appString(R.string.model_core_bad_digest) }
        return hex.lowercase()
    }

    internal fun parseRelease(metadata: JSONObject, readChecksums: (String, Long) -> ByteArray): CoreRelease {
        require(metadata.get("draft") == false && metadata.get("prerelease") == false) { appString(R.string.model_core_not_stable) }
        val tag = metadata.getString("tag_name")
        val version = versionParts(tag).joinToString(".")
        val assets = metadata.getJSONArray("assets")

        fun asset(name: String, maxSize: Long, missing: String): JSONObject {
            val matching = (0 until assets.length()).map { assets.getJSONObject(it) }
                .filter { it.optString("name") == name }
            require(matching.isNotEmpty()) { missing }
            val item = requireNotNull(matching.singleOrNull()) { appString(R.string.model_core_duplicate_asset, name) }
            require(item.optString("state") == "uploaded" && item.optString("browser_download_url") == assetUrl(tag, name)) {
                appString(R.string.model_core_invalid_asset)
            }
            val size = item.opt("size")
            require((size is Int || size is Long) && (size as Number).toLong() in 1..maxSize) {
                appString(R.string.model_core_invalid_asset_size)
            }
            return item
        }

        val binary = asset(BINARY, MAX_BINARY, appString(R.string.model_core_missing_android, tag))
        val sha256 = apiDigest(binary) ?: run {
            val manifest = asset(CHECKSUMS, MAX_MANIFEST, appString(R.string.model_core_missing_checksum))
            val size = manifest.getLong("size")
            val bytes = readChecksums(manifest.getString("browser_download_url"), size)
            require(bytes.size.toLong() == size) { appString(R.string.model_core_manifest_size) }
            apiDigest(manifest)?.let { expected ->
                require(sha256Hex(MessageDigest.getInstance("SHA-256").digest(bytes)) == expected) { appString(R.string.model_core_manifest_digest) }
            }
            val entries = bytes.toString(Charsets.UTF_8).lineSequence()
                .mapNotNull { manifestEntry.matchEntire(it) }
                .filter { it.groupValues[2] == BINARY }
            requireNotNull(entries.singleOrNull()) { appString(R.string.model_core_manifest_ambiguous) }
                .groupValues[1].lowercase()
        }
        return CoreRelease(version, sha256, binary.getLong("size"), binary.getString("browser_download_url"))
    }

    fun download(release: CoreRelease, output: File) {
        versionParts(release.version)
        val numeric = release.version.removePrefix("v")
        require(release.downloadUrl in setOf(assetUrl("v$numeric", BINARY), assetUrl(numeric, BINARY))) {
            appString(R.string.model_core_address_mismatch)
        }
        require(release.size in 1..MAX_BINARY && hexDigest.matches(release.sha256)) { appString(R.string.model_core_invalid_checksum) }
        GitHubReleaseHttp.get(URI(release.downloadUrl), asset = true) { input -> storeVerified(release, output, input) }
    }

    internal fun storeVerified(release: CoreRelease, output: File, input: InputStream) {
        require(release.size in 1..MAX_BINARY) { appString(R.string.model_core_invalid_size) }
        val scratch = File.createTempFile("core-download-", ".part", output.absoluteFile.parentFile)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val length = scratch.outputStream().use { GitHubReleaseHttp.copy(input, it, release.size, digest) }
            require(length == release.size && sha256Hex(digest.digest()).equals(release.sha256, ignoreCase = true)) {
                appString(R.string.model_core_download_mismatch)
            }
            Files.move(scratch.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            scratch.delete()
        }
    }

}
