package com.example

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.data.centralm3u.CentralM3uConfig
import com.example.ui.components.FeatureRequestType
import com.example.ui.components.PrivacyPolicyContent
import com.example.ui.components.PrivacyPolicyDialog
import com.example.ui.components.PrivacyPolicyLanguage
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

    private fun resolveWorkspaceFile(fileName: String): File {
        val candidates = listOf(
            File(fileName),
            File("../$fileName"),
            File(System.getProperty("user.dir").orEmpty(), fileName),
            File(System.getProperty("user.dir").orEmpty(), "../$fileName")
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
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
        assertEquals(
            PrivacyPolicyLanguage.TR,
            PrivacyPolicyContent.resolveDefaultLanguage(Locale.GERMAN)
        )
    }

    @Test
    fun simplifiedTurkishAndEnglishPoliciesExcludeVersionEmailAndDate() {
        val tr = PrivacyPolicyContent.getDocument(PrivacyPolicyLanguage.TR)
        val en = PrivacyPolicyContent.getDocument(PrivacyPolicyLanguage.EN)

        assertEquals(6, tr.sections.size)
        assertEquals(6, en.sections.size)
        assertEquals(tr.sections.map { it.id }, en.sections.map { it.id })

        val trFull = buildString {
            appendLine(tr.dialogTitle)
            appendLine(tr.heroTitle)
            appendLine(tr.introSummary)
            tr.sections.forEach { s ->
                appendLine(s.title)
                s.paragraphs.forEach(::appendLine)
                s.bullets.forEach(::appendLine)
            }
        }
        val enFull = buildString {
            appendLine(en.dialogTitle)
            appendLine(en.heroTitle)
            appendLine(en.introSummary)
            en.sections.forEach { s ->
                appendLine(s.title)
                s.paragraphs.forEach(::appendLine)
                s.bullets.forEach(::appendLine)
            }
        }

        // Must NOT contain version info, email address, or last updated date
        val forbiddenTokens = listOf(
            "40.0",
            "v40",
            "@",
            "mailto:",
            "polazmaison",
            "Son Güncelleme",
            "Last Updated",
            "2026",
            "kişisel verilerinizi toplamaz, saklamaz",
            "does not collect or store any personal data"
        )
        forbiddenTokens.forEach { forbidden ->
            assertFalse("TR policy must not contain '$forbidden'", trFull.contains(forbidden, ignoreCase = true))
            assertFalse("EN policy must not contain '$forbidden'", enFull.contains(forbidden, ignoreCase = true))
        }

        // Core real features accurately covered in concise form
        listOf("M3U", "Firebase", "Google Play", "Watch Party", "VİP", "Smart Connect", "HTTPS").forEach { token ->
            assertTrue("TR policy missing '$token'", trFull.contains(token))
            assertTrue("EN policy missing '$token'", enFull.contains(token))
        }
    }

    @Test
    fun htmlPrivacyPolicyMatchesInAppContentAndLegacyMarkdownIsRemoved() {
        val legacyMd = resolveWorkspaceFile("PRIVACY_POLICY.md")
        assertFalse("Legacy PRIVACY_POLICY.md should be deleted", legacyMd.exists())

        val htmlFile = resolveWorkspaceFile("privacy-policy.html")
        assertTrue("privacy-policy.html must exist", htmlFile.isFile)
        val rawHtml = htmlFile.readText(Charsets.UTF_8)
        val decodedHtml = decodeHtmlEntities(rawHtml)

        // Responsive, clean TR/EN toggle, no trackers
        assertTrue(rawHtml.contains("name=\"viewport\""))
        assertTrue(rawHtml.contains("width=device-width, initial-scale=1.0"))
        assertTrue(rawHtml.contains("setPolicyLanguage('tr')"))
        assertTrue(rawHtml.contains("setPolicyLanguage('en')"))
        assertFalse(rawHtml.contains("googletagmanager"))
        assertFalse(rawHtml.contains("google-analytics"))
        assertFalse(rawHtml.contains("<script src="))

        // Must NOT contain version info, email address, or last updated date
        listOf("40.0", "v40", "mailto:", "polazmaison", "Son Güncelleme", "Last Updated", "2026").forEach { forbidden ->
            assertFalse("HTML policy must not contain '$forbidden'", rawHtml.contains(forbidden, ignoreCase = true))
        }

        // Exact content parity for both TR and EN against PrivacyPolicyContent
        listOf(PrivacyPolicyLanguage.TR, PrivacyPolicyLanguage.EN).forEach { lang ->
            val doc = PrivacyPolicyContent.getDocument(lang)
            assertTrue("HTML missing intro summary for ${lang.code}", decodedHtml.contains(doc.introSummary))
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
                        "HTML missing bullet in ${section.id} (${lang.code})",
                        decodedHtml.contains(b)
                    )
                }
            }
        }
    }

    @Test
    fun privacyPolicyDialogOpensSwitchesLanguagesScrollsAndCloses() {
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

        // Opens in Turkish without date or email footer
        composeTestRule.onNodeWithTag("privacy_policy_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_title").assertTextContains("Gizlilik Politikası")
        composeTestRule.onNodeWithTag("privacy_policy_updated_date").assertDoesNotExist()
        composeTestRule.onNodeWithTag("privacy_policy_contact_email").assertDoesNotExist()
        composeTestRule.onNodeWithTag("privacy_policy_section_local-data").assertIsDisplayed()

        // Scroll to the final section (Section 6)
        composeTestRule.onNodeWithTag("privacy_policy_section_control-security")
            .performScrollTo()
            .assertIsDisplayed()

        // Switch to English
        composeTestRule.onNodeWithTag("privacy_policy_lang_en").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("privacy_policy_title").assertTextContains("Privacy Policy")
        composeTestRule.onNodeWithTag("privacy_policy_section_local-data").assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_section_control-security")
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
        assertEquals(
            listOf("ÜYELİK", "LİSTE İŞLEMLERİ", "UYGULAMA AYARLARI", "DESTEK & BİLGİ"),
            SmartMenuSection.entries.map { it.title }
        )
        assertEquals("VİP", CentralM3uConfig.PLAYLIST_DISPLAY_NAME)
        assertEquals("soyken://central-github-m3u", CentralM3uConfig.PERMANENT_SOURCE_ID)
        assertEquals(
            "https://raw.githubusercontent.com/demirkayanazli36-netizen/soykenm.3u/main/V%C4%B0P.m3u",
            CentralM3uConfig.GITHUB_RAW_M3U_URL
        )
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

        composeTestRule.onNodeWithTag("privacy_policy_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_title").assertTextContains("Privacy Policy")
        composeTestRule.onNodeWithTag("privacy_policy_section_network-m3u")
            .performScrollTo()
            .assertIsDisplayed()
        composeTestRule.onNodeWithTag("privacy_policy_close_icon").performClick()
        composeTestRule.waitForIdle()
        assertTrue(dismissed)
    }
}
