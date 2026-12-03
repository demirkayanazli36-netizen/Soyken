package com.example.ui.components

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BuildConfig
import com.example.R
import com.example.data.model.Playlist
import com.example.ui.theme.SoykenGold
import com.example.ui.theme.ThemeMode
import com.example.ui.tv.soykenTvFocus

const val PLAY_STORE_UPDATE_URL =
    "https://play.google.com/store/apps/details?id=com.aistudio.soykenplay.txvqen"

fun openPlayStoreUpdatePage(context: Context): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PLAY_STORE_UPDATE_URL)).apply {
        if (context !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

@Composable
fun SoykenHeader(
    activePlaylist: Playlist?,
    searchQuery: String,
    themeMode: ThemeMode,
    onSearchChange: (String) -> Unit,
    onThemeToggle: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenPlaylists: () -> Unit,
    isCentralM3uInstalled: Boolean = false,
    onLoadCentralM3u: () -> Unit = {},
    isNotificationsEnabled: Boolean = true,
    onNotificationsEnabledChange: (Boolean) -> Unit = {},
    isBackgroundPlayEnabled: Boolean = false,
    onBackgroundPlayChange: (Boolean) -> Unit = {},
    isTurboStreamEnabled: Boolean = false,
    onTurboStreamChange: (Boolean) -> Unit = {},
    isPremium: Boolean = false,
    onOpenPremium: () -> Unit = {},
    onOpenWatchParty: () -> Unit = {},
    onOpenPrivacyPolicy: () -> Unit = {},
    onOpenReportIssue: () -> Unit = {},
    onOpenFeatureRequest: () -> Unit = {},
    onOpenUpdateApp: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var isMenuExpanded by remember { mutableStateOf(false) }
    val accordionController = remember { SmartMenuAccordionState() }
    var expandedSection by remember { mutableStateOf<SmartMenuSection?>(null) }
    val menuTriggerFocusRequester = remember { FocusRequester() }

    fun closeMenu(restoreFocus: Boolean = true) {
        isMenuExpanded = false
        accordionController.collapseAll()
        expandedSection = null
        if (restoreFocus) {
            runCatching { menuTriggerFocusRequester.requestFocus() }
        }
    }

    fun openMenu() {
        accordionController.collapseAll()
        expandedSection = null
        isMenuExpanded = true
    }

    val themeLabel = when (themeMode) {
        ThemeMode.DARK -> "Karanlık Mod"
        ThemeMode.LIGHT -> "Aydınlık Mod"
        ThemeMode.SYSTEM -> "Sistem Teması"
    }
    val themeIcon = when (themeMode) {
        ThemeMode.DARK -> Icons.Default.DarkMode
        ThemeMode.LIGHT -> Icons.Default.LightMode
        ThemeMode.SYSTEM -> Icons.Default.BrightnessAuto
    }

    val neutralSwitchColors = SwitchDefaults.colors(
        checkedThumbColor = MaterialTheme.colorScheme.surface,
        checkedTrackColor = SoykenGold.copy(alpha = 0.88f),
        checkedBorderColor = SoykenGold.copy(alpha = 0.88f),
        uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
        uncheckedTrackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
        uncheckedBorderColor = MaterialTheme.colorScheme.outline
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Top Branding + Top-Right Soyken Smart Menu Trigger
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // Logo & Title
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(RoundedCornerShape(8.dp))
                    .soykenTvFocus(RoundedCornerShape(8.dp))
                    .clickable { onOpenPlaylists() }
                    .padding(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                        .shadow(4.dp, RoundedCornerShape(10.dp))
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_soyken_logo),
                        contentDescription = "Soyken Play Logo",
                        modifier = Modifier.size(44.dp)
                    )
                }

                Spacer(modifier = Modifier.width(10.dp))

                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "SOYKEN",
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 1.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "PLAY",
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 1.sp
                            ),
                            color = SoykenGold
                        )
                    }

                    // Active playlist indicator
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(SoykenGold.copy(alpha = 0.85f))
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = activePlaylist?.name ?: "Liste seçilmedi",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            val triggerContainerColor by animateColorAsState(
                targetValue = if (isMenuExpanded) {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                },
                animationSpec = tween(durationMillis = 180),
                label = "menuTriggerBg"
            )
            val triggerBorderColor by animateColorAsState(
                targetValue = if (isMenuExpanded) {
                    SoykenGold.copy(alpha = 0.7f)
                } else {
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)
                },
                animationSpec = tween(durationMillis = 180),
                label = "menuTriggerBorder"
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Compact Gold Premium Pill (always accessible on Phone & Android TV)
                val premiumChipShape = RoundedCornerShape(12.dp)
                Row(
                    modifier = Modifier
                        .height(42.dp)
                        .clip(premiumChipShape)
                        .background(
                            if (isPremium) SoykenGold.copy(alpha = 0.2f)
                            else SoykenGold.copy(alpha = 0.14f)
                        )
                        .border(
                            width = 1.dp,
                            color = SoykenGold.copy(alpha = if (isPremium) 0.9f else 0.6f),
                            shape = premiumChipShape
                        )
                        .soykenTvFocus(premiumChipShape)
                        .clickable(role = Role.Button) { onOpenPremium() }
                        .padding(horizontal = 10.dp)
                        .testTag("header_premium_button"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.WorkspacePremium,
                        contentDescription = "Soyken Premium",
                        tint = SoykenGold,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (isPremium) "PRO" else "Premium",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.ExtraBold
                        ),
                        color = SoykenGold
                    )
                }

                Box(contentAlignment = Alignment.TopEnd) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .focusRequester(menuTriggerFocusRequester)
                            .soykenTvFocus(RoundedCornerShape(14.dp))
                            .clickable(role = Role.Button) {
                                if (isMenuExpanded) closeMenu(restoreFocus = false) else openMenu()
                            }
                            .semantics { contentDescription = "Ayarlar ve Menü" }
                            .testTag("top_right_settings_menu_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(13.dp))
                                .background(triggerContainerColor)
                                .border(
                                    width = 1.dp,
                                    color = triggerBorderColor,
                                    shape = RoundedCornerShape(13.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Crossfade(
                                targetState = isMenuExpanded,
                                animationSpec = tween(durationMillis = 180),
                                label = "menuTriggerIcon"
                            ) { expanded ->
                                Icon(
                                    imageVector = if (expanded) Icons.Rounded.Close else Icons.Rounded.Tune,
                                    contentDescription = null,
                                    tint = if (expanded) SoykenGold else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }

                    // Soyken Smart Menu — Compact Animated Accordion Dropdown
                    DropdownMenu(
                        expanded = isMenuExpanded,
                        onDismissRequest = { closeMenu(restoreFocus = true) },
                        offset = DpOffset(x = 0.dp, y = 6.dp),
                        shape = RoundedCornerShape(18.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        tonalElevation = 0.dp,
                        shadowElevation = 16.dp,
                        border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.32f)),
                        modifier = Modifier
                            .widthIn(min = 296.dp, max = 336.dp)
                            .testTag("top_right_dropdown_menu")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 500.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // 1. ÜYELİK
                            SmartMenuAccordionSection(
                                section = SmartMenuSection.MEMBERSHIP,
                                isExpanded = expandedSection == SmartMenuSection.MEMBERSHIP,
                                onToggle = {
                                    expandedSection = accordionController.toggle(SmartMenuSection.MEMBERSHIP)
                                }
                            ) {
                                SmartMenuItemRow(
                                    title = if (isPremium) "Soyken Premium Aktif" else "Soyken Premium",
                                    subtitle = if (isPremium) {
                                        "4K Ultra HD, Turbo ve tüm özellikler açık"
                                    } else {
                                        "4K Ultra HD, Turbo bağlantı, sınırsız liste & PiP"
                                    },
                                    titleColor = SoykenGold,
                                    icon = Icons.Default.WorkspacePremium,
                                    isGoldAccent = true,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onOpenPremium()
                                    },
                                    testTag = "menu_premium_button"
                                )

                                SmartMenuItemRow(
                                    title = "Birlikte İzle (Watch Party)",
                                    subtitle = if (isPremium) {
                                        "Oda kur veya davet koduyla katıl"
                                    } else {
                                        "Davet koduyla ücretsiz katıl • Oda kurma PRO"
                                    },
                                    icon = Icons.Default.Groups,
                                    isGoldAccent = true,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onOpenWatchParty()
                                    },
                                    testTag = "menu_watch_party_button"
                                )
                            }

                            // 2. LİSTE İŞLEMLERİ
                            SmartMenuAccordionSection(
                                section = SmartMenuSection.PLAYLISTS,
                                isExpanded = expandedSection == SmartMenuSection.PLAYLISTS,
                                onToggle = {
                                    expandedSection = accordionController.toggle(SmartMenuSection.PLAYLISTS)
                                }
                            ) {
                                SmartMenuItemRow(
                                    title = "M3U / Liste Ekle",
                                    subtitle = "URL, dosya veya metin ile yeni liste ekle",
                                    icon = Icons.Default.Add,
                                    isGoldAccent = true,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onOpenImport()
                                    },
                                    testTag = "add_playlist_button"
                                )

                                SmartMenuItemRow(
                                    title = "Oynatma Listelerim",
                                    subtitle = activePlaylist?.name ?: "Liste seçilmedi",
                                    icon = Icons.AutoMirrored.Filled.PlaylistPlay,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onOpenPlaylists()
                                    },
                                    testTag = "playlists_button"
                                )

                                SmartMenuItemRow(
                                    title = SmartMenuCopy.CENTRAL_M3U_TITLE,
                                    subtitle = SmartMenuCopy.resolveCentralM3uSubtitle(isCentralM3uInstalled),
                                    icon = Icons.Default.CloudDownload,
                                    iconTint = SoykenGold,
                                    isGoldAccent = true,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onLoadCentralM3u()
                                    },
                                    testTag = "load_central_m3u_button"
                                )
                            }

                            // 3. UYGULAMA AYARLARI
                            SmartMenuAccordionSection(
                                section = SmartMenuSection.APP_SETTINGS,
                                isExpanded = expandedSection == SmartMenuSection.APP_SETTINGS,
                                onToggle = {
                                    expandedSection = accordionController.toggle(SmartMenuSection.APP_SETTINGS)
                                }
                            ) {
                                SmartMenuItemRow(
                                    title = "Karanlık Mod / Tema",
                                    subtitle = themeLabel,
                                    icon = themeIcon,
                                    trailing = {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.75f))
                                                .border(
                                                    width = 1.dp,
                                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.8f),
                                                    shape = RoundedCornerShape(8.dp)
                                                )
                                                .padding(horizontal = 9.dp, vertical = 4.dp)
                                        ) {
                                            Text(
                                                text = when (themeMode) {
                                                    ThemeMode.DARK -> "Koyu"
                                                    ThemeMode.LIGHT -> "Açık"
                                                    ThemeMode.SYSTEM -> "Oto"
                                                },
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontWeight = FontWeight.SemiBold
                                                ),
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    },
                                    onClick = { onThemeToggle() },
                                    testTag = "theme_toggle_button"
                                )

                                SmartMenuItemRow(
                                    title = "Bildirim Ayarı",
                                    subtitle = if (isNotificationsEnabled) {
                                        "Yayın hatırlatıcıları açık"
                                    } else {
                                        "Yayın hatırlatıcıları kapalı"
                                    },
                                    icon = if (isNotificationsEnabled) {
                                        Icons.Default.NotificationsActive
                                    } else {
                                        Icons.Default.NotificationsOff
                                    },
                                    trailing = {
                                        Switch(
                                            checked = isNotificationsEnabled,
                                            onCheckedChange = { onNotificationsEnabledChange(it) },
                                            modifier = Modifier.scale(0.76f),
                                            colors = neutralSwitchColors
                                        )
                                    },
                                    onClick = { onNotificationsEnabledChange(!isNotificationsEnabled) },
                                    testTag = "notification_button"
                                )

                                SmartMenuItemRow(
                                    title = "Arka Planda Mini Oynatma",
                                    subtitle = when {
                                        !isPremium -> "Premium özellik • Mini pencere & PiP"
                                        isBackgroundPlayEnabled -> "PiP penceresi aktif"
                                        else -> "PiP penceresi kapalı"
                                    },
                                    showProBadge = !isPremium,
                                    icon = Icons.Default.PictureInPictureAlt,
                                    trailing = {
                                        Switch(
                                            checked = isBackgroundPlayEnabled,
                                            onCheckedChange = { onBackgroundPlayChange(it) },
                                            modifier = Modifier.scale(0.76f),
                                            colors = neutralSwitchColors
                                        )
                                    },
                                    onClick = { onBackgroundPlayChange(!isBackgroundPlayEnabled) },
                                    testTag = "background_play_menu_item"
                                )

                                SmartMenuItemRow(
                                    title = "Turbo Hızlı Bağlantı",
                                    subtitle = when {
                                        !isPremium -> "Premium özellik • 200 MB önbellek & Turbo"
                                        isTurboStreamEnabled -> "Anında açılış & donma önleyici açık"
                                        else -> "Standart akış tamponu aktif"
                                    },
                                    showProBadge = !isPremium,
                                    icon = Icons.Default.Bolt,
                                    trailing = {
                                        Switch(
                                            checked = isTurboStreamEnabled,
                                            onCheckedChange = { onTurboStreamChange(it) },
                                            modifier = Modifier.scale(0.76f),
                                            colors = neutralSwitchColors
                                        )
                                    },
                                    onClick = { onTurboStreamChange(!isTurboStreamEnabled) },
                                    testTag = "turbo_stream_menu_item"
                                )
                            }

                            // 4. DESTEK & BİLGİ
                            SmartMenuAccordionSection(
                                section = SmartMenuSection.SUPPORT_INFO,
                                isExpanded = expandedSection == SmartMenuSection.SUPPORT_INFO,
                                onToggle = {
                                    expandedSection = accordionController.toggle(SmartMenuSection.SUPPORT_INFO)
                                }
                            ) {
                                SmartMenuItemRow(
                                    title = "Uygulamayı Güncelle",
                                    subtitle = "Google Play üzerinden son sürümü indir",
                                    icon = Icons.Default.SystemUpdateAlt,
                                    trailing = {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        if (onOpenUpdateApp != null) {
                                            onOpenUpdateApp()
                                        } else {
                                            openPlayStoreUpdatePage(context)
                                        }
                                    },
                                    testTag = "update_app_button"
                                )

                                SmartMenuItemRow(
                                    title = "Sorun Bildir",
                                    subtitle = "Kopya yayın veya akış hatası bildir",
                                    icon = Icons.Outlined.Flag,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onOpenReportIssue()
                                    },
                                    testTag = "header_report_issue_button"
                                )

                                SmartMenuItemRow(
                                    title = SmartMenuCopy.FEATURE_REQUEST_TITLE,
                                    subtitle = SmartMenuCopy.FEATURE_REQUEST_SUBTITLE,
                                    icon = Icons.Outlined.Lightbulb,
                                    iconTint = SoykenGold,
                                    isGoldAccent = true,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onOpenFeatureRequest()
                                    },
                                    testTag = "feature_request_menu_item"
                                )

                                SmartMenuItemRow(
                                    title = "Gizlilik Politikası",
                                    subtitle = "Veri güvenliği ve kullanım ilkeleri",
                                    icon = Icons.Default.Shield,
                                    onClick = {
                                        closeMenu(restoreFocus = false)
                                        onOpenPrivacyPolicy()
                                    },
                                    testTag = "privacy_policy_button"
                                )
                            }

                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                            )

                            // Dynamic App Version Footer
                            Text(
                                text = SmartMenuCopy.formatDynamicVersionFooter(BuildConfig.VERSION_NAME),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.4.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .testTag("smart_menu_version_footer")
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Flexible & Punctuation-Insensitive Search Bar
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("channel_search_bar"),
            placeholder = {
                Text(
                    text = "Kanal veya film ara (isim, numara veya tür)...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "Ara",
                    tint = if (searchQuery.isNotBlank()) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(
                        onClick = { onSearchChange("") },
                        modifier = Modifier.testTag("clear_search_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Aramayı Temizle",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            } else {
                null
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = SoykenGold.copy(alpha = 0.75f),
                unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.65f),
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
            )
        )
    }
}

