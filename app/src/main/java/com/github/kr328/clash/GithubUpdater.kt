package com.github.kr328.clash

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import com.github.kr328.clash.common.compat.versionCodeCompat
import com.github.kr328.clash.design.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal class GithubUpdater(private val activity: BaseActivity<*>) {
    private val prefs = activity.getSharedPreferences("github_update", Context.MODE_PRIVATE)
    private var job: Job? = null
    private val visible get() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private data class Release(val version: String, val name: String, val size: Long, val digest: String)

    fun check(automatic: Boolean) {
        if (job?.isActive == true) return
        val now = System.currentTimeMillis()
        if (automatic && now - prefs.getLong("checked", 0L) in 0 until TimeUnit.DAYS.toMillis(1)) return
        if (automatic && now - prefs.getLong("attempt", 0L) in 0 until TimeUnit.MINUTES.toMillis(15)) return
        if (automatic) prefs.edit().putLong("attempt", now).apply()
        runTask(reportErrors = !automatic) {
            if (!automatic) toast(activity.getString(R.string.update_checking))
            val installed = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName!!
            val release = withContext(Dispatchers.IO) { latest(installed) }
            if (!visible) return@runTask
            if (release == null) {
                prefs.edit().putLong("checked", now).apply()
                if (!automatic) toast(activity.getString(R.string.update_current, installed))
                return@runTask
            }
            val network = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (automatic && !network.isActiveNetworkMetered) {
                val file = download(release)
                if (visible) offer(release, file)
            } else {
                offer(release, null)
            }
        }
    }

    private fun offer(release: Release, ready: File?) {
        prefs.edit().putLong("checked", System.currentTimeMillis()).apply()
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available, release.version))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (ready == null) R.string.update_download else R.string.update_install) { _, _ ->
                runTask(reportErrors = true) {
                    val apk = if (ready != null && ready.isFile) ready else {
                        val progress = AlertDialog.Builder(activity)
                            .setMessage(R.string.update_downloading)
                            .setNegativeButton(android.R.string.cancel) { _, _ -> job?.cancel() }
                            .setOnCancelListener { job?.cancel() }
                            .show()
                        try {
                            download(release)
                        } finally {
                            progress.dismiss()
                        }
                    }
                    if (visible) install(apk)
                }
            }.show()
    }

    private fun runTask(reportErrors: Boolean, task: suspend () -> Unit) {
        job = activity.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (visible && reportErrors) toast(activity.getString(R.string.update_failed, e.localizedMessage))
            }
        }
    }

    private fun latest(installed: String): Release? {
        val data = request("https://api.github.com/repos/$REPO/releases/latest") { connection ->
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        }
        require(!data.getBoolean("draft") && !data.getBoolean("prerelease"))
        val tag = data.getString("tag_name")
        require(tag.startsWith("v"))
        val version = tag.substring(1)
        if (!isNewerVersion(version, installed)) return null
        require("arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64 APK required" }
        val name = "Clash-Meta-Hotspot-$version-arm64-v8a.apk"
        val assets = data.getJSONArray("assets")
        val asset = (0 until assets.length()).map { assets.getJSONObject(it) }.single { it.getString("name") == name }
        val digest = asset.getString("digest").removePrefix("sha256:")
        require(digest.matches(Regex("[a-f0-9]{64}")))
        return Release(version, name, asset.getLong("size").also { require(it > 0) }, digest)
    }

    @Suppress("DEPRECATION")
    private suspend fun download(release: Release): File = withContext(Dispatchers.IO) {
        downloadLock.withLock {
            val directory = File(activity.cacheDir, "updates").apply { mkdirs() }
            val file = File(directory, "${release.digest}.apk")
            val pm = activity.packageManager
            val installed = pm.getPackageInfo(activity.packageName, PackageManager.GET_SIGNATURES)
            fun verified(candidate: File): Boolean {
                if (candidate.length() != release.size) return false
                val sha = MessageDigest.getInstance("SHA-256")
                candidate.inputStream().use { input ->
                    java.security.DigestInputStream(input, sha).use { stream ->
                        val buffer = ByteArray(65536)
                        while (stream.read(buffer) != -1) { /* compute digest */ }
                    }
                }
                if (sha.digest().joinToString("") { "%02x".format(it) } != release.digest) return false
                val info = pm.getPackageArchiveInfo(candidate.path, PackageManager.GET_SIGNATURES) ?: return false
                val signers = installed.signatures.orEmpty().toSet()
                return info.packageName == activity.packageName && info.versionName == release.version &&
                    info.versionCodeCompat > installed.versionCodeCompat && signers.isNotEmpty() &&
                    info.signatures.orEmpty().toSet() == signers
            }
            if (file.isFile && verified(file)) return@withLock file
            val temp = File.createTempFile("download-", ".apk", directory)
            try {
                val context = currentCoroutineContext()
                request("https://github.com/$REPO/releases/download/v${release.version}/${release.name}") { conn ->
                    conn.inputStream.use { input -> temp.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        var total = 0L
                        while (true) {
                            context.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= release.size)
                            output.write(buffer, 0, count)
                        }
                    } }
                }
                check(verified(temp) && temp.renameTo(file)) { activity.getString(R.string.update_invalid) }
                directory.listFiles()?.filter { it != file && it.extension == "apk" }?.forEach { it.delete() }
                file
            } finally {
                temp.delete()
            }
        }
    }

    private suspend fun install(file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            toast(activity.getString(R.string.update_permission))
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
            activity.startActivityForResult(ActivityResultContracts.StartActivityForResult(), settings)
            if (!activity.packageManager.canRequestPackageInstalls()) return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", file)
        activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private fun <T> request(url: String, read: (HttpsURLConnection) -> T): T {
        val connection = URL(url).openConnection() as HttpsURLConnection
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.setRequestProperty("User-Agent", "Clash-Meta-Hotspot")
            check(connection.responseCode == 200) { "GitHub HTTP ${connection.responseCode}" }
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val REPO = "fengnanrui/Clash-Meta-Hotspot"
        private val downloadLock = Mutex()
    }
}

internal fun isNewerVersion(candidate: String, installed: String): Boolean {
    fun parts(value: String): List<Int> {
        require(value.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")))
        return value.split('.').map { it.toInt() }
    }
    val latest = parts(candidate)
    val current = parts(installed)
    for (i in latest.indices) if (latest[i] != current[i]) return latest[i] > current[i]
    return false
}
