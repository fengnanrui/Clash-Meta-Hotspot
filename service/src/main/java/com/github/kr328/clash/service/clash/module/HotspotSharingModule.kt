package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.os.Process
import com.github.kr328.clash.service.store.HotspotState
import com.github.kr328.clash.service.store.HotspotStatus
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

/** Only this coroutine publishes status. A blocked su pipe must never hold up VPN teardown. */
class HotspotSharingModule(service: Service) : Module<Unit>(service) {
    private val store = ServiceStore(service)

    override suspend fun run() = coroutineScope {
        var job: Job? = null
        var previous: String? = null
        while (isActive) {
            val request = store.hotspotRequest
            if (request != previous) {
                job?.cancelAndJoin()
                previous = request
                job = if (store.hotspotSharing) launch {
                    for (attempt in 0..3) {
                        val session = UUID.randomUUID().toString()
                        store.hotspotSession = session
                        if (!runSession("$request:$session") || attempt == 3) break
                        delay(2000L shl attempt)
                    }
                } else null
            }
            delay(500)
        }
    }

    private suspend fun runSession(session: String): Boolean {
        fun status(state: HotspotState, message: String = "") {
            store.hotspotSharingStatus = HotspotStatus(state, System.currentTimeMillis(), message).encode(session)
        }
        val iface = store.hotspotInterface
        if (iface.isNotEmpty() && !iface.matches(Regex("[a-zA-Z0-9_.-]{1,15}"))) {
            status(HotspotState.ERROR, "Invalid hotspot interface")
            return false
        }
        val script = File(service.filesDir, "hotspot-sharing.sh")
        val lease = try {
            service.assets.open(script.name).use { input -> script.outputStream().use { input.copyTo(it) } }
            File.createTempFile("hotspot-", ".lease", service.filesDir)
        } catch (error: Exception) {
            status(HotspotState.ERROR, error.javaClass.simpleName)
            return false
        }
        fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
        val command = listOf("sh", quote(script.path), Process.myPid().toString(),
            quote(lease.path), quote(iface)).joinToString(" ")
        val lines = Channel<String>(Channel.UNLIMITED)
        val finished = CompletableDeferred<Unit>()
        var shell: java.lang.Process? = null
        var started = false
        var clean = false
        var residual: String? = null
        var failure: String? = null
        fun consume(line: String, stopping: Boolean) {
            val state = HotspotState.values().find { it.name == line.substringBefore(' ') } ?: return
            val detail = line.substringAfter(' ', "")
            when (state) {
                HotspotState.CLEANUP_FAILED -> residual = detail
                HotspotState.ERROR -> failure = detail
                else -> {
                    started = true
                    if (!stopping) status(state, detail)
                }
            }
        }
        status(HotspotState.AUTH)
        try {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            shell = process
            thread(isDaemon = true, name = "hotspot-shell") {
                try {
                    process.inputStream.bufferedReader().useLines { output ->
                        output.filter { it.startsWith("CMFA_STATUS: ") }.forEach {
                            lines.trySend(it.removePrefix("CMFA_STATUS: "))
                        }
                    }
                    process.waitFor()
                } catch (_: java.io.IOException) {
                    // Interrupted read: absence of CLEAN is handled below.
                } finally {
                    lines.close()
                    finished.complete(Unit)
                }
            }
            for (line in lines) {
                if (line.startsWith("CLEAN ")) clean = true else consume(line, false)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failure = error.javaClass.simpleName
        } finally {
            lease.delete()
            val stopping = !currentCoroutineContext().isActive
            if (stopping) status(HotspotState.STOPPING)
            withContext(NonCancellable) {
                val process = shell
                if (process != null && withTimeoutOrNull(8000) { finished.await() } == null) {
                    residual = "Root shell timeout"
                    thread(isDaemon = true) { process.destroy() }
                }
                while (true) {
                    val line = lines.tryReceive().getOrNull() ?: break
                    if (line.startsWith("CLEAN ")) clean = true else consume(line, true)
                }
                when {
                    residual != null -> status(HotspotState.CLEANUP_FAILED, residual.orEmpty())
                    stopping && started && !clean -> status(HotspotState.CLEANUP_FAILED, "No cleanup receipt")
                    stopping -> status(HotspotState.OFF)
                    else -> status(HotspotState.ERROR, failure ?: if (started) "Shell exited" else "Check root access")
                }
            }
        }
        return started && failure == null && residual == null
    }
}
