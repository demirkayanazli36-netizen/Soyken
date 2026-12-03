package com.example.ui.components

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.BuildConfig
import com.example.ui.theme.SoykenGold
import com.example.ui.tv.soykenTvFocus
import java.nio.charset.StandardCharsets

const val FEATURE_REQUEST_EMAIL = "polazmaison@gmail.com"

enum class FeatureRequestType(
    val label: String,
    val contentHint: String,
    val testTag: String
) {
    CHANNEL_REQUEST(
        label = "Kanal isteği",
        contentHint = "Örn: TRT Spor 2, Belgesel TV...",
        testTag = "feature_request_type_channel"
    ),
    MOVIE_REQUEST(
        label = "Film isteği",
        contentHint = "Örn: Film adı ve yapım yılı...",
        testTag = "feature_request_type_movie"
    ),
    SERIES_REQUEST(
        label = "Dizi isteği",
        contentHint = "Örn: Dizi adı veya sezon bilgisi...",
        testTag = "feature_request_type_series"
    ),
    FEATURE_SUGGESTION(
        label = "Özellik önerisi",
        contentHint = "Örn: Eklenmesini istediğiniz özellik...",
        testTag = "feature_request_type_feature"
    ),
    OTHER(
        label = "Diğer",
        contentHint = "İsteğinizin veya önerinizin konusu...",
        testTag = "feature_request_type_other"
    )
}

data class FeatureRequestValidationResult(
    val isValid: Boolean,
    val errorMessage: String? = null
)

fun validateFeatureRequestInput(contentTitle: String): FeatureRequestValidationResult {
    return if (contentTitle.trim().isEmpty()) {
        FeatureRequestValidationResult(
            isValid = false,
            errorMessage = "Lütfen içerik adı veya konu girin."
        )
    } else {
        FeatureRequestValidationResult(isValid = true, errorMessage = null)
    }
}

fun buildFeatureRequestSubject(requestType: FeatureRequestType): String {
    return "Soyken Play - ${requestType.label}"
}

/**
 * Builds the exact privacy-preserving email body for "İstek & Öneri".
 * NEVER embeds personal information, Firebase UID, device IDs, M3U URLs,
 * usernames, passwords, tokens, or technical logs.
 */
fun buildFeatureRequestBody(
    requestType: FeatureRequestType,
    contentTitle: String,
    additionalNote: String,
    appVersion: String = BuildConfig.VERSION_NAME
): String {
    val cleanTitle = contentTitle.trim()
    val cleanNote = additionalNote.trim().ifEmpty { "-" }
    val cleanVersion = appVersion.trim().ifEmpty { "40.0" }
    return buildString {
        appendLine("Merhaba Soyken Play,")
        appendLine()
        appendLine("Talep türü: ${requestType.label}")
        appendLine("İçerik adı / Konu: $cleanTitle")
        appendLine("Ek açıklama: $cleanNote")
        append("Uygulama sürümü: $cleanVersion")
    }
}

/**
 * Pure RFC-3986 UTF-8 percent-encoder safe for `mailto:` query parameters
 * (uses `%20` for spaces and properly encodes Turkish characters & line breaks).
 */
fun encodeMailtoQueryComponent(value: String): String {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val c = b.toInt() and 0xFF
        val isUnreserved = (c in 'A'.code..'Z'.code) ||
            (c in 'a'.code..'z'.code) ||
            (c in '0'.code..'9'.code) ||
            c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
        if (isUnreserved) {
            sb.append(c.toChar())
        } else {
            sb.append('%')
            sb.append("0123456789ABCDEF"[c ushr 4])
            sb.append("0123456789ABCDEF"[c and 0x0F])
        }
    }
    return sb.toString()
}

fun buildFeatureRequestMailtoUriString(
    requestType: FeatureRequestType,
    contentTitle: String,
    additionalNote: String,
    appVersion: String = BuildConfig.VERSION_NAME
): String {
    val subject = buildFeatureRequestSubject(requestType)
    val body = buildFeatureRequestBody(
        requestType = requestType,
        contentTitle = contentTitle,
        additionalNote = additionalNote,
        appVersion = appVersion
    )
    return "mailto:$FEATURE_REQUEST_EMAIL" +
        "?subject=${encodeMailtoQueryComponent(subject)}" +
        "&body=${encodeMailtoQueryComponent(body)}"
}

sealed class FeatureRequestDispatchResult {
    data class EmailClientOpened(
        val recipient: String,
        val subject: String,
        val body: String
    ) : FeatureRequestDispatchResult()

    data class NoEmailClientFallback(
        val recipient: String,
        val subject: String,
        val body: String
    ) : FeatureRequestDispatchResult()
}

