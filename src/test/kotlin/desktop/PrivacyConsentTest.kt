package com.azarin.typography.desktop

import com.azarin.typography.bot.ConsentTerms
import com.azarin.typography.bot.PrivacyConsent
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.*

internal fun writeTestPrivacy(folder: Path): ConsentTerms =
    ConsentTerms("test-1", "https://example.test/privacy/test-1", "Тестовое согласие.").also {
        Files.writeString(folder.resolve("privacy-12345.json"), Json.encodeToString(ConsentTerms.serializer(), it))
    }

class PrivacyConsentTest {
    @Test
    fun receiptIsDurableVersionedScopedAndIdempotent() {
        val folder = Files.createTempDirectory("typography-consent")
        val terms = writeTestPrivacy(folder)
        val time = Instant.parse("2026-01-02T03:04:05Z")
        val callback = PrivacyConsent.ACCEPT + terms.fingerprint
        LocalDatabase(folder).use { db ->
            val gate = PrivacyConsent(db, "12345", terms, Clock.fixed(time, ZoneOffset.UTC))
            assertFalse(gate.accepted(99))
            assertFalse(gate.accept(99, PrivacyConsent.DECLINE, terms.displayedText))
            assertFalse(gate.accept(99, callback, "Подменённый текст"))
            assertTrue(gate.accept(99, callback, terms.displayedText))
        }
        LocalDatabase(folder).use { db ->
            val reloaded = PrivacyConsent(db, "12345", ConsentTerms.read(folder, "12345"))
            assertTrue(reloaded.accepted(99))
            assertTrue(reloaded.accept(99, callback, terms.displayedText))
            assertFalse(reloaded.accepted(98))
            assertFalse(PrivacyConsent(db, "77777", terms).accepted(99))
            assertFalse(PrivacyConsent(db, "12345", null).accepted(99))
            val modified = PrivacyConsent(db, "12345", terms.copy(consentText = "Изменённый текст."))
            assertFalse(modified.accepted(99))
            assertFalse(modified.accept(99, callback, terms.displayedText))
            val rows = db.read {
                select("SELECT accepted_at, consent_text, policy_url FROM consent_receipts") {
                    Triple(getString(1), getString(2), getString(3))
                }
            }
            assertEquals(listOf(Triple(time.toString(), terms.displayedText, terms.policyUrl)), rows)
        }
    }
    @Test
    fun editorChangesAreLiveAndResetsAndWithdrawalsPreserveHistory() {
        val folder = Files.createTempDirectory("typography-consent-live")
        val terms = writeTestPrivacy(folder)
        LocalDatabase(folder).use { runtime ->
            LocalDatabase(folder).use { panel ->
                val bot = PrivacyConsent(runtime, "12345", terms)
                val editor = PrivacyConsent(panel, "12345", terms)
                val another = PrivacyConsent(panel, "77777", terms)
                val oldButton = PrivacyConsent.ACCEPT + terms.fingerprint
                assertTrue(bot.accept(99, oldButton, terms.displayedText))
                assertTrue(bot.accept(98, oldButton, terms.displayedText))
                assertTrue(another.accept(99, oldButton, terms.displayedText))
                editor.saveTerms(terms)
                assertTrue(bot.accepted(99))
                assertTrue(bot.withdraw(99, PrivacyConsent.WITHDRAW + terms.fingerprint))
                assertFalse(bot.accepted(99))
                assertTrue(bot.accepted(98))
                assertFalse(bot.accept(99, oldButton, terms.displayedText))
                assertFalse(bot.withdraw(99, PrivacyConsent.WITHDRAW + terms.fingerprint))
                assertEquals(listOf(true, false), editor.receipts().map { it.second.active })

                editor.renewForAll()
                assertFalse(bot.accepted(98))
                assertFalse(bot.accept(98, oldButton, terms.displayedText))
                assertTrue(another.accepted(99))
                val changed = terms.copy(version = "2", consentText = "Согласие новой редакции",
                    policyUrl = "https://new.example.test/policy", consentUrl = "https://new.example.test/consent")
                editor.saveTerms(changed)
                assertEquals(changed, bot.currentTerms())
                assertEquals(2, editor.receipts().size)
                assertTrue(editor.receipts().none { it.second.active })
                editor.saveTerms(terms)
                assertFalse(bot.accept(98, oldButton, terms.displayedText))
                assertEquals(2, editor.receipts().size)
            }
        }
    }

}
