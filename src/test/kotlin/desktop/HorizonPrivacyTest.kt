package com.azarin.typography.desktop

import com.azarin.typography.services.HorizonPrivacy
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HorizonPrivacyTest {
    @Test
    fun unicodeOffsetsUseCodePointsButRedactWithUtf16Indices() {
        val text = "📩 Иван e\u0301"
        assertContentEquals(intArrayOf(0, 2, 3, 4, 5, 6, 7, 8, 9, 10), HorizonPrivacy.utf16Offsets(text))
        // Suppose the model flagged just the third letter of the name and the combining mark.
        assertEquals(listOf(3 to 7, 8 to 10), HorizonPrivacy.redactRanges(text, listOf(5 to 6, 9 to 10)))
    }

    @Test
    fun spansTrimPrecedingSpacesAndExpandOverAccountPunctuation() {
        val text = "чертёж user.name@example.test, буклеты"
        val subtokenStart = text.indexOf("name")
        assertEquals(
            listOf(text.indexOf("user") to text.indexOf(',')),
            HorizonPrivacy.redactRanges(text, listOf(subtokenStart to subtokenStart + 4))
        )
        val plain = "бумага Иван печать"
        assertEquals(listOf(7 to 11), HorizonPrivacy.redactRanges(plain, listOf(6 to 11)))
    }

    @Test
    fun nativeWeightsRedactSyntheticContactsWhenModelDirectoryIsProvided() {
        val fixture = System.getenv("TYPOGRAPHY_HORIZON_TEST_DIR") ?: return
        val scan = HorizonPrivacy(Path.of(fixture))
        scan.use {
            val clean = "Печать буклетов на матовой бумаге"
            assertEquals(clean, it.redact(clean))
            assertEquals(false, it.hasPrivateSpans(clean))
            val private = "📩 Иван Соколов, копию на test.person@example.test; печать буклетов"
            assertTrue(it.hasPrivateSpans(private) == true)
            val redacted = assertNotNull(it.redact(private))
            assertTrue(redacted.startsWith("📩"))
            assertTrue(redacted.contains("печать буклетов"))
            assertFalse(redacted.contains("Иван") || redacted.contains("Соколов") || redacted.contains("example"))
            assertNull(it.hasPrivateSpans("\uD800"))
            assertNull(it.redact("а".repeat(2401)))
        }
        assertNull(scan.hasPrivateSpans("после остановки"))
    }
}
