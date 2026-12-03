package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.data.centralm3u.CentralM3uConfig
import com.example.data.network.smartconnect.SmartDnsProviderRegistry
import com.example.ui.components.FEATURE_REQUEST_EMAIL
import com.example.ui.components.FeatureRequestType
import com.example.ui.components.PrivacyPolicyContent
import com.example.ui.components.PrivacyPolicyDialog
import com.example.ui.components.PrivacyPolicyLanguage
import com.example.ui.components.SUPPORT_REPORT_EMAIL
import com.example.ui.components.SmartMenuSection
import com.example.ui.theme.SoykenPlayTheme
import com.example.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyPolicyRegressionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun resolveHtmlPolicyFile(): File {
        val candidates = listOf(
            File("privacy-policy.html"),
            File("../privacy-policy.html"),
            File(System.getProperty("user.dir").orEmpty(), "privacy-policy.html"),
            File(System.getProperty("user.dir").orEmpty(), "../privacy-policy.html")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("privacy-policy.html could not be located from ${System.getProperty("user.dir")}")
    }

    private fun decodeHtmlEntities(raw: String): String {
        return raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
    }

    @Test
    fun defaultLanguageResolvesTurkishAndEnglishFromSystemLocale() {
        assertEquals(
            PrivacyPolicyLanguage.TR,
            PrivacyPolicyContent.resolveDefaultLanguage(Locale.forLanguageTag("tr-TR"))
        )
        assertEquals(
            PrivacyPolicyLanguage.EN,
            PrivacyPolicyContent.resolveDefaultLanguage(Locale.US)
        )
        assertEquals(
            PrivacyPolicyLanguage.EN,
            PrivacyPolicyContent.resolveDefaultLanguage(Locale.UK)
        )
        // Non-English fallback defaults to Turkish (app primary language)
        assertEquals(
            PrivacyPolicyLanguage.TR,
            PrivacyPolicyContent.resolveDefaultLanguage(Locale.GERMAN)
        )
    }

    @Test
    fun turkishAndEnglishDocumentsCoverAllRequiredSystemsAndHaveNoZeroDataContradiction() {
        val tr = PrivacyPolicyContent.getDocument(PrivacyPolicyLanguage.TR)
        val en = PrivacyPolicyContent.getDocument(PrivacyPolicyLanguage.EN)

        assertEquals(10, tr.sections.size)
        assertEquals(10, en.sections.size)
        assertEquals(tr.sections.map { it.id }, en.sections.map { it.id })

        val trFull = buildString {
            appendLine(tr.introSummary)
            tr.sections.forEach { s ->
                appendLine(s.title)
                s.paragraphs.forEach(::appendLine)
                s.bullets.forEach(::appendLine)
            }
        }
        val enFull = buildString {
            appendLine(en.introSummary)
            en.sections.forEach { s ->
                appendLine(s.title)
                s.paragraphs.forEach(::appendLine)
                s.bullets.forEach(::appendLine)
            }
        }

        // Old contradicting zero-data statement must NOT appear
        assertFalse(trFull.contains("kişisel verilerinizi toplamaz, saklamaz"))
        assertFalse(enFull.contains("does not collect or store any personal data"))

        // Verify contact email accuracy everywhere
        assertEquals("polazmaison@gmail.com", PrivacyPolicyContent.CONTACT_EMAIL)
        assertEquals(PrivacyPolicyContent.CONTACT_EMAIL, FEATURE_REQUEST_EMAIL)
        assertEquals(PrivacyPolicyContent.CONTACT_EMAIL, SUPPORT_REPORT_EMAIL)
        assertTrue(trFull.contains("polazmaison@gmail.com"))
        assertTrue(enFull.contains("polazmaison@gmail.com"))

        // Verify all required systems & DNS providers match actual source code
        val requiredTrTokens = listOf(
            "Room",
            "Google ile Giriş",
            "Firebase Authentication",
            "Google Play Billing",
            "Google Play Developer API",
            "RTDN",
            "Firebase App Check",
            "Play Integrity",
            "Firestore",
            "Realtime Database",
            "Watch Party",
            "Danmaku",
            "VİP",
            "soyken://central-github-m3u",
            "WorkManager",
            "ETag",
            "SHA-256",
            "Smart Connect 2.0",
            "Cloudflare",
            "Google",
            "Quad9",
            "AdGuard",
            "Comodo",
            "OpenDNS",
            "SYSTEM DNS",
            "DoH",
            "DoT",
            "VPN",
            "ACTION_SENDTO",
            "İstek & Öneri",
            "Sorun Bildir",
            "otomatik hesap silme"
        )
        requiredTrTokens.forEach { token ->
            assertTrue("TR policy missing required token: $token", trFull.contains(token))
        }

        val requiredEnTokens = listOf(
            "Room",
            "Google Sign-In",
            "Firebase Authentication",
            "Google Play Billing",
            "Google Play Developer API",
            "RTDN",
            "Firebase App Check",
            "Play Integrity",
            "Firestore",
            "Realtime Database",
            "Watch Party",
            "Danmaku",
            "VİP",
            "soyken://central-github-m3u",
            "WorkManager",
            "ETag",
            "SHA-256",
            "Smart Connect 2.0",
            "Cloudflare",
            "Google",
            "Quad9",
            "AdGuard",
            "Comodo",
            "OpenDNS",
            "SYSTEM DNS",
            "DoH",
            "DoT",
            "VPN",
            "ACTION_SENDTO",
            "automated account deletion"
        )
        requiredEnTokens.forEach { token ->
            assertTrue("EN policy missing required token: $token", enFull.contains(token))
        }

        // Must NOT mention DNS providers that are NOT in SmartDnsProviderRegistry
        val actualProviderIds = SmartDnsProviderRegistry.allProviders.map { it.id.name }.toSet()
        assertEquals(
            setOf("SYSTEM", "CLOUDFLARE", "GOOGLE", "QUAD9", "ADGUARD", "COMODO", "OPENDNS"),
            actualProviderIds
        )
        listOf("Mullvad", "NextDNS", "ControlD", "Yandex").forEach { unapproved ->
            assertFalse("TR policy must not mention unapproved DNS provider: $unapproved", trFull.contains(unapproved))
            assertFalse("EN policy must not mention unapproved DNS provider: $unapproved", enFull.contains(unapproved))
        }
    }

    @Test
    fun htmlPrivacyPolicyMatchesInAppContentAndMeetsResponsiveAndZeroTrackerRequirements() {
        val htmlFile = resolveHtmlPolicyFile()
        val rawHtml = htmlFile.readText(Charsets.UTF_8)
        val decodedHtml = decodeHtmlEntities(rawHtml)

        // Mobile viewport & black/gold theme & language switcher
        assertTrue(rawHtml.contains("name=\"viewport\""))
        assertTrue(rawHtml.contains("width=device-width, initial-scale=1.0"))
        assertTrue(rawHtml.contains("@media (max-width: 640px)"))
        assertTrue(rawHtml.contains("#d4af37"))
        assertTrue(rawHtml.contains("setPolicyLanguage('tr')"))
        assertTrue(rawHtml.contains("setPolicyLanguage('en')"))
        assertTrue(rawHtml.contains("mailto:polazmaison@gmail.com"))

        // Zero analytics, ads, trackers, or external scripts/stylesheets
        assertFalse(rawHtml.contains("googletagmanager"))
        assertFalse(rawHtml.contains("google-analytics"))
        assertFalse(rawHtml.contains("gtag("))
        assertFalse(rawHtml.contains("googlesyndication"))
        assertFalse(rawHtml.contains("facebook.net"))
        assertFalse(rawHtml.contains("fonts.googleapis.com"))
        assertFalse(rawHtml.contains("<script src="))

        // Exact content parity for BOTH TR and EN documents against PrivacyPolicyContent
        listOf(PrivacyPolicyLanguage.TR, PrivacyPolicyLanguage.EN).forEach { lang ->
            val doc = PrivacyPolicyContent.getDocument(lang)
            assertTrue("HTML missing intro summary for ${lang.code}", decodedHtml.contains(doc.introSummary))
            assertTrue("HTML missing lastUpdatedDate for ${lang.code}", decodedHtml.contains(doc.lastUpdatedDate))
            doc.sections.forEach { section ->
                assertTrue(
                    "HTML missing section title '${section.title}' for ${lang.code}",
                    decodedHtml.contains(section.title)
                )
                section.paragraphs.forEach { p ->
                    assertTrue(
                        "HTML missing paragraph in ${section.id} (${lang.code})",
                        decodedHtml.contains(p)
                    )
                }
                section.bullets.forEach { b ->
                    assertTrue(
                        "HTML missing bullet in ${section.id} (${lang.code}): $b",
                        decodedHtml.contains(b)
                    )
                }
            }
        }
    }

    @Test
    fun privacyPolicyDialogOpensSwitchesLanguagesScrollsAndClosesOnMobileAndTv() {
        var dismissed = false

        composeTestRule.setContent {
            SoykenPlayTheme(themeMode = ThemeMode.DARK) {
                PrivacyPolicyDialog(
                    isOpen = true,
                    onDismiss = { dismissed = true },
                    initialLanguage = PrivacyPolicyLanguage.TR
                )
            }
        }
        composeTestRule.waitForIdle()

        // Opens in Turkish
        composeTestRule.onNodeWithTag("privacy_policy_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_title").assertTextContains("Gizlilik Politikası")
        composeTestRule.onNodeWithTag("privacy_policy_contact_email").assertTextContains("polazmaison@gmail.com")
        composeTestRule.onNodeWithTag("privacy_policy_section_local-data").assertIsDisplayed()

        // Scroll to the final section (Section 10) inside scrollable container
        composeTestRule.onNodeWithTag("privacy_policy_section_rights-contact")
            .performScrollTo()
            .assertIsDisplayed()

        // Switch to English via language toggle
        composeTestRule.onNodeWithTag("privacy_policy_lang_en").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("privacy_policy_title").assertTextContains("Privacy Policy")
        composeTestRule.onNodeWithTag("privacy_policy_section_local-data").assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_section_rights-contact")
            .performScrollTo()
            .assertIsDisplayed()

        // Switch back to Turkish
        composeTestRule.onNodeWithTag("privacy_policy_lang_tr").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("privacy_policy_title").assertTextContains("Gizlilik Politikası")

        // Close button invokes onDismiss
        composeTestRule.onNodeWithTag("close_privacy_policy_button").performClick()
        composeTestRule.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun smartMenuVipAndFeatureRequestInvariantsRemainIntact() {
        // Smart Menu keeps exact 4 accordion sections (no account deletion entry added)
        assertEquals(
            listOf("ÜYELİK", "LİSTE İŞLEMLERİ", "UYGULAMA AYARLARI", "DESTEK & BİLGİ"),
            SmartMenuSection.entries.map { it.title }
        )

        // Central M3U keeps VİP name, permanent source ID, and official RAW URL
        assertEquals("VİP", CentralM3uConfig.PLAYLIST_DISPLAY_NAME)
        assertEquals("soyken://central-github-m3u", CentralM3uConfig.PERMANENT_SOURCE_ID)
        assertEquals(
            "https://raw.githubusercontent.com/demirkayanazli36-netizen/soykenm.3u/main/V%C4%B0P.m3u",
            CentralM3uConfig.GITHUB_RAW_M3U_URL
        )

        // Feature Request keeps exact 5 request types
        assertEquals(
            listOf("Kanal isteği", "Film isteği", "Dizi isteği", "Özellik önerisi", "Diğer"),
            FeatureRequestType.entries.map { it.label }
        )
    }

    @Test
    @Config(sdk = [34], qualifiers = "en-rUS-land-television-xhdpi")
    fun privacyPolicyDialogRendersEnglishAndScrollsOnAndroidTvConfiguration() {
        var dismissed = false

        composeTestRule.setContent {
            SoykenPlayTheme(themeMode = ThemeMode.DARK) {
                PrivacyPolicyDialog(
                    isOpen = true,
                    onDismiss = { dismissed = true }
                )
            }
        }
        composeTestRule.waitForIdle()

        // Resolves English automatically from Android TV en-US Configuration
        composeTestRule.onNodeWithTag("privacy_policy_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_title").assertTextContains("Privacy Policy")
        composeTestRule.onNodeWithTag("privacy_policy_section_smart-connect")
            .performScrollTo()
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_close_icon").performClick()
        composeTestRule.waitForIdle()
        assertTrue(dismissed)
    }
}
