package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.view.KeyEvent
import com.example.R
import com.example.ui.theme.LiveRed
import com.example.ui.theme.SoykenGold

/**
 * Floating quick-access chat button rendered inside the video player ONLY when Watch Party is active.
 *
 * UX & Accessibility contract:
 * - Visible for both Host and Guest when Watch Party is active (hidden when inactive or in PiP/Mini).
 * - Adapts smoothly between full pill mode (when player controls are visible) and a compact,
 *   low-distraction translucent icon chip (when player controls auto-hide).
 * - Shows a red unread count badge when [unreadCount] > 0 and [showUnreadBadge] is enabled.
 * - Maintains a minimum 48dp touch target and crisp SoykenGold focus ring for Android TV D-Pad.
 */
@Composable
fun WatchPartyChatButton(
    unreadCount: Int,
    showUnreadBadge: Boolean,
    areControlsVisible: Boolean,
    isChatOpen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compactLabelMode: Boolean = false
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    val showFullPill = areControlsVisible && !compactLabelMode
    val pillAlpha by animateFloatAsState(
        targetValue = when {
            isFocused || isChatOpen -> 1.0f
            areControlsVisible -> 0.94f
            unreadCount > 0 && showUnreadBadge -> 0.86f
            else -> 0.56f
        },
        animationSpec = tween(durationMillis = 220),
        label = "wp_chat_btn_alpha"
    )
    val borderWidth by animateDpAsState(
        targetValue = if (isFocused) 2.dp else 1.dp,
        animationSpec = spring(),
        label = "wp_chat_btn_border_width"
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            isFocused -> SoykenGold
            isChatOpen -> SoykenGold
            areControlsVisible -> SoykenGold.copy(alpha = 0.72f)
            unreadCount > 0 && showUnreadBadge -> SoykenGold.copy(alpha = 0.65f)
            else -> Color.White.copy(alpha = 0.24f)
        },
        animationSpec = tween(durationMillis = 200),
        label = "wp_chat_btn_border_color"
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            isChatOpen -> SoykenGold.copy(alpha = 0.22f)
            areControlsVisible -> Color(0xFF12131A).copy(alpha = 0.80f)
            else -> Color(0xFF0E1018).copy(alpha = 0.62f)
        },
        animationSpec = tween(durationMillis = 200),
        label = "wp_chat_btn_bg"
    )

    val chatLabel = stringResource(R.string.wp_chat_button_label)
    val badgeText = remember(unreadCount) {
        when {
            unreadCount <= 0 -> ""
            unreadCount > 99 -> "99+"
            else -> unreadCount.toString()
        }
    }
    val showBadge = showUnreadBadge && unreadCount > 0 && !isChatOpen
    val accessibilityDescription = if (showBadge) {
        "$chatLabel ($badgeText okunmamış mesaj)"
    } else {
        chatLabel
    }

    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .alpha(pillAlpha)
            .semantics { contentDescription = accessibilityDescription }
            .focusable(interactionSource = interactionSource)
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyUp &&
                    (event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                        event.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    onClick()
                    true
                } else {
                    false
                }
            }
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = false, color = SoykenGold),
                role = Role.Button,
                onClick = onClick
            )
            .testTag("watch_party_player_chat_button"),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = containerColor,
            border = BorderStroke(borderWidth, borderColor),
            tonalElevation = 0.dp
        ) {
            Row(
                modifier = Modifier
                    .height(if (showFullPill) 38.dp else 36.dp)
                    .padding(horizontal = if (showFullPill) 12.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = if (isChatOpen || showBadge) {
                        Icons.Filled.ChatBubble
                    } else {
                        Icons.Outlined.ChatBubbleOutline
                    },
                    contentDescription = null,
                    tint = if (isFocused || isChatOpen || areControlsVisible) {
                        SoykenGold
                    } else {
                        Color.White.copy(alpha = 0.90f)
                    },
                    modifier = Modifier.size(if (showFullPill) 17.dp else 18.dp)
                )

                if (showFullPill) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = chatLabel,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        color = Color(0xFFF5F5F7),
                        maxLines = 1
                    )
                }
            }
        }

        // Red Unread Message Counter Badge
        AnimatedVisibility(
            visible = showBadge,
            enter = fadeIn() + scaleIn(spring()),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 2.dp, y = 2.dp)
        ) {
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 19.dp, minHeight = 19.dp)
                    .clip(CircleShape)
                    .background(LiveRed)
                    .border(1.5.dp, Color(0xFF0E1018), CircleShape)
                    .padding(horizontal = 4.dp)
                    .testTag("watch_party_chat_unread_badge"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold,
                        lineHeight = 11.sp
                    ),
                    color = Color.White,
                    maxLines = 1
                )
            }
        }
    }
}
