package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.SoykenGold
import com.example.watchparty.WatchPartyChatMessage
import com.example.watchparty.WatchPartyChatPreferences
import com.example.watchparty.WatchPartyConfig
import com.example.watchparty.WatchPartyDanmakuFormatter
import com.example.watchparty.WatchPartyError
import com.example.watchparty.WatchPartyRole
import com.example.watchparty.WatchPartyUiState
import kotlinx.coroutines.launch

private val QUICK_EMOJIS = listOf(
    "🔥", "😂", "👏", "❤️", "😮", "⚽", "🎬", "👍", "😍", "🎉", "🙌", "🍿"
)

/**
 * In-player Watch Party chat panel.
 *
 * Adaptive layout:
 * - Landscape / wide screens / Android TV: translucent side panel sliding from the right.
 * - Portrait screens: bottom sheet overlay sliding from the bottom without closing/pausing video.
 *
 * Guarantees:
 * - Never recreates ExoPlayer, never reloads media, and never dispatches playback commands.
 * - Preserves reading scroll position when new messages arrive while scrolled up (shows a jump pill).
 * - Keeps input visible above soft keyboard (`imePadding`) and navigation bars.
 * - Back press closes this panel first via [BackHandler].
 * - Automatically hidden when Watch Party is inactive or when in PiP mode.
 */