@Composable
private fun SmartMenuAccordionSection(
    section: SmartMenuSection,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val headerShape = RoundedCornerShape(12.dp)
    val headerBg by animateColorAsState(
        targetValue = if (isExpanded) {
            SoykenGold.copy(alpha = 0.13f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
        },
        animationSpec = tween(durationMillis = 180),
        label = "accordionHeaderBg_${section.name}"
    )
    val headerBorder by animateColorAsState(
        targetValue = if (isExpanded) {
            SoykenGold.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
        },
        animationSpec = tween(durationMillis = 180),
        label = "accordionHeaderBorder_${section.name}"
    )

    Column(
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(headerShape)
                .background(headerBg)
                .border(1.dp, headerBorder, headerShape)
                .soykenTvFocus(headerShape)
                .clickable(role = Role.Button) { onToggle() }
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag(section.testTag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(
                            if (isExpanded) SoykenGold else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                        )
                )
                Text(
                    text = section.title,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.8.sp
                    ),
                    color = if (isExpanded) SoykenGold else MaterialTheme.colorScheme.onSurface
                )
            }

            Icon(
                imageVector = if (isExpanded) {
                    Icons.Default.KeyboardArrowUp
                } else {
                    Icons.Default.KeyboardArrowDown
                },
                contentDescription = if (isExpanded) "${section.title} kapat" else "${section.title} aç",
                tint = if (isExpanded) SoykenGold else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }

        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically(animationSpec = tween(durationMillis = 200)) +
                fadeIn(animationSpec = tween(durationMillis = 180)),
            exit = shrinkVertically(animationSpec = tween(durationMillis = 180)) +
                fadeOut(animationSpec = tween(durationMillis = 140))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 4.dp, start = 4.dp, end = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                content = content
            )
        }
    }
}

