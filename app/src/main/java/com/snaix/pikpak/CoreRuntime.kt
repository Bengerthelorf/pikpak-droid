package com.snaix.pikpak

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.snaix.pikpak.settings.appString
import com.snaix.pikpak.update.CoreRelease
import com.snaix.pikpak.update.CoreReleases
import com.snaix.pikpak.update.sha256Hex
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class CoreVersion(val version: String, val revision: String, val sha256: String) {
    val description get() = "$version · ${revision.take(8)}"
}

internal object CoreRuntime {
    private val digestPattern = Regex("[0-9a-f]{64}")
    @Volatile var active: CoreVersion? = null
        private set
    // API 1 gained nested shares and share_preview before it advertised a capability for them.
    val supportsShareBrowsing: Boolean get() = active?.let { runCatching { !CoreReleases.newer("0.0.67", it.version) }.getOrDefault(false) } == true
    var recovery: String? = null
        private set
    private fun prefs(context: Context) = context.getSharedPreferences("core_runtime", Context.MODE_PRIVATE)
    private fun dir(context: Context) = File(context.noBackupFilesDir, "cores").apply { mkdirs() }
    private fun saved(context: Context, prefix: String): CoreVersion? = prefs(context).let {
        val sha = it.getString(prefix + "sha", "").orEmpty()
        if (!digestPattern.matches(sha)) return null
        CoreVersion(it.getString(prefix + "version", "").orEmpty(),
            it.getString(prefix + "revision", "").orEmpty(), sha)
    }

    fun pending(context: Context) = saved(context, "")
    fun previous(context: Context) = saved(context, "previous_")?.takeIf { library(context, it.sha256).isFile }

    @Synchronized fun select(context: Context, version: CoreVersion) {
        val edit = prefs(context).edit()
        active?.takeIf { it != version }?.let {
            edit.putString("previous_sha", it.sha256).putString("previous_version", it.version)
                .putString("previous_revision", it.revision)
        }
        check(edit.putString("sha", version.sha256).putString("version", version.version)
            .putString("revision", version.revision).remove("starting").commit()) {
            appString(R.string.model_core_settings_failed)
        }
    }

    private fun library(context: Context, sha: String): File {
        require(digestPattern.matches(sha)) { appString(R.string.model_core_need_sha) }
        return File(dir(context), "$sha.so")
    }
    private fun hash(file: File): String = file.inputStream().buffered().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        sha256Hex(digest.digest())
    }

    fun download(context: Context, release: CoreRelease, progress: (Long) -> Unit) {
        val sha = release.sha256.lowercase()
        val target = library(context, sha)
        val temp = File.createTempFile("staging-", ".tmp", dir(context))
        try {
            CoreReleases.download(release, temp, progress)
            val header = ByteArray(20)
            temp.inputStream().use { java.io.DataInputStream(it).readFully(header) }
            require(header.copyOfRange(0, 6).contentEquals(byteArrayOf(127, 69, 76, 70, 2, 1))
                && header[16] == 3.toByte() && header[17] == 0.toByte()
                && header[18] == 183.toByte() && header[19] == 0.toByte()) { appString(R.string.model_core_choose_arm) }
            check(temp.setReadOnly()) { appString(R.string.model_core_lock_failed) }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    fun probe(context: Context, sha: String): CoreVersion {
        val file = library(context, sha)
        require(file.isFile && hash(file) == sha)
        System.load(file.absolutePath)
        return loadedVersion(sha)
    }

    private fun loadedVersion(sha: String): CoreVersion {
        val reply = JSONObject(NativeClient.request("""{"op":"core_info"}""")).getJSONObject("value")
        require(reply.getInt("api") == 1) { appString(R.string.model_core_incompatible) }
        val revision = reply.getString("upstream")
        require(revision.matches(Regex("[a-f0-9]{40}"))) { appString(R.string.model_core_no_revision) }
        return CoreVersion(reply.optString("version").removePrefix("v").ifBlank { appString(R.string.model_core_development) }, revision, sha)
    }
    @Volatile var restartRequired = false
        private set

    // A native crash cannot be caught. Leave the marker on disk until JNI returns.
    @Synchronized fun start(context: Context) {
        if (active != null || restartRequired) return
        val prefs = prefs(context)
        val selected = pending(context)
        val interrupted = prefs.getString("starting", null)
        for (choice in listOfNotNull(selected, previous(context)).distinct()) {
            if (choice.sha256 == interrupted) continue
            val file = library(context, choice.sha256)
            if (!runCatching { file.isFile && hash(file) == choice.sha256 }.getOrDefault(false)) continue
            val firstLoad = choice != selected || prefs.getString("loaded", null) != choice.sha256 || interrupted != null
            if (firstLoad && !prefs.edit().putString("starting", choice.sha256).commit()) return
            try {
                System.load(file.absolutePath)
            } catch (_: UnsatisfiedLinkError) {
                continue
            }
            // Never load a second JNI implementation into a process once one has linked.
            if (firstLoad) {
                val valid = runCatching { loadedVersion(choice.sha256).revision == choice.revision }.getOrDefault(false)
                if (!valid) {
                    recovery = appString(R.string.model_core_probe_failed)
                    restartRequired = true
                    return
                }
                if (choice != selected) {
                    recovery = appString(R.string.model_core_recovered)
                    select(context, choice)
                }
                prefs.edit().putString("loaded", choice.sha256).remove("starting").commit()
            }
            active = choice
            val keep = setOf(choice.sha256, previous(context)?.sha256)
            dir(context).listFiles()?.filter { it.name.removeSuffix(".so") !in keep &&
                it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach(File::delete)
            return
        }
    }
}

/** Validate JNI in a short-lived process before selecting the binary for the main process. */
class CoreProbeActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { CoreRuntime.probe(this@CoreProbeActivity, intent.getStringExtra("sha").orEmpty()) }
            }
            val data = Intent()
            result.onSuccess { data.putExtra("version", it.version).putExtra("revision", it.revision).putExtra("sha", it.sha256) }
                .onFailure { data.putExtra("error", appString(R.string.model_core_probe_failed)) }
            setResult(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, data)
            finish()
        }
    }
    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) Process.killProcess(Process.myPid())
    }
}
