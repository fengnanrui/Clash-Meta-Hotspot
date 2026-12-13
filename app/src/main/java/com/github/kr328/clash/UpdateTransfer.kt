package com.github.kr328.clash

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection

/** Keep a partial file only for the same release digest, including across route changes. */
internal class UpdateTransfer(
    private val partial: File,
    private val size: Long,
    private val verify: (File) -> Boolean,
    private val now: () -> Long = System::nanoTime
) {
    fun fetch(
        open: () -> HttpURLConnection,
        canSwitch: Boolean,
        progress: (Long) -> Unit
    ) {
        if (partial.length() == size && verify(partial)) return
        if (partial.length() >= size) discard()
        var offset = partial.length()
        while (true) {
            val connection = open()
            try {
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
                val status = connection.responseCode
                when {
                    status == 200 -> offset = 0
                    status == 206 && connection.getHeaderField("Content-Range") ==
                        "bytes $offset-${size - 1}/$size" -> Unit
                    offset > 0 && status in listOf(206, 400, 416) -> {
                        offset = 0
                        continue
                    }
                    else -> throw IOException("HTTP $status")
                }
                var total = offset
                var windowBytes = 0L
                var start = now()
                connection.inputStream.use { input ->
                    FileOutputStream(partial, offset > 0).use { output ->
                        val buffer = ByteArray(65536)
                        while (total < size) {
                            progress(total)
                            val count = input.read(buffer)
                            if (count < 0) throw IOException("Incomplete APK")
                            if (total + count > size) throw IOException("Oversize APK")
                            output.write(buffer, 0, count)
                            total += count
                            windowBytes += count
                            if (canSwitch && total < size) {
                                val elapsed = now() - start
                                if (elapsed >= 12_000_000_000L) {
                                    if (windowBytes * 1e9 < elapsed * 65536.0) throw IOException("Slow route")
                                    start = now()
                                    windowBytes = 0
                                }
                            }
                        }
                    }
                }
                progress(total)
                if (verify(partial)) return
                discard()
                // A previous route may have left a corrupt prefix. Retry once from zero.
                if (offset == 0L) throw IOException("Invalid APK")
                offset = 0
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun discard() {
        if (partial.exists() && !partial.delete()) throw IOException("Cannot remove invalid APK")
    }
}