@Composable
fun WatchPartyChatPanel(
    isOpen: Boolean,
    isInPipMode: Boolean,
    isTvDevice: Boolean,
    state: WatchPartyUiState,
    onDismiss: () -> Unit,
    onSendMessage: (String, (Boolean) -> Unit) -> Unit,
    onUpdatePreferences: ((WatchPartyChatPreferences) -> WatchPartyChatPreferences) -> Unit,
    onClearError: () -> Unit,
    modifier: Modifier = Modifier
) {
    val effectiveOpen = isOpen && state.isInRoom && !isInPipMode
    var showSettings by remember(state.activeRoomId) { mutableStateOf(false) }

    LaunchedEffect(effectiveOpen) {
        if (!effectiveOpen) {
            showSettings = false
        }
    }

    BackHandler(enabled = effectiveOpen) {
        if (showSettings) {
            showSettings = false
        } else {
            onDismiss()
        }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize()
    ) {
        val isLandscapePanel = isTvDevice || (maxWidth > maxHeight && maxWidth >= 540.dp)
        val panelHorizontalMargin = if (isTvDevice) 20.dp else 0.dp
        val panelVerticalMargin = if (isTvDevice) 16.dp else 0.dp

        if (isLandscapePanel) {
            // Landscape / TV: Right-side translucent panel leaving the video playing cleanly on the left.
            AnimatedVisibility(
                visible = effectiveOpen,
                enter = slideInHorizontally(initialOffsetX = { it }) + fadeIn(),
                exit = slideOutHorizontally(targetOffsetX = { it }) + fadeOut(),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(end = panelHorizontalMargin, top = panelVerticalMargin, bottom = panelVerticalMargin)
            ) {
                val sideWidth = (maxWidth * 0.44f).coerceIn(300.dp, 380.dp)
                Surface(
                    modifier = Modifier
                        .width(sideWidth)
                        .fillMaxHeight()
                        .testTag("watch_party_chat_side_panel"),
                    shape = if (isTvDevice) {
                        RoundedCornerShape(18.dp)
                    } else {
                        RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp)
                    },
                    color = Color(0xFF0E1018).copy(alpha = 0.88f),
                    border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.42f)),
                    tonalElevation = 0.dp
                ) {
                    ChatPanelContent(
                        state = state,
                        showSettings = showSettings,
                        onToggleSettings = { showSettings = !showSettings },
                        isBottomSheet = false,
                        onDismiss = onDismiss,
                        onSendMessage = onSendMessage,
                        onUpdatePreferences = onUpdatePreferences,
                        onClearError = onClearError
                    )
                }
            }
        } else {
            // Portrait: Bottom Sheet overlay keeping the embedded 16:9 video visible above!
            AnimatedVisibility(
                visible = effectiveOpen,
                enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                val sheetMaxHeight = (maxHeight * 0.62f).coerceIn(300.dp, 560.dp)
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 260.dp, max = sheetMaxHeight)
                        .testTag("watch_party_chat_bottom_sheet"),
                    shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
                    color = Color(0xFF10121C).copy(alpha = 0.96f),
                    border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.45f)),
                    tonalElevation = 0.dp
                ) {
                    ChatPanelContent(
                        state = state,
                        showSettings = showSettings,
                        onToggleSettings = { showSettings = !showSettings },
                        isBottomSheet = true,
                        onDismiss = onDismiss,
                        onSendMessage = onSendMessage,
                        onUpdatePreferences = onUpdatePreferences,
                        onClearError = onClearError
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatPanelContent(
    state: WatchPartyUiState,
    showSettings: Boolean,
    onToggleSettings: () -> Unit,
    isBottomSheet: Boolean,
    onDismiss: () -> Unit,
    onSendMessage: (String, (Boolean) -> Unit) -> Unit,
    onUpdatePreferences: ((WatchPartyChatPreferences) -> WatchPartyChatPreferences) -> Unit,
    onClearError: () -> Unit
) {
    val currentUid = state.currentUser?.uid
    val hostUid = state.room?.hostId?.takeIf { it.isNotBlank() } ?: state.playbackState?.hostId.orEmpty()
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    var chatInput by rememberSaveable(state.activeRoomId) { mutableStateOf("") }
    var showEmojiPicker by rememberSaveable(state.activeRoomId) { mutableStateOf(false) }
    var unseenWhileScrolledUp by remember(state.activeRoomId) { mutableIntStateOf(0) }
    var previousMessageCount by remember(state.activeRoomId) { mutableIntStateOf(state.messages.size) }

    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total <= 1) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= total - 2
        }
    }

    // Initial open scrolls to newest message cleanly
    LaunchedEffect(state.activeRoomId) {
        if (state.messages.isNotEmpty()) {
            listState.scrollToItem(state.messages.lastIndex)
        }
        previousMessageCount = state.messages.size
        unseenWhileScrolledUp = 0
    }

    // Clear "new messages" pill once user manually scrolls back to the bottom
    LaunchedEffect(isNearBottom) {
        if (isNearBottom) {
            unseenWhileScrolledUp = 0
        }
    }

    // Smart auto-scroll: only scroll when user is already near bottom or sent the message themselves
    LaunchedEffect(state.messages.size, state.messages.lastOrNull()?.id) {
        val newSize = state.messages.size
        if (newSize > previousMessageCount && newSize > 0) {
            val newest = state.messages.last()
            val isOwnNewest = !currentUid.isNullOrBlank() && newest.senderUid == currentUid
            if (isNearBottom || isOwnNewest) {
                unseenWhileScrolledUp = 0
                listState.animateScrollToItem(newSize - 1)
            } else {
                unseenWhileScrolledUp += (newSize - previousMessageCount)
            }
        }
        previousMessageCount = newSize
    }

    val sendCurrentMessage: () -> Unit = {
        val trimmed = chatInput.trim()
        if (trimmed.isNotEmpty() && !state.isSendingMessage && !state.isRoomClosing) {
            onSendMessage(trimmed) { success ->
                if (success) {
                    chatInput = ""
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = if (isBottomSheet) 8.dp else 10.dp)
    ) {
        if (isBottomSheet) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 6.dp)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color.White.copy(alpha = 0.25f))
            )
        }

        // Panel Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(SoykenGold.copy(alpha = 0.16f))
                        .border(1.dp, SoykenGold.copy(alpha = 0.5f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Groups,
                        contentDescription = null,
                        tint = SoykenGold,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.wp_chat_panel_title),
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                            color = Color(0xFFF5F5F7),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.roomCode.isNotBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(SoykenGold.copy(alpha = 0.16f))
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = state.roomCode,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.sp
                                    ),
                                    color = SoykenGold
                                )
                            }
                        }
                    }
                    Text(
                        text = "${state.participantCount}/${WatchPartyConfig.MAX_PARTICIPANTS} katılımcı",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        color = Color(0xFF9EA2B8),
                        maxLines = 1
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                PanelHeaderIconButton(
                    icon = Icons.Filled.Tune,
                    contentDescription = stringResource(R.string.wp_chat_settings_title),
                    tint = if (showSettings) SoykenGold else Color(0xFFC4C7D6),
                    isActive = showSettings,
                    onClick = onToggleSettings,
                    testTag = "watch_party_chat_panel_settings_button"
                )
                PanelHeaderIconButton(
                    icon = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.wp_chat_close),
                    tint = Color(0xFFC4C7D6),
                    isActive = false,
                    onClick = onDismiss,
                    testTag = "watch_party_chat_panel_close_button"
                )
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 8.dp),
            color = Color(0xFF262A3B)
        )

        // Inline chat-related error banner (validation / rate limit) without closing video
        val chatVisibleError = state.error?.takeIf {
            it is WatchPartyError.MessageInvalid ||
                it is WatchPartyError.RateLimited ||
                it is WatchPartyError.NotRoomMember ||
                it is WatchPartyError.NetworkUnavailable
        }
        if (chatVisibleError != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFF3A161B),
                border = BorderStroke(1.dp, Color(0xFF8C2D39)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.WarningAmber,
                        contentDescription = null,
                        tint = Color(0xFFFF8A8A),
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = chatVisibleError.userMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFF5F5F7),
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onClearError,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Hatayı kapat",
                            tint = Color(0xFFC4C7D6),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }

        if (showSettings) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
            ) {
                WatchPartyChatSettingsSection(
                    preferences = state.chatPreferences,
                    onUpdatePreferences = onUpdatePreferences
                )
            }
        } else {
            // Message Feed
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (state.messages.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.wp_chat_empty_title),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = Color(0xFFD0D3E2)
                            )
                            Text(
                                text = stringResource(R.string.wp_chat_empty_subtitle),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF888CA3)
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("watch_party_chat_panel_message_list"),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(
                            items = state.messages,
                            key = { msg ->
                                msg.id.ifBlank { "${msg.senderUid}_${msg.createdAtMillis}_${msg.text.hashCode()}" }
                            }
                        ) { msg ->
                            val isOwn = !currentUid.isNullOrBlank() && msg.senderUid == currentUid
                            val isHostSender = msg.senderRole.equals(WatchPartyRole.HOST.wireValue, ignoreCase = true) ||
                                (hostUid.isNotBlank() && msg.senderUid == hostUid)
                            ChatMessageBubble(
                                message = msg,
                                isOwnMessage = isOwn,
                                isHostMessage = isHostSender
                            )
                        }
                    }
                }

                // Floating "Jump to latest messages" chip when reading older history
                androidx.compose.animation.AnimatedVisibility(
                    visible = !isNearBottom && unseenWhileScrolledUp > 0,
                    enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
                    exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 }),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = SoykenGold,
                        shadowElevation = 6.dp,
                        modifier = Modifier
                            .clickable {
                                unseenWhileScrolledUp = 0
                                coroutineScope.launch {
                                    if (state.messages.isNotEmpty()) {
                                        listState.animateScrollToItem(state.messages.lastIndex)
                                    }
                                }
                            }
                            .testTag("watch_party_chat_jump_latest_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "$unseenWhileScrolledUp yeni mesaj",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.ExtraBold),
                                color = Color(0xFF14120B)
                            )
                            Icon(
                                imageVector = Icons.Filled.KeyboardArrowDown,
                                contentDescription = null,
                                tint = Color(0xFF14120B),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // Quick Emoji Strip
            AnimatedVisibility(visible = showEmojiPicker) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF181B28))
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 4.dp)
                        .testTag("watch_party_chat_emoji_bar"),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    QUICK_EMOJIS.forEach { emoji ->
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    if (chatInput.length + emoji.length <= WatchPartyConfig.MAX_MESSAGE_LENGTH) {
                                        chatInput += emoji
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(text = emoji, fontSize = 20.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Message Composer Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                IconButton(
                    onClick = { showEmojiPicker = !showEmojiPicker },
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            if (showEmojiPicker) SoykenGold.copy(alpha = 0.2f) else Color(0xFF1A1D2B)
                        )
                        .testTag("watch_party_chat_emoji_toggle_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.EmojiEmotions,
                        contentDescription = stringResource(R.string.wp_chat_emoji_toggle),
                        tint = if (showEmojiPicker) SoykenGold else Color(0xFFC4C7D6),
                        modifier = Modifier.size(22.dp)
                    )
                }

                OutlinedTextField(
                    value = chatInput,
                    onValueChange = { chatInput = it.take(WatchPartyConfig.MAX_MESSAGE_LENGTH) },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.wp_chat_input_placeholder),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF81859C),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    singleLine = true,
                    enabled = !state.isRoomClosing,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { sendCurrentMessage() }),
                    shape = RoundedCornerShape(14.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = Color(0xFFF5F5F7)),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color(0xFFF5F5F7),
                        unfocusedTextColor = Color(0xFFF5F5F7),
                        focusedBorderColor = SoykenGold,
                        unfocusedBorderColor = Color(0xFF32364A),
                        focusedContainerColor = Color(0xFF161925),
                        unfocusedContainerColor = Color(0xFF161925)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("watch_party_panel_chat_input")
                )

                val canSend = chatInput.isNotBlank() && !state.isSendingMessage && !state.isRoomClosing
                IconButton(
                    onClick = sendCurrentMessage,
                    enabled = canSend,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(SoykenGold.copy(alpha = if (canSend) 0.95f else 0.24f))
                        .testTag("watch_party_panel_send_button")
                ) {
                    if (state.isSendingMessage) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFF14120B)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = stringResource(R.string.wp_chat_send),
                            tint = Color(0xFF14120B),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            if (chatInput.length >= 200) {
                Text(
                    text = "${chatInput.length}/${WatchPartyConfig.MAX_MESSAGE_LENGTH}",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = if (chatInput.length >= WatchPartyConfig.MAX_MESSAGE_LENGTH) {
                        Color(0xFFFF8A8A)
                    } else {
                        Color(0xFF888CA3)
                    },
                    modifier = Modifier
                        .align(Alignment.End)
                        .padding(top = 2.dp, end = 54.dp)
                )
            }
        }
    }
}

