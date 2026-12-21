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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.json.JSONObject
import java.io.IOException
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal class GithubUpdater(private val activity: BaseActivity<*>) {
    private val prefs = activity.getSharedPreferences("github_update", Context.MODE_PRIVATE)
    private var job: Job? = null
    private var automaticJob: Job? = null
    private val visible get() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)


    fun check(automatic: Boolean) {
        if (!automatic) {
            automaticJob?.cancel()
            if (job?.isActive == true) return
            val selected = prefs.getStringSet("mirrors", MIRRORS.toSet()).orEmpty()
            val checked = BooleanArray(MIRRORS.size) { MIRRORS[it] in selected }
            AlertDialog.Builder(activity)
                .setTitle(R.string.update_choose_routes)
                .setMultiChoiceItems(MIRRORS.toTypedArray(), checked) { _, index, enabled -> checked[index] = enabled }
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.update_check) { _, _ ->
                    val mirrors = MIRRORS.filterIndexed { index, _ -> checked[index] }
                    prefs.edit().putStringSet("mirrors", mirrors.toSet()).apply()
                    startCheck(false, mirrors + DIRECT)
                }.show()
            return
        }
        if (job?.isActive == true) return
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("checked", 0L) in 0 until TimeUnit.DAYS.toMillis(1)) return
        if (now - prefs.getLong("attempt", 0L) in 0 until TimeUnit.MINUTES.toMillis(15)) return
        prefs.edit().putLong("attempt", now).apply()
        startCheck(true, listOf(DIRECT) + MIRRORS)
        automaticJob = job
    }

    private fun startCheck(automatic: Boolean, routes: List<String>) {
        runTask {
            val installed = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName!!
            val progress = if (automatic) null else progressDialog(R.string.update_checking)
            val release = try {
                withContext(Dispatchers.IO) {
                    fun query(route: String): Release? = try {
                        latest(route)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null
                    }
                    val official = query(DIRECT)
                    ensureActive()
                    val alternatives = if (official == null || isNewerVersion(installed, official.version)) {
                        routes.filter { it != DIRECT }.map { async { query(it) } }.awaitAll().filterNotNull()
                    } else emptyList()
                    chooseRelease(installed, official, alternatives)
                }
            } finally {
                progress?.dismiss()
            }
            if (!visible) return@runTask
            if (release == null) {
                if (!automatic) toast(activity.getString(R.string.update_unconfirmed))
                return@runTask
            }
            if (release.version == installed) {
                prefs.edit().putLong("checked", System.currentTimeMillis()).apply()
                if (!automatic) toast(activity.getString(R.string.update_current, installed))
                return@runTask
            }
            val network = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (automatic && !network.isActiveNetworkMetered) {
                val file = download(release, routes, null)
                if (visible) offer(release, file, routes)
            } else {
                offer(release, null, routes)
            }
        }
    }

    private fun offer(release: Release, ready: File?, routes: List<String>) {
        if (release.confirmed) prefs.edit().putLong("checked", System.currentTimeMillis()).apply()
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.update_available, release.version))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (ready == null) R.string.update_download else R.string.update_install) { _, _ ->
                runTask {
                    val apk = if (ready != null && ready.isFile) ready else {
                        val progress = progressDialog(R.string.update_downloading)
                        try {
                            download(release, routes, progress)
                        } finally {
                            progress.dismiss()
                        }
                    }
                    if (visible) install(apk)
                }
            }.show()
    }

    private fun runTask(task: suspend () -> Unit) {
        job = activity.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (visible) {
                    AlertDialog.Builder(activity)
                        .setMessage(activity.getString(R.string.update_failed, e.localizedMessage))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    private fun progressDialog(message: Int): AlertDialog = AlertDialog.Builder(activity)
        .setMessage(message)
        .setNegativeButton(android.R.string.cancel) { _, _ -> job?.cancel() }
        .setOnCancelListener { job?.cancel() }
        .show()

    private suspend fun <T : Any> tryRoutes(
        routes: List<String>, progress: AlertDialog?,
        attempt: (String) -> T?
    ): T? {
        for ((index, route) in routes.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (progress != null) withContext(Dispatchers.Main) {
                progress.setMessage(activity.getString(R.string.update_try_route, index + 1, routes.size, route))
            }
            try {
                return attempt(route)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                android.util.Log.w("GithubUpdater", "Update via $route failed", e)
            }
        }
        currentCoroutineContext().ensureActive()
        throw IOException(activity.getString(R.string.update_routes_failed))
    }

    private fun latest(route: String): Release {
        val connection = open(route, "https://api.github.com/repos/$REPO/releases/latest")
        connection.connectTimeout = 5000
        connection.readTimeout = 6000
        val deadline = android.os.SystemClock.elapsedRealtime() + 12000
        val data = try {
            check(connection.responseCode == 200) { "GitHub HTTP ${connection.responseCode}" }
            val json = StringBuilder()
            connection.inputStream.bufferedReader().use { reader ->
                val chunk = CharArray(4096)
                while (true) {
                    check(android.os.SystemClock.elapsedRealtime() < deadline)
                    val count = reader.read(chunk)
                    if (count < 0) break
                    require(json.length + count <= 1024 * 1024)
                    json.append(chunk, 0, count)
                }
            }
            JSONObject(json.toString())
        } finally {
            connection.disconnect()
        }
        require(!data.getBoolean("draft") && !data.getBoolean("prerelease"))
        val tag = data.getString("tag_name")
        require(tag.startsWith("v"))
        val version = tag.substring(1)
        isNewerVersion(version, "0.0.0") // Validate the entire numeric tag.
        require("arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64 APK required" }
        val name = "Clash-Meta-Hotspot-$version-arm64-v8a.apk"
        val assets = data.getJSONArray("assets")
        val asset = (0 until assets.length()).map { assets.getJSONObject(it) }.single { it.getString("name") == name }
        val digest = asset.getString("digest").removePrefix("sha256:")
        require(digest.matches(Regex("[a-f0-9]{64}")))
        return Release(version, name, asset.getLong("size").also { require(it in 1L..(512L * 1024 * 1024)) }, digest)
    }

    @Suppress("DEPRECATION")
    private suspend fun download(release: Release, routes: List<String>, progress: AlertDialog?): File = withContext(Dispatchers.IO) {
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
            val temp = File(directory, "${release.digest}.partial.apk")
            directory.listFiles()?.filter { it != temp && it.name.endsWith(".partial.apk") }?.forEach { it.delete() }
            val transfer = UpdateTransfer(temp, release.size, ::verified)
            val context = currentCoroutineContext()
            val url = "https://github.com/$REPO/releases/download/v${release.version}/${release.name}"
            tryRoutes(routes, progress) { route ->
                var lastPercent = -1
                transfer.fetch({ open(route, url) }, route != routes.last()) { bytes ->
                    context.ensureActive()
                    val percent = (bytes * 100 / release.size).toInt()
                    if (progress != null && percent != lastPercent) {
                        lastPercent = percent
                        activity.runOnUiThread {
                            if (progress.isShowing) progress.setMessage(activity.getString(
                                R.string.update_progress, route, percent
                            ))
                        }
                    }
                }
            }
            context.ensureActive()
            check(temp.renameTo(file)) { activity.getString(R.string.update_invalid) }
            directory.listFiles()?.filter { it != file && it.extension == "apk" }?.forEach { it.delete() }
            file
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

    private fun open(route: String, url: String): HttpsURLConnection {
        val address = if (route == DIRECT) url else "https://$route/$url"
        return (URL(address).openConnection() as HttpsURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 15000
            useCaches = false
            setRequestProperty("User-Agent", "Clash-Meta-Hotspot")
        }
    }

    companion object {
        private const val DIRECT = "GitHub"
        private val MIRRORS = listOf("gh-proxy.com", "hk.gh-proxy.org", "gh-proxy.org")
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


internal data class Release(
    val version: String, val name: String, val size: Long, val digest: String, val confirmed: Boolean = false
)

// Only a successful official response can confirm that the installed build is current.
internal fun chooseRelease(installed: String, official: Release?, mirrors: List<Release>): Release? {
    if (official != null && !isNewerVersion(installed, official.version)) return official.copy(confirmed = true)
    return mirrors.filter { isNewerVersion(it.version, installed) }.reduceOrNull { best, next ->
        if (isNewerVersion(next.version, best.version)) next else best
    }
}
