package com.example.ui.components

import java.util.Locale

enum class PrivacyPolicyLanguage(
    val code: String,
    val label: String
) {
    TR(code = "tr", label = "Türkçe"),
    EN(code = "en", label = "English")
}

data class PrivacyPolicySection(
    val id: String,
    val number: String,
    val title: String,
    val paragraphs: List<String> = emptyList(),
    val bullets: List<String> = emptyList()
)

data class PrivacyPolicyDocument(
    val language: PrivacyPolicyLanguage,
    val dialogTitle: String,
    val heroTitle: String,
    val introSummary: String,
    val closeButtonLabel: String,
    val closeIconDescription: String,
    val sections: List<PrivacyPolicySection>
)

/**
 * Single source of truth for the simplified bilingual (TR / EN) Soyken Play Privacy Policy.
 * Keeps in-app and standalone `privacy-policy.html` content strictly in sync without version
 * numbers, contact email addresses, or last-updated dates.
 */
object PrivacyPolicyContent {

    const val APP_NAME = "Soyken Play"

    fun resolveDefaultLanguage(locale: Locale = Locale.getDefault()): PrivacyPolicyLanguage {
        return if (locale.language.equals("en", ignoreCase = true)) {
            PrivacyPolicyLanguage.EN
        } else {
            PrivacyPolicyLanguage.TR
        }
    }

    fun getDocument(language: PrivacyPolicyLanguage): PrivacyPolicyDocument {
        return when (language) {
            PrivacyPolicyLanguage.TR -> turkishDocument
            PrivacyPolicyLanguage.EN -> englishDocument
        }
    }

    val turkishDocument: PrivacyPolicyDocument = PrivacyPolicyDocument(
        language = PrivacyPolicyLanguage.TR,
        dialogTitle = "Gizlilik Politikası",
        heroTitle = APP_NAME,
        introSummary = "Soyken Play, temel medya oynatma işlevlerini hesap gerektirmeden cihazınızda yerel olarak sunar. Bulut tabanlı özellikleri kullandığınızda yalnızca ilgili özelliğin çalışması için gerekli veriler işlenir. Uygulama reklam göstermez ve verilerinizi satmaz.",
        closeButtonLabel = "Anladım",
        closeIconDescription = "Gizlilik politikasını kapat",
        sections = listOf(
            PrivacyPolicySection(
                id = "local-data",
                number = "1",
                title = "Cihazda Saklanan Veriler",
                paragraphs = listOf(
                    "Eklediğiniz M3U oynatma listeleri, kanallar, favoriler, izleme ilerlemesi, hatırlatıcılar ve uygulama tercihleri yalnızca cihazınızda yerel olarak saklanır. Kişisel listeleriniz ve yayın bağlantılarınız sunucularımıza aktarılmaz."
                )
            ),
            PrivacyPolicySection(
                id = "account-billing",
                number = "2",
                title = "Hesap ve Abonelik",
                paragraphs = listOf(
                    "Temel oynatma için giriş gerekmez. Premium abonelik veya Birlikte İzle kullanıldığında Google ile Giriş ve Firebase Authentication üzerinden temel hesap bilgileriniz yalnızca kimlik doğrulama amacıyla işlenir."
                ),
                bullets = listOf(
                    "Ödeme ve abonelik işlemleri Google Play tarafından yürütülür; kart bilgileriniz uygulamada saklanmaz.",
                    "Abonelik doğrulaması ve uygulama güvenliği için Firebase hizmetleri ile Google Play Integrity kullanılır."
                )
            ),
            PrivacyPolicySection(
                id = "watch-party",
                number = "3",
                title = "Birlikte İzle (Watch Party)",
                paragraphs = listOf(
                    "Birlikte İzle odalarında yalnızca eşzamanlı oynatma durumu, çevrimiçi bilgisi, görünen ad, içerik başlığı ve sohbet/Danmaku mesajları Firebase üzerinden paylaşılır. Kişisel yayın bağlantılarınız ve erişim bilgileriniz kesinlikle paylaşılmaz."
                )
            ),
            PrivacyPolicySection(
                id = "network-m3u",
                number = "4",
                title = "Merkezi M3U ve Akıllı Bağlantı",
                bullets = listOf(
                    "İsteğe bağlı Merkezi VİP M3U listesi yalnızca siz seçtiğinizde GitHub üzerinden HTTPS ile indirilir ve güncellenir; kimlik bilgileriniz gönderilmez.",
                    "Smart Connect, bağlantıyı hızlandırmak için şifreli DNS (DoH/DoT) öncelikli sorgular kullanır; yalnızca medya sunucusunun alan adını çözümler ve aktif VPN veya Android Özel DNS algılandığında sistem DNS'ine geçer."
                )
            ),
            PrivacyPolicySection(
                id = "permissions",
                number = "5",
                title = "Uygulama İzinleri",
                paragraphs = listOf(
                    "Uygulama yalnızca temel işlevler için gerekli izinleri kullanır: internet ve ağ durumu, hatırlatıcı bildirimleri, titreşim ve oynatma sırasında ekranı açık tutma. Konum, kamera, mikrofon veya rehber erişimi istenmez."
                )
            ),
            PrivacyPolicySection(
                id = "control-security",
                number = "6",
                title = "Veri Kontrolü ve Güvenlik",
                paragraphs = listOf(
                    "Bulut iletişimleri HTTPS/TLS ile korunur. Yerel listelerinizi ve tercihlerinizi dilediğiniz zaman uygulama içinden veya cihaz ayarlarından silebilir, hesabınızdan çıkış yapabilir ve aboneliklerinizi Google Play üzerinden yönetebilirsiniz."
                )
            )
        )
    )

