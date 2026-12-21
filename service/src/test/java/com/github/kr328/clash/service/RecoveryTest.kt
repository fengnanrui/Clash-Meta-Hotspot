package com.github.kr328.clash.service

import com.github.kr328.clash.service.store.HotspotState
import com.github.kr328.clash.service.store.HotspotStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.UUID

class RecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val id = UUID.randomUUID()
    private val live get() = folder.root.resolve("imported/$id/config.yaml")
    private val files get() = ProfileFiles(folder.root)

    @Test fun rollbackOnCommitFailureAndIncompleteStaging() = runBlocking {
        live.parentFile!!.mkdirs()
        live.writeText("old")
        val stage = folder.newFolder()
        assertTrue(runCatching { files.install(id, stage) { fail() } }.isFailure)
        stage.resolve("config.yaml").writeText("new")
        assertTrue(runCatching { files.install(id, stage) { throw IOException() } }.isFailure)
        assertEquals("old", live.readText())
    }

    @Test fun recoverBothSidesOfCommit() {
        for (committed in listOf(false, true)) {
            val backup = folder.root.resolve("profile-transactions/$id.token/old")
            backup.mkdirs()
            backup.resolve("config.yaml").writeText("old")
            live.parentFile!!.mkdirs()
            live.writeText("new")
            files.recover { if (committed) "token" else null }
            files.recover { null }
            assertEquals(if (committed) "new" else "old", live.readText())
            assertFalse(backup.exists())
        }
    }

    @Test fun duplicatesAndOutOfOrderCompletion() {
        val queue = ProfileWorkQueue()
        repeat(100) { assertTrue(queue.start(it, it.toString())) }
        assertFalse(queue.start(101, "3"))
        for (n in 99 downTo 1) assertNull(queue.finish(n.toString()))
        assertEquals(101, queue.finish("0"))
    }

    @Test fun exceptionTextIsNeverReturned() {
        assertNull(subscriptionStatus(Exception("https://example.org/private?key=SECRET")))
        assertEquals("HTTP 503", subscriptionStatus(Exception("subscription HTTP 503 ?key=SECRET")))
    }

    @Test fun neverDisplayStaleReady() {
        val raw = HotspotStatus(HotspotState.READY, 100).encode("A")
        assertEquals(HotspotState.START, HotspotStatus.read(raw,"B",true,true,100).state)
        assertEquals(HotspotState.UNKNOWN, HotspotStatus.read(raw,"A",true,true,46000).state)
        assertEquals(HotspotState.VPN, HotspotStatus.read(raw,"A",true,false,100).state)
        val error = HotspotStatus(HotspotState.CLEANUP_FAILED, 100).encode("A")
        assertEquals(HotspotState.CLEANUP_FAILED, HotspotStatus.read(error,"B",false,false,101).state)
    }
}
