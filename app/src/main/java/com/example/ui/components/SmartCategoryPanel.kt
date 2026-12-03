package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.data.category.SmartCategoryPanelState
import com.example.data.category.SmartCategorySortOption
import com.example.ui.theme.SoykenGold

/**
 * Adaptive Soyken Smart Category panel host:
 * - Portrait mobile screens: Material 3 [ModalBottomSheet] using ~85–90% of screen height.
 * - Android TV (`isTvDevice`) & wide landscape screens (`width >= 600dp && width > height`):
 *   modern left-side overlay drawer with D-Pad focus management, Back button close,
 *   and focus restoration back to the category selector button upon closing.
 *
 * Mounted completely independently of [VideoPlayer] so opening, searching, sorting, or
 * selecting categories NEVER recreates ExoPlayer, restarts playback, or emits Watch Party commands.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartCategoryPanel(
    state: SmartCategoryPanelState,
    isTvDevice: Boolean,
    isInPipMode: Boolean,
    onDismiss: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSelectCategory: (String) -> Unit,
    onTogglePin: (String) -> Unit,
    onClearRecents: () -> Unit,
    onSelectSort: (SmartCategorySortOption) -> Unit,
    onReturnFocusToTrigger: () -> Unit,
    modifier: Modifier = Modifier
) {
    val effectiveOpen = state.isOpen && !isInPipMode

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val useLeftSideDrawer = isTvDevice || (maxWidth >= 600.dp && maxWidth > maxHeight)

        if (useLeftSideDrawer) {
            BackHandler(enabled = effectiveOpen) {
                onDismiss()
                onReturnFocusToTrigger()
            }

            // Scrim behind left side panel
            AnimatedVisibility(
                visible = effectiveOpen,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.56f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                onDismiss()
                                onReturnFocusToTrigger()
                            }
                        )
                )
            }

            // Left-side drawer panel for Android TV & wide landscape
            AnimatedVisibility(
                visible = effectiveOpen,
                enter = slideInHorizontally(initialOffsetX = { -it }) + fadeIn(),
                exit = slideOutHorizontally(targetOffsetX = { -it }) + fadeOut(),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(
                        start = if (isTvDevice) 20.dp else 0.dp,
                        top = if (isTvDevice) 16.dp else 0.dp,
                        bottom = if (isTvDevice) 16.dp else 0.dp
                    )
            ) {
                val drawerWidth = (maxWidth * 0.44f).coerceIn(320.dp, 440.dp)
                val drawerShape = if (isTvDevice) {
                    RoundedCornerShape(20.dp)
                } else {
                    RoundedCornerShape(topEnd = 22.dp, bottomEnd = 22.dp)
                }

                Surface(
                    modifier = Modifier
                        .width(drawerWidth)
                        .fillMaxHeight()
                        .testTag("smart_category_tv_side_panel"),
                    shape = drawerShape,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f),
                    border = BorderStroke(1.25.dp, SoykenGold.copy(alpha = 0.45f)),
                    tonalElevation = 0.dp
                ) {
                    SmartCategoryPanelContent(
                        state = state,
                        isTvOrDrawer = true,
                        onDismiss = {
                            onDismiss()
                            onReturnFocusToTrigger()
                        },
                        onSearchQueryChange = onSearchQueryChange,
                        onSelectCategory = { filterId ->
                            onSelectCategory(filterId)
                            onReturnFocusToTrigger()
                        },
                        onTogglePin = onTogglePin,
                        onClearRecents = onClearRecents,
                        onSelectSort = onSelectSort
                    )
                }
            }
        } else if (effectiveOpen) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            val targetMaxHeight = (maxHeight * 0.88f).coerceAtLeast(minOf(maxHeight, 320.dp))
            val targetMinHeight = (maxHeight * 0.60f).coerceAtMost(targetMaxHeight)

            DisposableEffect(Unit) {
                onDispose {
                    // Clean up safely if sheet leaves composition
                }
            }

            ModalBottomSheet(
                onDismissRequest = onDismiss,
                sheetState = sheetState,
                sheetMaxWidth = Dp.Unspecified,
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                dragHandle = {
                    BottomSheetDefaults.DragHandle(
                        color = SoykenGold.copy(alpha = 0.55f)
                    )
                },
                modifier = Modifier.testTag("smart_category_mobile_sheet")
            ) {
                SmartCategoryPanelContent(
                    state = state,
                    isTvOrDrawer = false,
                    onDismiss = onDismiss,
                    onSearchQueryChange = onSearchQueryChange,
                    onSelectCategory = onSelectCategory,
                    onTogglePin = onTogglePin,
                    onClearRecents = onClearRecents,
                    onSelectSort = onSelectSort,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = targetMinHeight, max = targetMaxHeight)
                        .navigationBarsPadding()
                        .imePadding()
                )
            }
        }
    }
}