    val englishDocument: PrivacyPolicyDocument = PrivacyPolicyDocument(
        language = PrivacyPolicyLanguage.EN,
        dialogTitle = "Privacy Policy",
        heroTitle = APP_NAME,
        introSummary = "Soyken Play provides core media playback locally on your device without requiring an account. When you use cloud-based features, only the data required for those features is processed. The app shows no ads and does not sell your data.",
        closeButtonLabel = "Close",
        closeIconDescription = "Close privacy policy",
        sections = listOf(
            PrivacyPolicySection(
                id = "local-data",
                number = "1",
                title = "Data Stored on Your Device",
                paragraphs = listOf(
                    "Your imported M3U playlists, channels, favorites, watch progress, reminders, and app preferences are stored locally on your device. Your personal playlists and stream links are never uploaded to our servers."
                )
            ),
            PrivacyPolicySection(
                id = "account-billing",
                number = "2",
                title = "Account and Subscriptions",
                paragraphs = listOf(
                    "Signing in is not required for standard playback. When using Premium or Watch Party, Google Sign-In and Firebase Authentication process your basic account identifiers solely for authentication."
                ),
                bullets = listOf(
                    "Payments and subscriptions are handled by Google Play; card details are never stored by the app.",
                    "Firebase services and Google Play Integrity are used for subscription verification and app security."
                )
            ),
            PrivacyPolicySection(
                id = "watch-party",
                number = "3",
                title = "Watch Party",
                paragraphs = listOf(
                    "Inside Watch Party rooms, only playback sync state, online presence, display name, content title, and chat/Danmaku messages are shared via Firebase. Your personal stream URLs and credentials are never shared."
                )
            ),
            PrivacyPolicySection(
                id = "network-m3u",
                number = "4",
                title = "Central M3U and Smart Connect",
                bullets = listOf(
                    "The optional central VİP M3U list is downloaded and updated over HTTPS from GitHub only when you choose to install it, without sending personal identifiers.",
                    "Smart Connect prioritizes encrypted DNS (DoH/DoT) to speed up playback, resolves only media server hostnames, and automatically defers to System DNS when a VPN or Android Private DNS is active."
                )
            ),
            PrivacyPolicySection(
                id = "permissions",
                number = "5",
                title = "App Permissions",
                paragraphs = listOf(
                    "The app uses only permissions essential to playback: internet and network state, reminder notifications, vibration, and keeping the screen awake during video playback. Location, camera, microphone, and contacts are never requested."
                )
            ),
            PrivacyPolicySection(
                id = "control-security",
                number = "6",
                title = "Your Control and Security",
                paragraphs = listOf(
                    "Cloud communications are protected with HTTPS/TLS. You can delete your local playlists and preferences anytime in the app or device settings, sign out of your account, and manage subscriptions through Google Play."
                )
            )
        )
    )
}