fun buildFeatureRequestSendToIntent(
    requestType: FeatureRequestType,
    contentTitle: String,
    additionalNote: String,
    appVersion: String = BuildConfig.VERSION_NAME
): Intent {
    val mailtoUri = buildFeatureRequestMailtoUriString(
        requestType = requestType,
        contentTitle = contentTitle,
        additionalNote = additionalNote,
        appVersion = appVersion
    )
    val subject = buildFeatureRequestSubject(requestType)
    val body = buildFeatureRequestBody(
        requestType = requestType,
        contentTitle = contentTitle,
        additionalNote = additionalNote,
        appVersion = appVersion
    )
    return Intent(Intent.ACTION_SENDTO).apply {
        data = Uri.parse(mailtoUri)
        putExtra(Intent.EXTRA_EMAIL, arrayOf(FEATURE_REQUEST_EMAIL))
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, body)
    }
}

fun dispatchFeatureRequestEmail(
    context: Context,
    requestType: FeatureRequestType,
    contentTitle: String,
    additionalNote: String,
    appVersion: String = BuildConfig.VERSION_NAME
): FeatureRequestDispatchResult {
    val subject = buildFeatureRequestSubject(requestType)
    val body = buildFeatureRequestBody(
        requestType = requestType,
        contentTitle = contentTitle,
        additionalNote = additionalNote,
        appVersion = appVersion
    )
    val intent = buildFeatureRequestSendToIntent(
        requestType = requestType,
        contentTitle = contentTitle,
        additionalNote = additionalNote,
        appVersion = appVersion
    ).apply {
        if (context !is Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    return try {
        context.startActivity(intent)
        FeatureRequestDispatchResult.EmailClientOpened(
            recipient = FEATURE_REQUEST_EMAIL,
            subject = subject,
            body = body
        )
    } catch (_: ActivityNotFoundException) {
        FeatureRequestDispatchResult.NoEmailClientFallback(
            recipient = FEATURE_REQUEST_EMAIL,
            subject = subject,
            body = body
        )
    } catch (_: SecurityException) {
        FeatureRequestDispatchResult.NoEmailClientFallback(
            recipient = FEATURE_REQUEST_EMAIL,
            subject = subject,
            body = body
        )
    }
}

fun copyFeatureRequestFallbackToClipboard(
    context: Context,
    fallback: FeatureRequestDispatchResult.NoEmailClientFallback
): Boolean {
    return runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        val fullText = buildString {
            appendLine("Alıcı: ${fallback.recipient}")
            appendLine("Konu: ${fallback.subject}")
            appendLine()
            append(fallback.body)
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("Soyken Play İstek & Öneri", fullText))
        true
    }.getOrDefault(false)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FeatureRequestDialog(
    isOpen: Boolean,
    onDismiss: () -> Unit,
    onEmailClientOpened: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (!isOpen) return

    val context = LocalContext.current
    var selectedType by remember { mutableStateOf(FeatureRequestType.CHANNEL_REQUEST) }
    var contentTitle by remember { mutableStateOf("") }
    var additionalNote by remember { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }
    var fallbackState by remember {
        mutableStateOf<FeatureRequestDispatchResult.NoEmailClientFallback?>(null)
    }
    var copiedConfirmed by remember { mutableStateOf(false) }

    LaunchedEffect(isOpen) {
        if (isOpen) {
            selectedType = FeatureRequestType.CHANNEL_REQUEST
            contentTitle = ""
            additionalNote = ""
            validationError = null
            fallbackState = null
            copiedConfirmed = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .widthIn(max = 540.dp)
                .heightIn(max = 660.dp)
                .testTag("feature_request_dialog"),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            shadowElevation = 16.dp,
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                SoykenGold.copy(alpha = 0.45f)
            )
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(SoykenGold.copy(alpha = 0.16f))
                                .border(1.dp, SoykenGold.copy(alpha = 0.55f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Lightbulb,
                                contentDescription = null,
                                tint = SoykenGold,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = SmartMenuCopy.FEATURE_REQUEST_TITLE,
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = SmartMenuCopy.FEATURE_REQUEST_SUBTITLE,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(48.dp)
                            .soykenTvFocus(RoundedCornerShape(12.dp))
                            .testTag("feature_request_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Kapat",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                val currentFallback = fallbackState
                if (currentFallback != null) {
                    // Android TV / No-Email-Client Fallback View
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(SoykenGold.copy(alpha = 0.12f))
                                .border(1.dp, SoykenGold.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                .padding(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.MailOutline,
                                contentDescription = null,
                                tint = SoykenGold,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Bu cihazda e-posta uygulaması bulunamadı. Talebinizi aşağıdaki adrese gönderebilirsiniz:",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                                .border(
                                    1.dp,
                                    MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                                    RoundedCornerShape(12.dp)
                                )
                                .padding(12.dp)
                                .testTag("feature_request_fallback_card"),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Alıcı: ${currentFallback.recipient}",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = SoykenGold
                            )
                            Text(
                                text = "Konu: ${currentFallback.subject}",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 4.dp),
                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                            )
                            Text(
                                text = currentFallback.body,
                                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (copiedConfirmed) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = SoykenGold,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "Talep metni panoya kopyalandı.",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = SoykenGold
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .soykenTvFocus(RoundedCornerShape(12.dp))
                                .testTag("feature_request_fallback_close_button"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Kapat", fontWeight = FontWeight.SemiBold)
                        }

                        Button(
                            onClick = {
                                val copied = copyFeatureRequestFallbackToClipboard(context, currentFallback)
                                if (copied) {
                                    copiedConfirmed = true
                                }
                            },
                            modifier = Modifier
                                .weight(1.3f)
                                .height(48.dp)
                                .soykenTvFocus(RoundedCornerShape(12.dp))
                                .testTag("feature_request_copy_button"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SoykenGold,
                                contentColor = Color.Black
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Metni Kopyala", fontWeight = FontWeight.Bold)
                        }
                    }
                } else {
                    // Main Request Form View
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        // 1. Request Type Selection
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Talep Türü",
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                FeatureRequestType.entries.forEach { type ->
                                    val isSelected = selectedType == type
                                    val chipShape = RoundedCornerShape(12.dp)
                                    Box(
                                        modifier = Modifier
                                            .heightIn(min = 42.dp)
                                            .clip(chipShape)
                                            .background(
                                                if (isSelected) {
                                                    SoykenGold.copy(alpha = 0.2f)
                                                } else {
                                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                                }
                                            )
                                            .border(
                                                width = if (isSelected) 1.5.dp else 1.dp,
                                                color = if (isSelected) {
                                                    SoykenGold
                                                } else {
                                                    MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                                                },
                                                shape = chipShape
                                            )
                                            .soykenTvFocus(chipShape)
                                            .clickable(role = Role.RadioButton) {
                                                selectedType = type
                                            }
                                            .padding(horizontal = 14.dp, vertical = 10.dp)
                                            .testTag(type.testTag),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = type.label,
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                            ),
                                            color = if (isSelected) {
                                                SoykenGold
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        // 2. Content Name / Subject (Required)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "İçerik Adı / Konu *",
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            OutlinedTextField(
                                value = contentTitle,
                                onValueChange = {
                                    contentTitle = it
                                    if (validationError != null && it.isNotBlank()) {
                                        validationError = null
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("feature_request_title_input"),
                                placeholder = {
                                    Text(
                                        text = selectedType.contentHint,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                    )
                                },
                                singleLine = true,
                                isError = validationError != null,
                                supportingText = validationError?.let { err ->
                                    {
                                        Text(
                                            text = err,
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = SoykenGold,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)
                                )
                            )
                        }

                        // 3. Additional Note (Optional)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Ek Açıklama (İsteğe Bağlı)",
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )

                            OutlinedTextField(
                                value = additionalNote,
                                onValueChange = { additionalNote = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 96.dp)
                                    .testTag("feature_request_note_input"),
                                placeholder = {
                                    Text(
                                        text = "Eklemek istediğiniz detayları yazabilirsiniz...",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                    )
                                },
                                maxLines = 4,
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = SoykenGold,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)
                                )
                            )
                        }

                        Text(
                            text = "Gönderime dokunduğunuzda cihazınızdaki e-posta uygulamasında hazır taslak açılır. Kişisel veri, cihaz kimliği veya M3U adresleriniz eklenmez.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))

                    // Action Buttons
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .soykenTvFocus(RoundedCornerShape(12.dp))
                                .testTag("feature_request_cancel_button"),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Vazgeç", fontWeight = FontWeight.SemiBold)
                        }

                        Button(
                            onClick = {
                                val validation = validateFeatureRequestInput(contentTitle)
                                if (!validation.isValid) {
                                    validationError = validation.errorMessage
                                    return@Button
                                }
                                when (
                                    val result = dispatchFeatureRequestEmail(
                                        context = context,
                                        requestType = selectedType,
                                        contentTitle = contentTitle,
                                        additionalNote = additionalNote
                                    )
                                ) {
                                    is FeatureRequestDispatchResult.EmailClientOpened -> {
                                        onDismiss()
                                        onEmailClientOpened(
                                            "E-posta taslağı hazırlandı (${result.recipient}). Göndermek için e-posta uygulamanızda Gönder butonuna dokunun."
                                        )
                                    }

                                    is FeatureRequestDispatchResult.NoEmailClientFallback -> {
                                        fallbackState = result
                                        copiedConfirmed = false
                                    }
                                }
                            },
                            modifier = Modifier
                                .weight(1.45f)
                                .height(48.dp)
                                .soykenTvFocus(RoundedCornerShape(12.dp))
                                .testTag("feature_request_submit_button"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = SoykenGold,
                                contentColor = Color.Black
                            )
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("E-posta ile Gönder", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}
