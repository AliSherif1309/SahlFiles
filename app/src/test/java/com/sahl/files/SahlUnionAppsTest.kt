package com.sahl.files

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class SahlUnionAppsTest {
    @Test fun excludesSelfDeduplicatesAndSorts() {
        val entries = listOf(
            SahlUnionApps.Entry("self", "Files", 1),
            SahlUnionApps.Entry("b", "Voice", 30),
            SahlUnionApps.Entry("a", "Tasks", 20),
            SahlUnionApps.Entry("a", "Tasks", 40),
            SahlUnionApps.Entry("c", "Camera", 20)
        )
        assertEquals(listOf("c", "a", "b"), SahlUnionApps.sortedEntries(entries, "self", Locale.ENGLISH).map { it.pkg })
    }
}
