package com.github.kr328.clash

import org.junit.Assert.*
import org.junit.Test

class ReleaseSelectionTest {
    private fun release(version: String) = Release(version, "", 1, "")

    @Test fun officialWinsOverStaleMirror() {
        val result = chooseRelease("1.5.0", release("1.6.1"), listOf(release("1.6.0")))!!
        assertEquals("1.6.1", result.version)
        assertTrue(result.confirmed)
    }

    @Test fun onlyOfficialCanConfirmCurrent() {
        assertNull(chooseRelease("1.6.1", null, listOf(release("1.6.1"))))
        assertNull(chooseRelease("1.6.1", release("1.6.0"), emptyList()))
        assertTrue(chooseRelease("1.6.1", release("1.6.1"), emptyList())!!.confirmed)
    }

    @Test fun takeHighestAvailableFallbackWithoutCaching() {
        val result = chooseRelease("1.6.1", null, listOf(release("1.6.9"), release("1.6.10")))!!
        assertEquals("1.6.10", result.version)
        assertFalse(result.confirmed)
    }
}
