package com.creeperof.blink.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsAccurately() {
        assertTrue(UpdateChecker.isNewerVersion("v0.6.0", "0.5.0"))
        assertTrue(UpdateChecker.isNewerVersion("v1.0.0", "0.9.9"))
        assertTrue(UpdateChecker.isNewerVersion("v0.6.1", "0.6.0-debug"))
        assertFalse(UpdateChecker.isNewerVersion("v0.6.0", "0.6.0"))
        assertFalse(UpdateChecker.isNewerVersion("v0.5.0", "0.6.0"))
    }
}