@Composable
private fun ChatMessageBubble(
    message: WatchPartyChatMessage,
    isOwnMessage: Boolean,
    isHostMessage: Boolean
) {
    val timeText = remember(message.createdAtMillis) {
        WatchPartyDanmakuFormatter.formatTimestampHHmm(message.createdAtMillis)
    }

    val bubbleShape = if (isOwnMessage) {
        RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 14.dp, bottomEnd = 4.dp)
    } else {
        RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 4.dp, bottomEnd = 14.dp)
    }

    val bubbleBackground = when {
        isOwnMessage -> SoykenGold.copy(alpha = 0.18f)
        isHostMessage -> Color(0xFF241E11)
        else -> Color(0xFF191C28)
    }
    val bubbleBorder = when {
        isOwnMessage -> SoykenGold.copy(alpha = 0.48f)
        isHostMessage -> SoykenGold.copy(alpha = 0.62f)
        else -> Color(0xFF2B2F42)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isOwnMessage) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            shape = bubbleShape,
            color = bubbleBackground,
            border = BorderStroke(1.dp, bubbleBorder),
            tonalElevation = 0.dp,
            modifier = Modifier
                .widthIn(min = 96.dp, max = 285.dp)
                .testTag(if (isOwnMessage) "wp_chat_bubble_own" else "wp_chat_bubble_other")
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = if (isOwnMessage) {
                            "${message.senderName.ifBlank { "Sen" }} (Sen)"
                        } else {
                            message.senderName.ifBlank { "İzleyici" }
                        },
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        ),
                        color = when {
                            isHostMessage || isOwnMessage -> SoykenGold
                            else -> Color(0xFFA9C4FF)
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )

                    if (isHostMessage) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(SoykenGold.copy(alpha = 0.2f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Star,
                                contentDescription = null,
                                tint = SoykenGold,
                                modifier = Modifier.size(10.dp)
                            )
                            Text(
                                text = stringResource(R.string.wp_chat_host_badge),
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                color = SoykenGold
                            )
                        }
                    }

                    if (timeText.isNotEmpty()) {
                        Text(
                            text = timeText,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = Color(0xFF8C90A8)
                        )
                    }
                }

                // Full untruncated message content in the chat panel
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                    color = Color(0xFFF5F5F7)
                )
            }
        }
    }
}

@Composable
private fun PanelHeaderIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: Color,
    isActive: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    IconButton(
        onClick = onClick,
        interactionSource = interactionSource,
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .focusable(interactionSource = interactionSource)
            .then(
                if (isFocused || isActive) {
                    Modifier
                        .clip(CircleShape)
                        .border(
                            width = if (isFocused) 2.dp else 1.dp,
                            color = SoykenGold,
                            shape = CircleShape
                        )
                } else {
                    Modifier
                }
            )
            .testTag(testTag)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (isFocused) SoykenGold else tint,
            modifier = Modifier.size(20.dp)
        )
    }
}
