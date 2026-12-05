package com.creeperof.blink.ui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaneNavigationTest {

    @Test
    fun stepsUpRealFilesystemHierarchyToRootAndStopsAtSlash() {
        assertEquals("/storage/emulated", stepUpLocalPath("/storage/emulated/0"))
        assertEquals("/storage/emulated", stepUpLocalPath("/storage/emulated/0/"))
        assertEquals("/storage", stepUpLocalPath("/storage/emulated"))
        assertEquals("/", stepUpLocalPath("/storage"))
        assertNull(stepUpLocalPath("/"))
    }
}
