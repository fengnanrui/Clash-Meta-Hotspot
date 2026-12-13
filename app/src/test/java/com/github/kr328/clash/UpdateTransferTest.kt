package com.github.kr328.clash

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class UpdateTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val file by lazy { folder.newFile() }
    private var clock = 0L
    private fun transfer() = UpdateTransfer(file, 6, { it.readText() == "abcdef" }) {
        clock.also { clock += 13_000_000_000L }
    }

    private class Response(val status: Int, val body: String, val range: String? = null) :
        HttpURLConnection(URL("https://example.org")) {
        override fun getResponseCode() = status
        override fun getHeaderField(name: String) = if (name == "Content-Range") range else null
        override fun getInputStream() = body.byteInputStream()
        override fun usingProxy() = false
        override fun connect() {}
        override fun disconnect() {}
    }

    @Test fun slowRouteKeepsPrefixAndNextAttemptResumes() {
        val error = assertThrows(IOException::class.java) {
            transfer().fetch({ Response(200, "abc") }, true) {}
        }
        assertEquals("Slow route", error.message)
        val next = Response(206, "def", "bytes 3-5/6")
        transfer().fetch({ next }, false) {}
        assertEquals("bytes=3-", next.getRequestProperty("Range"))
        assertEquals("abcdef", file.readText())
    }

    @Test fun rangeIgnoredReplacesPrefix() {
        file.writeText("xxx")
        transfer().fetch({ Response(200, "abcdef") }, false) {}
        assertEquals("abcdef", file.readText())
    }

    @Test fun invalidRangeOrCorruptPrefixRetriesOnceWithoutRange() {
        for (range in listOf("bytes 0-2/6", "bytes 3-5/6")) {
            file.writeText("xxx")
            val replies = mutableListOf(Response(206, "def", range), Response(200, "abcdef"))
            val last = replies.last()
            transfer().fetch({ replies.removeAt(0) }, false) {}
            assertNull(last.getRequestProperty("Range"))
            assertEquals("abcdef", file.readText())
        }
    }

    @Test fun invalidCompleteDownloadIsDeleted() {
        assertThrows(IOException::class.java) { transfer().fetch({ Response(200, "xxxxxx") }, false) {} }
        assertFalse(file.exists())
    }

    @Test fun lastRouteDoesNotAbortSlowDownload() {
        val error = assertThrows(IOException::class.java) {
            transfer().fetch({ Response(200, "abc") }, false) {}
        }
        assertEquals("Incomplete APK", error.message)
        assertEquals("abc", file.readText())
    }
}
