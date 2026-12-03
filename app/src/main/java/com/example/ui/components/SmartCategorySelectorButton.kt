package com.example.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Category
import androidx.compose.material.icons.rounded.ChildCare
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Newspaper
import androidx.compose.material.icons.rounded.SportsSoccer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.category.SmartCategoryFilter
import com.example.data.category.SmartCategoryIconType
import com.example.data.category.SmartCategoryPanelState
import com.example.ui.theme.SoykenGold
import com.example.ui.tv.soykenTvFocus

/**
 * Main-screen Soyken Smart Category selector button.
 *
 * Replaces the legacy horizontal scrollable category chip bar completely with a single,
 * compact, black-and-gold Material 3 selector displaying:
 * - Left: modern category/semantic icon
 * - Top line: "Kategoriler" label
 * - Bottom line: active category name (overflow protected with ellipsis)
 * - Right: optional clear-filter action (when filtered) + downward dropdown chevron
 */
@Composable
fun SmartCategorySelectorButton(
    state: SmartCategoryPanelState,
    onOpenPanel: () -> Unit,
    onClearFilter: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val shape = RoundedCornerShape(14.dp)
    val chevronRotation by animateFloatAsState(
        targetValue = if (state.isOpen) 180f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "smart_category_chevron"
    )
    val leadingIcon = resolveSelectorLeadingIcon(state)
    val borderColor = if (state.isFilterActive || state.isOpen) {
        SoykenGold.copy(alpha = 0.78f)
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.85f)
    }
    val containerColor = if (state.isFilterActive) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val titleText = stringResource(R.string.smart_category_title)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Surface(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 56.dp)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .clip(shape)
                .border(width = if (state.isFilterActive) 1.25.dp else 1.dp, color = borderColor, shape = shape)
                .soykenTvFocus(shape, scaleOnFocus = 1.015f)
                .clickable(role = Role.Button, onClick = onOpenPanel)
                .semantics {
                    contentDescription = "$titleText: ${state.selectedDisplayLabel}"
                }
                .testTag("smart_category_selector_button"),
            shape = shape,
            color = containerColor,
            tonalElevation = 0.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left modern category icon badge
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(SoykenGold.copy(alpha = if (state.isFilterActive) 0.22f else 0.14f))
                        .border(
                            width = 1.dp,
                            color = SoykenGold.copy(alpha = if (state.isFilterActive) 0.55f else 0.30f),
                            shape = RoundedCornerShape(10.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = leadingIcon,
                        contentDescription = null,
                        tint = SoykenGold,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                // Top "Kategoriler" label + Bottom active category name with overflow protection
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = titleText,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = if (state.isFilterActive) {
                                SoykenGold
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (state.totalCategoryCount > 0) {
                            Text(
                                text = "• ${state.totalCategoryCount}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    Text(
                        text = state.selectedDisplayLabel,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontWeight = FontWeight.Bold
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("smart_category_active_label")
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                // Right downward dropdown icon
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = SoykenGold,
                    modifier = Modifier
                        .size(24.dp)
                        .rotate(chevronRotation)
                )
            }
        }

        // Dedicated clear-filter action to immediately return to all content ("Tüm içerikler")
        if (state.isFilterActive) {
            IconButton(
                onClick = onClearFilter,
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(
                        width = 1.dp,
                        color = SoykenGold.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    .soykenTvFocus(RoundedCornerShape(14.dp), scaleOnFocus = 1.05f)
                    .testTag("smart_category_clear_filter_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.smart_category_clear_filter),
                    tint = SoykenGold,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

private fun resolveSelectorLeadingIcon(state: SmartCategoryPanelState): ImageVector {
    return when (state.selectedFilterId) {
        SmartCategoryFilter.ALL_ID -> Icons.Rounded.Category
        SmartCategoryFilter.FAVORITES_ID -> Icons.Rounded.Favorite
        SmartCategoryFilter.RECENTLY_WATCHED_ID -> Icons.Rounded.History
        else -> smartCategoryIconForType(state.selectedIconType ?: SmartCategoryIconType.DEFAULT_FOLDER)
    }
}

internal fun smartCategoryIconForType(type: SmartCategoryIconType): ImageVector = when (type) {
    SmartCategoryIconType.SPORTS -> Icons.Rounded.SportsSoccer
    SmartCategoryIconType.MUSIC -> Icons.Rounded.MusicNote
    SmartCategoryIconType.CINEMA -> Icons.Rounded.Movie
    SmartCategoryIconType.DOCUMENTARY -> Icons.Rounded.MenuBook
    SmartCategoryIconType.NEWS -> Icons.Rounded.Newspaper
    SmartCategoryIconType.KIDS -> Icons.Rounded.ChildCare
    SmartCategoryIconType.DEFAULT_FOLDER -> Icons.Rounded.Folder
}
