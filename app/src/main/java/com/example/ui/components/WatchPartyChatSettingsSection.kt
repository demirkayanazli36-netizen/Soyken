package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.SoykenGold
import com.example.watchparty.DanmakuPosition
import com.example.watchparty.DanmakuSpeed
import com.example.watchparty.DanmakuTextSize
import com.example.watchparty.WatchPartyChatPreferences
import kotlin.math.roundToInt

/**
 * Reusable local settings editor for Watch Party chat & Danmaku preferences.
 * Embedded inside both [WatchPartyDialog] (Watch Party settings) and [WatchPartyChatPanel].
 */
@Composable
fun WatchPartyChatSettingsSection(
    preferences: WatchPartyChatPreferences,
    onUpdatePreferences: ((WatchPartyChatPreferences) -> WatchPartyChatPreferences) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("watch_party_chat_settings_section"),
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF151822),
        border = BorderStroke(1.dp, Color(0xFF2B2F42))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.wp_chat_settings_title),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = SoykenGold
            )

            // 1. Kayan mesaj bildirimleri: Açık / Kapalı
            SettingsToggleRow(
                label = stringResource(R.string.wp_setting_danmaku_enabled),
                subtitle = stringResource(R.string.wp_setting_danmaku_enabled_desc),
                checked = preferences.danmakuEnabled,
                onCheckedChange = { enabled ->
                    onUpdatePreferences { it.copy(danmakuEnabled = enabled) }
                },
                testTag = "wp_setting_danmaku_toggle"
            )

            HorizontalDivider(color = Color(0xFF262A3B))

            // 2. Okunmamış mesaj rozeti: Açık / Kapalı
            SettingsToggleRow(
                label = stringResource(R.string.wp_setting_unread_badge),
                subtitle = stringResource(R.string.wp_setting_unread_badge_desc),
                checked = preferences.unreadBadgeEnabled,
                onCheckedChange = { enabled ->
                    onUpdatePreferences { it.copy(unreadBadgeEnabled = enabled) }
                },
                testTag = "wp_setting_unread_badge_toggle"
            )

            if (preferences.danmakuEnabled) {
                HorizontalDivider(color = Color(0xFF262A3B))

                // 3. Mesaj kayma hızı: Yavaş / Normal / Hızlı
                SettingsChoiceRow(
                    title = stringResource(R.string.wp_setting_danmaku_speed),
                    options = DanmakuSpeed.entries,
                    selected = preferences.speed,
                    labelFor = { it.labelTr },
                    onSelect = { speed -> onUpdatePreferences { it.copy(speed = speed) } },
                    tagPrefix = "wp_setting_speed"
                )

                // 4. Yazı boyutu: Küçük / Normal / Büyük
                SettingsChoiceRow(
                    title = stringResource(R.string.wp_setting_danmaku_text_size),
                    options = DanmakuTextSize.entries,
                    selected = preferences.textSize,
                    labelFor = { it.labelTr },
                    onSelect = { size -> onUpdatePreferences { it.copy(textSize = size) } },
                    tagPrefix = "wp_setting_text_size"
                )

                // 5. Ekran konumu: Üst / Orta
                SettingsChoiceRow(
                    title = stringResource(R.string.wp_setting_danmaku_position),
                    options = DanmakuPosition.entries,
                    selected = preferences.position,
                    labelFor = { it.labelTr },
                    onSelect = { pos -> onUpdatePreferences { it.copy(position = pos) } },
                    tagPrefix = "wp_setting_position"
                )

                // 6. Mesaj şeffaflığı (35% - 100%)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.wp_setting_danmaku_opacity),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = Color(0xFFE4E6F0)
                        )
                        Text(
                            text = "%${(preferences.clampedOpacity * 100f).roundToInt()}",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = SoykenGold
                        )
                    }
                    Slider(
                        value = preferences.clampedOpacity,
                        onValueChange = { value ->
                            onUpdatePreferences { it.copy(opacity = value) }
                        },
                        valueRange = WatchPartyChatPreferences.MIN_OPACITY..WatchPartyChatPreferences.MAX_OPACITY,
                        steps = 12,
                        colors = SliderDefaults.colors(
                            thumbColor = SoykenGold,
                            activeTrackColor = SoykenGold,
                            inactiveTrackColor = Color(0xFF2D3145)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("wp_setting_opacity_slider")
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsToggleRow(
    label: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                color = Color(0xFFF5F5F7)
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                color = Color(0xFF9EA2B8)
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF14120B),
                checkedTrackColor = SoykenGold,
                uncheckedThumbColor = Color(0xFFB3B5C4),
                uncheckedTrackColor = Color(0xFF282C3E),
                uncheckedBorderColor = Color(0xFF3E435A)
            ),
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun <T> SettingsChoiceRow(
    title: String,
    options: List<T>,
    selected: T,
    labelFor: (T) -> String,
    onSelect: (T) -> Unit,
    tagPrefix: String
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = Color(0xFFE4E6F0)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            options.forEach { option ->
                val isSelected = option == selected
                val interactionSource = remember { MutableInteractionSource() }
                val isFocused by interactionSource.collectIsFocusedAsState()
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) SoykenGold.copy(alpha = 0.20f) else Color(0xFF1D2030),
                    border = BorderStroke(
                        width = if (isFocused) 2.dp else 1.dp,
                        color = when {
                            isFocused -> SoykenGold
                            isSelected -> SoykenGold.copy(alpha = 0.85f)
                            else -> Color(0xFF32364A)
                        }
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .focusable(interactionSource = interactionSource)
                        .clickable(interactionSource = interactionSource, indication = null) {
                            onSelect(option)
                        }
                        .testTag("${tagPrefix}_${labelFor(option).lowercase()}")
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = labelFor(option),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.Medium
                            ),
                            color = if (isSelected) SoykenGold else Color(0xFFD0D3E2),
                            maxLines = 1
                        )
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(2.dp))
    }
}
