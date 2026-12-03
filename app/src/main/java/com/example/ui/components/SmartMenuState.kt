package com.example.ui.components

/**
 * Top-level collapsible sections of Soyken Smart Menu (Accordion Menu).
 * Order strictly matches the Soyken Play 40.0 specification.
 */
enum class SmartMenuSection(
    val title: String,
    val testTag: String
) {
    MEMBERSHIP("ÜYELİK", "smart_menu_section_membership"),
    PLAYLISTS("LİSTE İŞLEMLERİ", "smart_menu_section_playlists"),
    APP_SETTINGS("UYGULAMA AYARLARI", "smart_menu_section_app_settings"),
    SUPPORT_INFO("DESTEK & BİLGİ", "smart_menu_section_support_info")
}

/**
 * Pure state machine governing Soyken Smart Menu accordion behavior:
 * - Starts with ALL sections collapsed (`expandedSection == null`).
 * - Tapping a collapsed section expands it and automatically collapses any previously open section.
 * - Tapping the currently expanded section collapses it.
 * - Strictly at most ONE section can be expanded at any time.
 */
class SmartMenuAccordionState(
    initialExpanded: SmartMenuSection? = null
) {
    var expandedSection: SmartMenuSection? = initialExpanded
        private set

    fun isExpanded(section: SmartMenuSection): Boolean = expandedSection == section

    fun toggle(section: SmartMenuSection): SmartMenuSection? {
        expandedSection = if (expandedSection == section) null else section
        return expandedSection
    }

    fun collapseAll() {
        expandedSection = null
    }
}

object SmartMenuCopy {
    const val CENTRAL_M3U_TITLE = "Güncel M3U Listesini Yükle"
    const val CENTRAL_M3U_SUBTITLE_NOT_INSTALLED = "Tek dokunuşla güncel listeye eriş"
    const val CENTRAL_M3U_SUBTITLE_INSTALLED = "Liste eklendi • Otomatik güncelleme aktif"

    const val FEATURE_REQUEST_TITLE = "İstek & Öneri"
    const val FEATURE_REQUEST_SUBTITLE = "İsteklerinizi ve önerilerinizi bize iletin."

    fun resolveCentralM3uSubtitle(isInstalled: Boolean): String {
        return if (isInstalled) {
            CENTRAL_M3U_SUBTITLE_INSTALLED
        } else {
            CENTRAL_M3U_SUBTITLE_NOT_INSTALLED
        }
    }

    fun formatDynamicVersionFooter(versionName: String): String {
        val clean = versionName.trim().ifEmpty { "40.0" }
        return "Soyken Play v$clean"
    }
}