@Composable
private fun SmartMenuItemRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    onClick: () -> Unit,
    testTag: String,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    isGoldAccent: Boolean = false,
    showProBadge: Boolean = false,
    trailing: (@Composable () -> Unit)? = null
) {
    val itemShape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clip(itemShape)
            .soykenTvFocus(itemShape)
            .clickable(role = Role.Button) { onClick() }
            .padding(horizontal = 8.dp, vertical = 7.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MenuIconBadge(
            icon = icon,
            iconTint = iconTint,
            isSubtleBrandAccent = isGoldAccent
        )

        Spacer(modifier = Modifier.width(10.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = titleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (showProBadge) {
                    Spacer(modifier = Modifier.width(6.dp))
                    ProMiniPill()
                }
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (trailing != null) {
            Spacer(modifier = Modifier.width(8.dp))
            trailing()
        }
    }
}

@Composable
private fun MenuIconBadge(
    icon: ImageVector,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    isSubtleBrandAccent: Boolean = false
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (isSubtleBrandAccent) {
                    SoykenGold.copy(alpha = 0.16f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f)
                }
            )
            .border(
                width = 1.dp,
                color = if (isSubtleBrandAccent) {
                    SoykenGold.copy(alpha = 0.4f)
                } else {
                    MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)
                },
                shape = RoundedCornerShape(10.dp)
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun ProMiniPill() {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(5.dp))
            .background(SoykenGold.copy(alpha = 0.2f))
            .border(0.8.dp, SoykenGold.copy(alpha = 0.75f), RoundedCornerShape(5.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp)
    ) {
        Text(
            text = "PRO",
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 9.sp,
                fontWeight = FontWeight.ExtraBold
            ),
            color = SoykenGold
        )
    }
}
