package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.billing.PremiumFeature
import com.example.billing.PremiumGatePolicy
import com.example.data.model.Channel
import com.example.ui.theme.SoykenGold
import com.example.watchparty.WatchPartyChatPreferences
import com.example.watchparty.WatchPartyCodeValidator
import com.example.watchparty.WatchPartyConfig
import com.example.watchparty.WatchPartyConnectionState
import com.example.watchparty.WatchPartyError
import com.example.watchparty.WatchPartyPlaybackAction
import com.example.watchparty.WatchPartyUiState

/**
 * Watch Party ("Birlikte İzle") modal dialog aligned with Soyken Play's dark-gold theme.
 *
 * Authorization UX contract:
 * - Both Free and Premium users can open this dialog.
 * - "Oda Oluştur" shows a Premium badge and opens the existing [PremiumPaywallDialog] for Free users.
 * - "Odaya Katıl", chat, and leaving a room are always available to Free and Premium users.
 * - Server-side `PREMIUM_REQUIRED` responses display a clear Turkish message and upgrade button.
 * - If a host loses Premium mid-session, playback controls disable while "Odayı Kapat" stays active.
 */
@Composable
fun WatchPartyDialog(
    isOpen: Boolean,
    state: WatchPartyUiState,
    isPremium: Boolean,
    selectedChannel: Channel?,
    onDismiss: () -> Unit,
    onSignInWithGoogle: () -> Unit,
    onOpenPremium: (PremiumFeature) -> Unit,
    onCreateRoom: (Channel) -> Unit,
    onJoinRoom: (String) -> Unit,
    onLeaveRoom: () -> Unit,
    onCloseRoom: () -> Unit,
    onExitClosingRoomLocally: () -> Unit = {},
    onSendPlaybackAction: (WatchPartyPlaybackAction, Boolean) -> Unit,
    onRequestResync: () -> Unit,
    onSendMessage: (String, (Boolean) -> Unit) -> Unit,
    onUpdateChatPreferences: ((WatchPartyChatPreferences) -> WatchPartyChatPreferences) -> Unit = {},
    onConsumePendingDeepLinkCode: () -> Unit = {},
    onClearError: () -> Unit,
    onClearNotice: () -> Unit
) {
    if (!isOpen) return

    val clipboardManager = LocalClipboardManager.current
    var roomCodeInput by remember { mutableStateOf("") }
    var chatInput by remember { mutableStateOf("") }
    var copiedFeedback by remember { mutableStateOf(false) }
    var showChatSettings by remember { mutableStateOf(false) }

    LaunchedEffect(state.pendingDeepLinkRoomCode, state.isInRoom) {
        val pendingCode = state.pendingDeepLinkRoomCode
        if (!pendingCode.isNullOrBlank() && !state.isInRoom) {
            roomCodeInput = pendingCode
            onConsumePendingDeepLinkCode()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp)
                .widthIn(max = 520.dp)
                .testTag("watch_party_dialog"),
            shape = RoundedCornerShape(22.dp),
            color = Color(0xFF12131A),
            border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.45f)),
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(SoykenGold.copy(alpha = 0.16f))
                                .border(1.dp, SoykenGold.copy(alpha = 0.55f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Groups,
                                contentDescription = "Birlikte İzle",
                                tint = SoykenGold,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Birlikte İzle",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                color = Color(0xFFF5F5F7)
                            )
                            Text(
                                text = "Arkadaşlarınla senkronize izle ve sohbet et",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFA2A2B4)
                            )
                        }
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("watch_party_close_dialog_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Kapat",
                            tint = Color(0xFFA2A2B4)
                        )
                    }
                }

                // Error Banner (with dedicated Premium upgrade CTA on PREMIUM_REQUIRED)
                state.error?.let { err ->
                    val isPremiumErr = err is WatchPartyError.PremiumRequired
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (isPremiumErr) {
                            SoykenGold.copy(alpha = 0.14f)
                        } else {
                            Color(0xFF3A161B)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (isPremiumErr) SoykenGold.copy(alpha = 0.6f) else Color(0xFF8C2D39)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Icon(
                                        imageVector = if (isPremiumErr) {
                                            Icons.Default.WorkspacePremium
                                        } else {
                                            Icons.Default.WarningAmber
                                        },
                                        contentDescription = null,
                                        tint = if (isPremiumErr) SoykenGold else Color(0xFFFF8A8A),
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = err.userMessage,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFFF5F5F7)
                                    )
                                }
                                IconButton(
                                    onClick = onClearError,
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Hatayı kapat",
                                        tint = Color(0xFFA2A2B4),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            if (isPremiumErr) {
                                Button(
                                    onClick = {
                                        onClearError()
                                        onOpenPremium(PremiumFeature.WATCH_PARTY_HOST)
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = SoykenGold,
                                        contentColor = Color(0xFF14120B)
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("watch_party_error_upgrade_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.WorkspacePremium,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Soyken Premium'a Geç",
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            } else if (err is WatchPartyError.SyncUncertain && state.isInRoom && !state.isRoomClosing) {
                                OutlinedButton(
                                    onClick = onRequestResync,
                                    border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.75f)),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("watch_party_uncertain_resync_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        tint = SoykenGold,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Yeniden Senkronize Et",
                                        color = SoykenGold,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }

                // Notice Banner
                state.notice?.let { notice ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFF1D2230),
                        border = BorderStroke(1.dp, Color(0xFF34405A))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = notice,
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFFE3E7F2),
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = onClearNotice,
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Bildirimi kapat",
                                    tint = Color(0xFFA2A2B4),
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }

                if (state.currentUser == null) {
                    // Signed-out Gate
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1A1C26),
                        border = BorderStroke(1.dp, Color(0xFF2B2E3D))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "Google Hesabı Gerekli",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = Color(0xFFF5F5F7)
                            )
                            Text(
                                text = "Birlikte İzle odası kurmak veya davet koduyla katılmak için Google hesabınızla giriş yapın. Anonim oturumlar desteklenmez.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFA2A2B4)
                            )
                            Button(
                                onClick = onSignInWithGoogle,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SoykenGold,
                                    contentColor = Color(0xFF14120B)
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("watch_party_google_signin_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Person,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Google ile Giriş Yap", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                } else if (!state.isInRoom) {
                    // Lobby Mode: Card 1 (Create Room — Premium), Card 2 (Join Room — Free & Premium)
                    val canCreateHostRoom = PremiumGatePolicy.canHostWatchParty(isPremium)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1A1C26),
                        border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.35f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Yeni Oda Oluştur",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = Color(0xFFF5F5F7)
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(SoykenGold.copy(alpha = 0.18f))
                                        .border(1.dp, SoykenGold.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (canCreateHostRoom) "PREMIUM AKTİF" else "PREMIUM",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.ExtraBold
                                        ),
                                        color = SoykenGold
                                    )
                                }
                            }
                            Text(
                                text = if (canCreateHostRoom) {
                                    selectedChannel?.let { "Seçili yayın: ${it.name}" }
                                        ?: "Oda kurmak için önce listeden bir kanal veya film seçin."
                                } else {
                                    "Oda oluşturmak ve oynatmayı yönetmek Soyken Premium özelliğidir. Davet ettiğiniz arkadaşlarınız ücretsiz katılabilir."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFB3B5C4),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Button(
                                onClick = {
                                    if (!canCreateHostRoom) {
                                        onOpenPremium(PremiumFeature.WATCH_PARTY_HOST)
                                    } else if (selectedChannel != null) {
                                        onCreateRoom(selectedChannel)
                                    }
                                },
                                enabled = !state.isBusy && (!canCreateHostRoom || selectedChannel != null),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SoykenGold,
                                    contentColor = Color(0xFF14120B)
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("watch_party_create_room_button")
                            ) {
                                if (state.isBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = Color(0xFF14120B)
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (canCreateHostRoom) {
                                            Icons.Default.Groups
                                        } else {
                                            Icons.Default.Lock
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = if (canCreateHostRoom) {
                                            "Oda Oluştur"
                                        } else {
                                            "Premium ile Oda Oluştur"
                                        },
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }

                    // Join Room Card (Open to Free & Premium)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1A1C26),
                        border = BorderStroke(1.dp, Color(0xFF2B2E3D))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Davet Koduyla Odaya Katıl",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = Color(0xFFF5F5F7)
                                )
                                Text(
                                    text = "ÜCRETSİZ",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = Color(0xFF66D9A3)
                                )
                            }
                            OutlinedTextField(
                                value = roomCodeInput,
                                onValueChange = { roomCodeInput = it.take(64) },
                                singleLine = true,
                                placeholder = {
                                    Text(
                                        text = "6 haneli oda kodu (örn. AB23CD)",
                                        color = Color(0xFF7B7E91)
                                    )
                                },
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color(0xFFF5F5F7),
                                    unfocusedTextColor = Color(0xFFF5F5F7),
                                    focusedBorderColor = SoykenGold,
                                    unfocusedBorderColor = Color(0xFF35384B)
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("watch_party_join_code_input")
                            )
                            OutlinedButton(
                                onClick = { onJoinRoom(roomCodeInput) },
                                enabled = !state.isBusy && WatchPartyCodeValidator.isValid(roomCodeInput),
                                border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.65f)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("watch_party_join_room_button")
                            ) {
                                Text(
                                    text = "Odaya Katıl",
                                    color = SoykenGold,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                } else {
                    // Active Room Mode
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1A1C26),
                        border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.45f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text(
                                        text = "ODA KODU",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFFA2A2B4)
                                    )
                                    Text(
                                        text = state.roomCode.ifBlank { "------" },
                                        style = MaterialTheme.typography.headlineSmall.copy(
                                            fontWeight = FontWeight.ExtraBold,
                                            letterSpacing = 3.sp
                                        ),
                                        color = SoykenGold
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val dotColor = when (state.connectionState) {
                                        WatchPartyConnectionState.CONNECTED -> Color(0xFF4CD964)
                                        WatchPartyConnectionState.CONNECTING,
                                        WatchPartyConnectionState.RECONNECTING -> SoykenGold
                                        WatchPartyConnectionState.DISCONNECTED -> Color(0xFFFF6B6B)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(dotColor)
                                    )
                                    Text(
                                        text = "${state.participantCount}/${WatchPartyConfig.MAX_PARTICIPANTS}",
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontWeight = FontWeight.Bold
                                        ),
                                        color = Color(0xFFF5F5F7)
                                    )
                                    IconButton(
                                        onClick = {
                                            if (state.roomCode.isNotBlank()) {
                                                clipboardManager.setText(AnnotatedString(state.roomCode))
                                                copiedFeedback = true
                                            }
                                        },
                                        modifier = Modifier.testTag("watch_party_copy_code_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ContentCopy,
                                            contentDescription = "Oda kodunu kopyala",
                                            tint = SoykenGold
                                        )
                                    }
                                }
                            }

                            if (copiedFeedback) {
                                Text(
                                    text = "Oda kodu panoya kopyalandı.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF66D9A3)
                                )
                            }

                            Text(
                                text = "İçerik: ${state.room?.contentTitle?.ifBlank { "Seçili Yayın" } ?: "Seçili Yayın"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFD0D3E2),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )

                            HorizontalDivider(color = Color(0xFF2B2E3D))

                            if (state.isRoomClosing) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = Color(0xFF3A161B),
                                    border = BorderStroke(1.dp, Color(0xFF8C2D39)),
                                    modifier = Modifier.testTag("watch_party_room_closing_banner")
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = "Oda kapatma işlemi sunucuda devam ediyor. Oynatma komutları devre dışı bırakıldı.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFF5F5F7)
                                        )
                                        OutlinedButton(
                                            onClick = onExitClosingRoomLocally,
                                            border = BorderStroke(1.dp, Color(0xFFFF7B7B)),
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                            modifier = Modifier.testTag("watch_party_exit_closing_locally_button")
                                        ) {
                                            Text(
                                                text = "Odadan Yerel Olarak Çık",
                                                color = Color(0xFFFF7B7B),
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontWeight = FontWeight.Bold
                                                )
                                            )
                                        }
                                    }
                                }
                            }

                            if (!state.isHost && !state.hostOnline && !state.isRoomClosing) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = Color(0xFF2D2414),
                                    border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.65f)),
                                    modifier = Modifier.testTag("watch_party_host_offline_banner")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.WarningAmber,
                                            contentDescription = null,
                                            tint = SoykenGold,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Oda sahibinin bağlantısı geçici olarak kesildi. Yeniden bağlanması bekleniyor.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFF5F5F7)
                                        )
                                    }
                                }
                            }

                            if (state.isHost) {
                                val canHostControl = isPremium && !state.hostPremiumExpired && !state.isRoomClosing
                                if (!isPremium || state.hostPremiumExpired) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = SoykenGold.copy(alpha = 0.14f),
                                        border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.55f))
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "Premium aboneliğiniz aktif değil. Oynatma komutları devre dışı bırakıldı; yalnızca odayı kapatabilirsiniz.",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFFF5F5F7)
                                            )
                                            OutlinedButton(
                                                onClick = { onOpenPremium(PremiumFeature.WATCH_PARTY_HOST) },
                                                border = BorderStroke(1.dp, SoykenGold),
                                                shape = RoundedCornerShape(8.dp),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                            ) {
                                                Text(
                                                    text = "Premium'u Yenile",
                                                    color = SoykenGold,
                                                    style = MaterialTheme.typography.labelMedium.copy(
                                                        fontWeight = FontWeight.Bold
                                                    )
                                                )
                                            }
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { onSendPlaybackAction(WatchPartyPlaybackAction.PLAY, true) },
                                        enabled = canHostControl && !state.isBusy,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = SoykenGold,
                                            contentColor = Color(0xFF14120B)
                                        ),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("watch_party_host_play_button")
                                    ) {
                                        Icon(Icons.Default.PlayArrow, contentDescription = null)
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Oynat", fontWeight = FontWeight.Bold)
                                    }
                                    OutlinedButton(
                                        onClick = { onSendPlaybackAction(WatchPartyPlaybackAction.PAUSE, false) },
                                        enabled = canHostControl && !state.isBusy,
                                        border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.65f)),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("watch_party_host_pause_button")
                                    ) {
                                        Icon(
                                            Icons.Default.Pause,
                                            contentDescription = null,
                                            tint = if (canHostControl) SoykenGold else Color(0xFF6A6D80)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            "Duraklat",
                                            color = if (canHostControl) SoykenGold else Color(0xFF6A6D80),
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }

                                OutlinedButton(
                                    onClick = onCloseRoom,
                                    enabled = !state.isBusy,
                                    border = BorderStroke(1.dp, Color(0xFFD9534F)),
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("watch_party_close_room_button")
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = null,
                                        tint = Color(0xFFFF7B7B)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (state.isRoomClosing) "Odayı Kapatmayı Tekrar Dene" else "Odayı Kapat",
                                        color = Color(0xFFFF7B7B),
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            } else {
                                Text(
                                    text = "Oynatma kontrolü oda sahibindedir.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFA2A2B4)
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = onRequestResync,
                                        border = BorderStroke(1.dp, SoykenGold.copy(alpha = 0.55f)),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("watch_party_resync_button")
                                    ) {
                                        Icon(
                                            Icons.Default.Refresh,
                                            contentDescription = null,
                                            tint = SoykenGold
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Senkronize Et", color = SoykenGold, fontWeight = FontWeight.SemiBold)
                                    }
                                    OutlinedButton(
                                        onClick = onLeaveRoom,
                                        enabled = !state.isBusy,
                                        border = BorderStroke(1.dp, Color(0xFFD9534F)),
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("watch_party_leave_room_button")
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.ExitToApp,
                                            contentDescription = null,
                                            tint = Color(0xFFFF7B7B)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Ayrıl", color = Color(0xFFFF7B7B), fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }

                    // Live Chat Card (Open to all room members)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1A1C26),
                        border = BorderStroke(1.dp, Color(0xFF2B2E3D))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Oda Sohbeti",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = Color(0xFFF5F5F7)
                            )
                            if (state.messages.isEmpty()) {
                                Text(
                                    text = "Henüz mesaj yok. İlk mesajı gönderin!",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF7B7E91),
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 170.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    items(state.messages, key = { it.id.ifBlank { "${it.senderUid}_${it.createdAtMillis}" } }) { msg ->
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(Color(0xFF12131A))
                                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            Text(
                                                text = if (msg.senderRole == "HOST") {
                                                    "${msg.senderName} • Oda Sahibi"
                                                } else {
                                                    msg.senderName
                                                },
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontWeight = FontWeight.Bold
                                                ),
                                                color = if (msg.senderRole == "HOST") SoykenGold else Color(0xFF9EA2B8)
                                            )
                                            Text(
                                                text = msg.text,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = Color(0xFFF5F5F7)
                                            )
                                        }
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = chatInput,
                                    onValueChange = { chatInput = it.take(WatchPartyConfig.MAX_MESSAGE_LENGTH) },
                                    singleLine = true,
                                    placeholder = { Text("Mesaj yazın...", color = Color(0xFF7B7E91)) },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedTextColor = Color(0xFFF5F5F7),
                                        unfocusedTextColor = Color(0xFFF5F5F7),
                                        focusedBorderColor = SoykenGold,
                                        unfocusedBorderColor = Color(0xFF35384B)
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("watch_party_chat_input")
                                )
                                val canSendChat = chatInput.isNotBlank() && !state.isSendingMessage && !state.isRoomClosing
                                IconButton(
                                    onClick = {
                                        val trimmed = chatInput.trim()
                                        if (trimmed.isNotEmpty() && !state.isSendingMessage) {
                                            onSendMessage(trimmed) { success ->
                                                if (success) {
                                                    chatInput = ""
                                                }
                                            }
                                        }
                                    },
                                    enabled = canSendChat,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(SoykenGold.copy(alpha = if (canSendChat) 0.9f else 0.25f))
                                        .testTag("watch_party_send_message_button")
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
                                            contentDescription = "Mesaj gönder",
                                            tint = Color(0xFF14120B)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Local Watch Party Chat & Danmaku Preferences (available in both lobby and active room)
                OutlinedButton(
                    onClick = { showChatSettings = !showChatSettings },
                    border = BorderStroke(1.dp, SoykenGold.copy(alpha = if (showChatSettings) 0.85f else 0.45f)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("watch_party_toggle_chat_settings_button")
                ) {
                    Text(
                        text = if (showChatSettings) {
                            "Sohbet ve Kayan Mesaj Ayarlarını Gizle"
                        } else {
                            "Sohbet ve Kayan Mesaj Ayarları"
                        },
                        color = SoykenGold,
                        fontWeight = FontWeight.Bold
                    )
                }

                if (showChatSettings) {
                    WatchPartyChatSettingsSection(
                        preferences = state.chatPreferences,
                        onUpdatePreferences = onUpdateChatPreferences
                    )
                }
            }
        }
    }
}
