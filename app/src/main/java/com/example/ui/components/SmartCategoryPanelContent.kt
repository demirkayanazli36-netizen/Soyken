package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.category.SmartCategoryFilter
import com.example.data.category.SmartCategoryItem
import com.example.data.category.SmartCategoryPanelState
import com.example.data.category.SmartCategorySortOption
import com.example.ui.theme.SoykenGold
import com.example.ui.tv.soykenTvFocus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shared inner body of the Soyken Smart Category panel (used by both Mobile ModalBottomSheet
 * and Android TV / Wide Landscape left drawer).
 *
 * Section order:
 * 1. Header ("Kategoriler" + Close button)
 * 2. Sticky category search input (searches category names ONLY)
 * 3. Quick Access (Tüm içerikler, Favorilerim, Son izlenenler)
 * 4. Pinned categories (starred)
 * 5. Recently used categories (max 5 + clear)
 * 6. Sort options (Original, A–Z, Z–A, Most items, Fewest items)
 * 7. Vertical scrollable list of all categories with stable LazyColumn keys
 */
@Composable
internal fun SmartCategoryPanelContent(
    state: SmartCategoryPanelState,
    isTvOrDrawer: Boolean,
    onDismiss: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSelectCategory: (String) -> Unit,
    onTogglePin: (String) -> Unit,
    onClearRecents: () -> Unit,
    onSelectSort: (SmartCategorySortOption) -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val activeItemFocusRequester = remember { FocusRequester() }
    val searchFieldFocusRequester = remember { FocusRequester() }
    val isSearching = state.searchQuery.isNotBlank()

    // On open in TV/drawer mode, scroll to and focus the currently active category
    LaunchedEffect(state.isOpen, isTvOrDrawer) {
        if (state.isOpen && isTvOrDrawer) {
            val targetIndex = computeInitialScrollIndex(state)
            if (targetIndex > 0) {
                runCatching { listState.scrollToItem(targetIndex) }
            }
            delay(80L)
            runCatching { activeItemFocusRequester.requestFocus() }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("smart_category_panel_content")
    ) {
        // 1. Header: "Kategoriler" + Close Button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.smart_category_title),
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.ExtraBold
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            if (state.totalCategoryCount > 0) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = SoykenGold.copy(alpha = 0.16f),
                    tonalElevation = 0.dp
                ) {
                    Text(
                        text = "${state.totalCategoryCount}",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Bold
                        ),
                        color = SoykenGold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
            }

            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(48.dp)
                    .soykenTvFocus(CircleShape, scaleOnFocus = 1.06f)
                    .testTag("smart_category_close_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.smart_category_close),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 2. Sticky Category Search Input (searches category names ONLY)
        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearchQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .focusRequester(searchFieldFocusRequester)
                .soykenTvFocus(RoundedCornerShape(14.dp), scaleOnFocus = 1.01f, addFocusable = false)
                .testTag("smart_category_search_input"),
            placeholder = {
                Text(
                    text = stringResource(R.string.smart_category_search_placeholder),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = SoykenGold
                )
            },
            trailingIcon = {
                if (state.searchQuery.isNotEmpty()) {
                    IconButton(
                        onClick = { onSearchQueryChange("") },
                        modifier = Modifier
                            .size(48.dp)
                            .soykenTvFocus(CircleShape, scaleOnFocus = 1.06f)
                            .testTag("smart_category_search_clear")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.smart_category_search_clear),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = { keyboardController?.hide() }
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = SoykenGold,
                unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.85f),
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                cursorColor = SoykenGold
            )
        )

        HorizontalDivider(
            modifier = Modifier.padding(top = 4.dp),
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
        )

        // Scrollable Body with stable keys (zero per-recomposition count calculation)
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("smart_category_list"),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 10.dp,
                bottom = 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!isSearching) {
                // 3. Quick Access Section
                item(key = "section_quick_access") {
                    SmartCategorySectionHeader(
                        title = stringResource(R.string.smart_category_quick_access)
                    )
                }

                item(key = "quick_all") {
                    val isSelected = state.selectedFilterId == SmartCategoryFilter.ALL_ID
                    QuickAccessRow(
                        title = stringResource(R.string.smart_category_all_content),
                        count = state.quickAccess.allCount,
                        icon = Icons.Rounded.Apps,
                        isSelected = isSelected,
                        onClick = { onSelectCategory(SmartCategoryFilter.ALL_ID) },
                        focusRequester = if (isSelected) activeItemFocusRequester else null,
                        modifier = Modifier.testTag("smart_category_quick_all")
                    )
                }

                item(key = "quick_favorites") {
                    val isSelected = state.selectedFilterId == SmartCategoryFilter.FAVORITES_ID
                    QuickAccessRow(
                        title = stringResource(R.string.smart_category_favorites),
                        count = state.quickAccess.favoritesCount,
                        icon = Icons.Rounded.Favorite,
                        isSelected = isSelected,
                        onClick = { onSelectCategory(SmartCategoryFilter.FAVORITES_ID) },
                        focusRequester = if (isSelected) activeItemFocusRequester else null,
                        modifier = Modifier.testTag("smart_category_quick_favorites")
                    )
                }

                item(key = "quick_recently_watched") {
                    val isSelected = state.selectedFilterId == SmartCategoryFilter.RECENTLY_WATCHED_ID
                    QuickAccessRow(
                        title = stringResource(R.string.smart_category_recently_watched),
                        count = state.quickAccess.recentlyWatchedCount,
                        icon = Icons.Rounded.History,
                        isSelected = isSelected,
                        onClick = { onSelectCategory(SmartCategoryFilter.RECENTLY_WATCHED_ID) },
                        focusRequester = if (isSelected) activeItemFocusRequester else null,
                        modifier = Modifier.testTag("smart_category_quick_recent_watched")
                    )
                }

                // 4. Pinned Categories Section
                if (state.pinnedCategories.isNotEmpty()) {
                    item(key = "section_pinned") {
                        SmartCategorySectionHeader(
                            title = stringResource(R.string.smart_category_pinned_section),
                            leadingIcon = Icons.Rounded.PushPin,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                    itemsIndexed(
                        items = state.pinnedCategories,
                        key = { _, item -> "pinned_${item.id}" }
                    ) { _, item ->
                        SmartCategoryRow(
                            item = item,
                            isSelected = state.selectedFilterId == item.id,
                            isPinned = true,
                            onSelect = { onSelectCategory(item.id) },
                            onTogglePin = { onTogglePin(item.id) }
                        )
                    }
                }

                // 5. Recently Used Categories Section (max 5 + Clear button)
                if (state.recentCategories.isNotEmpty()) {
                    item(key = "section_recent") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            SmartCategorySectionHeader(
                                title = stringResource(R.string.smart_category_recent_section),
                                leadingIcon = Icons.Rounded.History,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = onClearRecents,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 40.dp)
                                    .soykenTvFocus(RoundedCornerShape(10.dp), scaleOnFocus = 1.04f)
                                    .testTag("smart_category_clear_recents")
                            ) {
                                Text(
                                    text = stringResource(R.string.smart_category_clear_recent),
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                    color = SoykenGold
                                )
                            }
                        }
                    }
                    itemsIndexed(
                        items = state.recentCategories,
                        key = { _, item -> "recent_${item.id}" }
                    ) { _, item ->
                        SmartCategoryRow(
                            item = item,
                            isSelected = state.selectedFilterId == item.id,
                            isPinned = item.id in state.pinnedIds,
                            onSelect = { onSelectCategory(item.id) },
                            onTogglePin = { onTogglePin(item.id) }
                        )
                    }
                }
            }

            // 6. Sort Options Section
            item(key = "section_sort") {
                Column(modifier = Modifier.padding(top = if (isSearching) 0.dp else 6.dp)) {
                    SmartCategorySectionHeader(
                        title = stringResource(R.string.smart_category_sort_section)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    SortOptionsRow(
                        activeSort = state.sortOption,
                        onSelectSort = onSelectSort
                    )
                }
            }

            // 7. All Categories / Search Results Header
            item(key = "section_all_categories") {
                SmartCategorySectionHeader(
                    title = if (isSearching) {
                        "${stringResource(R.string.smart_category_search_results)} (${state.displayedCategories.size})"
                    } else {
                        "${stringResource(R.string.smart_category_all_section)} (${state.displayedCategories.size})"
                    },
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            if (state.displayedCategories.isEmpty()) {
                item(key = "empty_search_state") {
                    SmartCategoryEmptySearchCard(
                        isSearching = isSearching,
                        onClearSearch = { onSearchQueryChange("") }
                    )
                }
            } else {
                val baseListOffset = computeAllSectionStartIndex(state)
                itemsIndexed(
                    items = state.displayedCategories,
                    key = { _, item -> if (isSearching) "search_${item.id}" else "all_${item.id}" }
                ) { index, item ->
                    val isSelected = state.selectedFilterId == item.id
                    SmartCategoryRow(
                        item = item,
                        isSelected = isSelected,
                        isPinned = item.id in state.pinnedIds,
                        onSelect = { onSelectCategory(item.id) },
                        onTogglePin = { onTogglePin(item.id) },
                        focusRequester = if (!isSearching && isSelected) activeItemFocusRequester else null,
                        onFocused = {
                            if (isTvOrDrawer) {
                                val absoluteIndex = baseListOffset + index
                                coroutineScope.launch {
                                    val visible = listState.layoutInfo.visibleItemsInfo
                                    val alreadyVisible = visible.any { it.index == absoluteIndex }
                                    if (!alreadyVisible) {
                                        listState.animateScrollToItem(absoluteIndex)
                                    }
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

private fun computeAllSectionStartIndex(state: SmartCategoryPanelState): Int {
    if (state.searchQuery.isNotBlank()) return 2 // sort + header
    var idx = 4 // quick header + 3 quick items
    if (state.pinnedCategories.isNotEmpty()) {
        idx += 1 + state.pinnedCategories.size
    }
    if (state.recentCategories.isNotEmpty()) {
        idx += 1 + state.recentCategories.size
    }
    idx += 2 // sort + all header
    return idx
}

private fun computeInitialScrollIndex(state: SmartCategoryPanelState): Int {
    return when (state.selectedFilterId) {
        SmartCategoryFilter.ALL_ID -> 1
        SmartCategoryFilter.FAVORITES_ID -> 2
        SmartCategoryFilter.RECENTLY_WATCHED_ID -> 3
        else -> {
            val foundIdx = state.displayedCategories.indexOfFirst { it.id == state.selectedFilterId }
            if (foundIdx >= 0) computeAllSectionStartIndex(state) + foundIdx else 1
        }
    }
}

@Composable
private fun SmartCategorySectionHeader(
    title: String,
    leadingIcon: ImageVector? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = SoykenGold,
                modifier = Modifier.size(15.dp)
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.Bold
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun QuickAccessRow(
    title: String,
    count: Int,
    icon: ImageVector,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val shape = RoundedCornerShape(14.dp)
    val bgColor = if (isSelected) {
        SoykenGold.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val borderColor = if (isSelected) {
        SoykenGold
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .clip(shape)
            .background(bgColor)
            .border(width = if (isSelected) 1.5.dp else 1.dp, color = borderColor, shape = shape)
            .soykenTvFocus(shape, scaleOnFocus = 1.015f)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(SoykenGold.copy(alpha = if (isSelected) 0.25f else 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = SoykenGold,
                modifier = Modifier.size(19.dp)
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold
            ),
            color = if (isSelected) SoykenGold else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        Spacer(modifier = Modifier.width(8.dp))

        CountPill(count = count, highlighted = isSelected)

        if (isSelected) {
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = SoykenGold,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun SmartCategoryRow(
    item: SmartCategoryItem,
    isSelected: Boolean,
    isPinned: Boolean,
    onSelect: () -> Unit,
    onTogglePin: () -> Unit,
    focusRequester: FocusRequester? = null,
    onFocused: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(14.dp)
    val bgColor = if (isSelected) {
        SoykenGold.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.9f)
    }
    val borderColor = if (isSelected) {
        SoykenGold
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 54.dp)
            .clip(shape)
            .background(bgColor)
            .border(width = if (isSelected) 1.5.dp else 1.dp, color = borderColor, shape = shape)
            .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            .testTag("smart_category_row_${item.originalOrderIndex}"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Primary selectable region (icon + untouched raw name + item count + active checkmark)
        Row(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 48.dp)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .clip(RoundedCornerShape(10.dp))
                .onFocusChanged { if (it.isFocused) onFocused?.invoke() }
                .soykenTvFocus(RoundedCornerShape(10.dp), scaleOnFocus = 1.015f)
                .clickable(role = Role.Button, onClick = onSelect)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (isSelected) {
                            SoykenGold.copy(alpha = 0.24f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = smartCategoryIconForType(item.iconType),
                    contentDescription = null,
                    tint = if (isSelected) SoykenGold else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(19.dp)
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            // Original M3U category name preserved verbatim
            Text(
                text = item.rawName,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                ),
                color = if (isSelected) SoykenGold else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Spacer(modifier = Modifier.width(8.dp))

            CountPill(count = item.itemCount, highlighted = isSelected)

            if (isSelected) {
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = SoykenGold,
                    modifier = Modifier.size(19.dp)
                )
            }
        }

        // Independent 48dp Star Pin/Unpin button (works on touch and D-Pad right!)
        IconButton(
            onClick = onTogglePin,
            modifier = Modifier
                .size(48.dp)
                .soykenTvFocus(CircleShape, scaleOnFocus = 1.08f)
                .testTag("smart_category_pin_${item.originalOrderIndex}")
        ) {
            Icon(
                imageVector = if (isPinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                contentDescription = stringResource(
                    if (isPinned) R.string.smart_category_unpin_action else R.string.smart_category_pin_action
                ),
                tint = if (isPinned) SoykenGold else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
private fun CountPill(count: Int, highlighted: Boolean) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (highlighted) {
            SoykenGold.copy(alpha = 0.22f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        tonalElevation = 0.dp
    ) {
        Text(
            text = "$count",
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.Bold
            ),
            color = if (highlighted) SoykenGold else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
private fun SortOptionsRow(
    activeSort: SmartCategorySortOption,
    onSelectSort: (SmartCategorySortOption) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SmartCategorySortOption.entries.forEach { option ->
            val selected = option == activeSort
            val shape = RoundedCornerShape(12.dp)
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = 40.dp)
                    .clip(shape)
                    .background(
                        if (selected) SoykenGold else MaterialTheme.colorScheme.surfaceVariant
                    )
                    .border(
                        width = 1.dp,
                        color = if (selected) SoykenGold else MaterialTheme.colorScheme.outline.copy(alpha = 0.7f),
                        shape = shape
                    )
                    .soykenTvFocus(shape, scaleOnFocus = 1.04f)
                    .clickable(role = Role.RadioButton) { onSelectSort(option) }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("smart_category_sort_${option.name}"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                    ),
                    color = if (selected) Color.Black else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun SmartCategoryEmptySearchCard(
    isSearching: Boolean,
    onClearSearch: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 28.dp, horizontal = 16.dp)
            .testTag("smart_category_empty_state"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(1.dp, SoykenGold.copy(alpha = 0.35f), RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.SearchOff,
                contentDescription = null,
                tint = SoykenGold,
                modifier = Modifier.size(32.dp)
            )
        }
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.smart_category_empty_search_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.smart_category_empty_search_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (isSearching) {
            Spacer(modifier = Modifier.height(16.dp))
            Button(
                onClick = onClearSearch,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SoykenGold,
                    contentColor = Color.Black
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .soykenTvFocus(RoundedCornerShape(12.dp), scaleOnFocus = 1.04f)
                    .testTag("smart_category_empty_clear")
            ) {
                Text(
                    text = stringResource(R.string.smart_category_empty_search_clear),
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
