package com.creeperof.blink.data

import com.creeperof.blink.protocol.WebDavXmlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewPrefsResolverTest {

    @Test
    fun resolvesExactOverSubtreeOverGlobal() {
        val global = FolderViewPrefs(layoutMode = ViewLayoutMode.LIST, gridColumns = 3)
        val picturesSubtree = FolderViewPrefs(layoutMode = ViewLayoutMode.WATERFALL, gridColumns = 4)
        val screenshotsExact = FolderViewPrefs(layoutMode = ViewLayoutMode.GRID, gridColumns = 2)

        val exact = mapOf("local:/storage/emulated/0/Pictures/Screenshots" to screenshotsExact)
        val subtree = mapOf("local:/storage/emulated/0/Pictures" to picturesSubtree)

        // Exact folder override wins
        assertEquals(
            screenshotsExact,
            ViewPrefsResolver.resolve("local:/storage/emulated/0/Pictures/Screenshots", global, exact, subtree)
        )
        // Child folder inherits subtree override
        assertEquals(
            picturesSubtree,
            ViewPrefsResolver.resolve("local:/storage/emulated/0/Pictures/Wallpapers", global, exact, subtree)
        )
        // Unrelated sibling falls back to global
        assertEquals(
            global,
            ViewPrefsResolver.resolve("local:/storage/emulated/0/Download", global, exact, subtree)
        )
    }

    @Test
    fun parsesWebDavHttpLastModifiedDate() {
        val ms = WebDavXmlParser.parseHttpDateMillis("Mon, 07 Dec 2026 05:10:00 GMT")
        assertTrue(ms > 1_700_000_000_000L)
        assertEquals(0L, WebDavXmlParser.parseHttpDateMillis(""))
    }
}
