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
    val paragraphs: List<String>,
    val bullets: List<String> = emptyList()
)

data class PrivacyPolicyDocument(
    val language: PrivacyPolicyLanguage,
    val dialogTitle: String,
    val heroSubtitle: String,
    val lastUpdatedLabel: String,
    val lastUpdatedDate: String,
    val introSummary: String,
    val closeButtonLabel: String,
    val closeIconDescription: String,
    val sections: List<PrivacyPolicySection>
)

/**
 * Single source of truth for the Soyken Play v40.0 bilingual (TR / EN) Privacy Policy.
 * Mirrors `privacy-policy.html` verbatim so in-app and GitHub Pages policies stay in sync.
 */
object PrivacyPolicyContent {

    const val APP_NAME = "Soyken Play"
    const val PACKAGE_NAME = "com.aistudio.soykenplay.txvqen"
    const val POLICY_VERSION = "40.0"
    const val CONTACT_EMAIL = "polazmaison@gmail.com"
    const val LAST_UPDATED_TR = "2 Aralık 2026"
    const val LAST_UPDATED_EN = "December 2, 2026"
    const val CENTRAL_M3U_NAME = "VİP"
    const val CENTRAL_M3U_SOURCE_ID = "soyken://central-github-m3u"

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
        heroSubtitle = "Soyken Play v40.0 • com.aistudio.soykenplay.txvqen",
        lastUpdatedLabel = "Son Güncelleme",
        lastUpdatedDate = LAST_UPDATED_TR,
        introSummary = "Soyken Play, temel medya oynatıcı işlevlerini hesap oluşturmadan cihazınızda yerel olarak sunar. Soyken Premium, Birlikte İzle (Watch Party), Merkezi VİP M3U listesi veya Soyken Smart Connect 2.0 özelliklerini kullandığınızda yalnızca ilgili işlevin çalışması için gerekli veriler işlenir. Uygulama kişisel verileri reklam amacıyla kullanmaz, reklam SDK'sı içermez ve kullanıcı verilerini üçüncü taraflara satmaz.",
        closeButtonLabel = "Anladım",
        closeIconDescription = "Gizlilik politikasını kapat",
        sections = listOf(
            PrivacyPolicySection(
                id = "local-data",
                number = "1",
                title = "Cihazda Yerel Olarak Saklanan Veriler",
                paragraphs = listOf(
                    "Kişisel medya deneyiminize ait veriler cihazınızdaki yerel Room veritabanında (soyken_play.db) ve yerel uygulama tercihlerinde (SharedPreferences) saklanır. Kişisel M3U oynatma listeleriniz, yayın bağlantılarınız ve izleme geçmişiniz Soyken Play sunucularına aktarılmaz."
                ),
                bullets = listOf(
                    "Yerel Room veritabanı: İçe aktarılan M3U/M3U8 oynatma listeleri, kanal/film/dizi kayıtları, favoriler, kaldığınız yerden izleme ilerlemesi ve program hatırlatıcıları.",
                    "Yerel uygulama tercihleri: Karanlık/Açık tema, bildirim ayarı, arka planda mini oynatma (PiP), Turbo hızlı bağlantı, Smart Category sabitleme/sıralama tercihleri, Watch Party sohbet/Danmaku görünüm ayarları ve Merkezi VİP M3U eşitleme üst verileri (ETag, Last-Modified, SHA-256).",
                    "Android yedekleme notu: Uygulama standart Android yedekleme (allowBackup) yapılandırmasına sahiptir; cihazınızda Android otomatik yedekleme açıksa yerel tercih ve veritabanı dosyaları Android sistem politikasına tabi olabilir."
                )
            ),
            PrivacyPolicySection(
                id = "google-auth",
                number = "2",
                title = "Google ile Giriş ve Firebase Authentication",
                paragraphs = listOf(
                    "Soyken Play'de temel medya oynatma için giriş yapmak zorunlu değildir. Soyken Premium abonelik doğrulaması veya Birlikte İzle (Watch Party) özelliklerini kullanmak istediğinizde Android Credential Manager üzerinden Google ile Giriş ve Firebase Authentication kullanılır. Anonim giriş kullanılmaz."
                ),
                bullets = listOf(
                    "İşlenen veriler: Firebase Kullanıcı Kimliği (UID), Google hesabınıza ait e-posta adresi, görünen ad (displayName) ve oturum doğrulama belirteci (Firebase ID Token).",
                    "Kullanım amacı: Hesap doğrulaması, Premium abonelik haklarının hesabınızla eşleştirilmesi ve Birlikte İzle odalarında katılımcı kimliğinin gösterilmesi.",
                    "Oturum kapatma: Uygulama içinden çıkış yaptığınızda cihazdaki aktif oturum ve yerel abonelik önbelleği temizlenir."
                )
            ),
            PrivacyPolicySection(
                id = "billing-rtdn-appcheck",
                number = "3",
                title = "Google Play Billing, Abonelik Doğrulaması, RTDN ve Firebase App Check",
                paragraphs = listOf(
                    "Soyken Premium abonelik satın alma, yenileme ve iptal işlemleri Google Play Billing altyapısı üzerinden yürütülür. Kredi kartı veya banka bilgileriniz Soyken Play tarafından görülmez ve saklanmaz."
                ),
                bullets = listOf(
                    "Sunucu taraflı doğrulama ve Google Play Developer API: Satın alma veya geri yükleme sonrasında satın alma belirteci (purchaseToken) ve ürün kimliği (soyken_premium) HTTPS üzerinden Firebase Cloud Functions (verifyPlaySubscription) servisine iletilir ve Google Play Developer API (Subscriptions V2) ile doğrulanır.",
                    "RTDN (Real-Time Developer Notifications): Abonelik yenileme, iptal, askıya alma veya iade durumları Google Play RTDN (Cloud Pub/Sub -> playRtdnWebhook) bildirimleriyle sunucuda güncellenir.",
                    "Firestore kayıtları: Doğrulanan abonelik hakları Firestore üzerindeki kullanıcı kaydında (/users/{uid}/entitlements/premium), satın alma belirtecinin SHA-256 özeti ile hesap eşleşmesi (/play_purchase_tokens) ve tekrar önleme RTDN olay kayıtları (/play_rtdn_events) sunucu tarafında saklanır.",
                    "Yerel çevrimdışı önbellek: Doğrulanan abonelik durumu, kısa süreli çevrimdışı kullanım için cihazda en fazla 24 saat süreyle yerel önbellekte tutulabilir.",
                    "Firebase App Check ve Play Integrity: Sürüm derlemelerinde sunucu isteklerinin gerçek Soyken Play uygulamasından geldiğini doğrulamak ve kötüye kullanımı önlemek için Google Play Integrity tabanlı Firebase App Check belirteci (X-Firebase-AppCheck) kullanılır."
                )
            ),
            PrivacyPolicySection(
                id = "watch-party",
                number = "4",
                title = "Birlikte İzle (Watch Party), Sohbet ve Danmaku",
                paragraphs = listOf(
                    "Birlikte İzle özelliği, katılımcıların oynatma durumunu eşzamanlı takip etmesini ve oda içinde canlı sohbet / kayan mesaj (Danmaku) paylaşmasını sağlar. Oda kurmak için aktif Soyken Premium gerekir; 6 haneli davet koduyla katılmak Google ile giriş yapan tüm kullanıcılara ücretsizdir."
                ),
                bullets = listOf(
                    "Firestore verileri: Oda meta bilgileri, katılımcı listesi (UID, görünen ad, oda rolü) ve oda içi sohbet / Danmaku mesajları (watch_party_rooms, participants, messages).",
                    "Realtime Database verileri: Aktif odanın oynatma eşzamanlama durumu (oynat/duraklat, zaman konumu, hız, canlı gecikme), son 50 senkronizasyon olayı ve katılımcıların çevrimiçi / bağlantı durumu (presence, connectionStatus).",
                    "İçerik meta bilgisi sınırı: Yalnızca içerik başlığı, türü (Canlı TV / VOD), kategori veya EPG ipucu paylaşılır. Yayın adresleriniz (stream URL), M3U bağlantılarınız, kullanıcı adlarınız veya şifreleriniz Watch Party sunucularına kesinlikle gönderilmez ve kaydedilmez.",
                    "Katılımcı görünürlüğü: Oda içinde paylaştığınız görünen adınız, çevrimiçi durumunuz ve sohbet / Danmaku mesajlarınız yalnızca aynı aktif odadaki diğer katılımcılar tarafından görülür."
                )
            ),
            PrivacyPolicySection(
                id = "central-m3u",
                number = "5",
                title = "Merkezi GitHub VİP M3U Listesi ve Otomatik Güncellemeler",
                paragraphs = listOf(
                    "Ayarlar menüsündeki \"Güncel M3U Listesini Yükle\" seçeneği tüm kullanıcılara açıktır ve ücretsiz kullanıcıların mevcut 1 oynatma listesi limitine dahildir (Seçenek B). Kullanıcı bu seçeneğe dokunmadıkça herhangi bir indirme veya otomatik güncelleme başlatılmaz."
                ),
                bullets = listOf(
                    "Tek dokunuşla indirme ve yerel kayıt: İsteğiniz üzerine herkese açık GitHub RAW HTTPS bağlantısından (raw.githubusercontent.com) M3U dosyası indirilir ve cihazınıza yerel \"VİP\" listesi (soyken://central-github-m3u) olarak kaydedilir.",
                    "Otomatik ve manuel güncellemeler: \"VİP\" listesi cihazınızda bulunduğu sürece uygulama açılışında, uygun aralıklarla ön plana dönüşte (en az 6 saat aralıkla), WorkManager arka plan göreviyle yaklaşık 6 saatte bir ve butona tekrar dokunduğunuzda manuel olarak ETag, Last-Modified ve SHA-256 kontrolü yapılır.",
                    "Kimlik bilgisiz istek: GitHub istekleri Smart Connect 2.0'dan izole ayrı bir HTTPS istemcisiyle yapılır; Google hesabınız, Firebase UID, e-posta adresi veya cihaz kimliği gönderilmez.",
                    "Güncellemelerin durdurulması: \"VİP\" listesini sildiğinizde bekleyen otomatik güncellemeler iptal edilir ve yerel senkronizasyon kayıtları temizlenir.",
                    "Üçüncü taraf sunucu ve içerik uyarısı: GitHub sunucuları ve CDN altyapısı, standart ağ bağlantısının gereği olarak IP adresinizi ve HTTP bağlantı üst verilerini kendi gizlilik politikası kapsamında işleyebilir. Merkezi M3U dosyası herkese açıktır; yalnızca dağıtım yetkisine sahip olunan içerikler kullanılmalıdır."
                )
            ),
            PrivacyPolicySection(
                id = "smart-connect",
                number = "6",
                title = "Soyken Smart Connect 2.0 ve DNS Gizliliği",
                paragraphs = listOf(
                    "Soyken Smart Connect 2.0, medya yayın bağlantılarının açılış hızını ve kararlılığını artırmak için VPN veya proxy kullanmadan otomatik DNS hız ölçümü ve alternatif DNS sağlayıcısına otomatik geçiş uygular."
                ),
                bullets = listOf(
                    "Kaynak kodda tanımlı aktif DNS sağlayıcıları: Android SYSTEM DNS, şifreli DoH/DoT öncelikli Cloudflare, Google, Quad9 ve AdGuard Filtresiz DNS (AdGuard Unfiltered), ayrıca yalnızca yedek (fallback) olarak klasik UDP/TCP 53 kullanan Comodo ve OpenDNS.",
                    "Şifreli DNS önceliği ve klasik fallback: Şifreli DNS (DoH ve DoT) her zaman önceliklidir. Klasik DNS (Comodo / OpenDNS UDP/TCP 53) yalnızca şifreli sağlayıcıların geçici olarak erişilemediği durumlarda devreye girer; TLS doğrulama hatasında şifresiz DNS'e düşüş yapılmaz.",
                    "VPN ve Android Özel DNS koruması: Cihazda aktif bir VPN veya Android Özel DNS (Private DNS) algılandığında ya da yerel ağ (LAN) alan adlarında harici DNS sağlayıcıları otomatik olarak devre dışı bırakılır ve yalnızca Android SYSTEM DNS kullanılır.",
                    "Sorgu kapsamı ve harici sağlayıcılar: Harici DNS sağlayıcılarına yalnızca oynatılacak medya sunucusunun alan adı (hostname) iletilir; tam yayın adresleri, kullanıcı adları, şifreler, belirteçler veya çerezler DNS önbelleğinde saklanmaz. Sorgu gönderilen harici DNS sağlayıcıları, ağ bağlantısının doğası gereği IP adresinizi ve DNS sorgu bilgilerini kendi gizlilik politikalarına göre işleyebilir."
                )
            ),
            PrivacyPolicySection(
                id = "support-email",
                number = "7",
                title = "İstek & Öneri ve Sorun Bildir",
                paragraphs = listOf(
                    "\"İstek & Öneri\" ve \"Sorun Bildir\" özellikleri kullanıcı tarafından başlatılan e-posta mekanizmasıyla (Android ACTION_SENDTO ve mailto:polazmaison@gmail.com) çalışır. Uygulama arka planda kendi sunucusuna e-posta göndermez; cihazınızdaki e-posta uygulamasında bir taslak hazırlar ve gönderim yalnızca sizin onayınızla gerçekleşir. E-posta uygulaması bulunmayan cihazlarda (ör. Android TV) hazırlanan metni panoya kopyalama alternatifi sunulur."
                ),
                bullets = listOf(
                    "İstek & Öneri taslağı: Yalnızca seçtiğiniz talep türü (Kanal isteği, Film isteği, Dizi isteği, Özellik önerisi, Diğer), yazdığınız içerik adı/konu, isteğe bağlı ek açıklama ve uygulama sürümü eklenir. Kişisel hesap bilgisi, Firebase UID, cihaz modeli, cihaz kimliği veya M3U bağlantıları eklenmez.",
                    "Sorun Bildir taslağı: Seçtiğiniz sorun türü, isteğe bağlı notunuz, seçili kanal bilgileri (kanal numarası, adı, kategorisi, yerel kayıt ID'si ve temizlenmiş yayın bağlantısı), oynatma listesi adı, tespit edilen mükerrer kanallar, aktif oynatıcı hata metni, uygulama sürümü, cihaz üreticisi/modeli, Android sürümü ve bildirim zamanı taslağa eklenir. Gönderim öncesinde e-posta uygulamanızda içeriği inceleyebilir veya düzenleyebilirsiniz.",
                    "İşleme amacı: Gönüllü olarak polazmaison@gmail.com adresine ilettiğiniz destek e-postaları yalnızca talebinizi değerlendirmek, teknik sorunu incelemek ve size yanıt vermek amacıyla işlenir."
                )
            ),
            PrivacyPolicySection(
                id = "permissions",
                number = "8",
                title = "Uygulama İzinleri",
                paragraphs = listOf(
                    "Soyken Play yalnızca çalışması için gerekli Android izinlerini talep eder; konum, kamera, mikrofon, rehber veya geniş depolama izinleri istemez."
                ),
                bullets = listOf(
                    "INTERNET: Medya akışlarını oynatmak, Firebase hizmetlerine ve Google Play abonelik doğrulamasına bağlanmak, isteğe bağlı Merkezi VİP M3U listesini indirmek ve Smart Connect DNS çözümlemesi yapmak için.",
                    "ACCESS_NETWORK_STATE: Ağ bağlantısını, çevrimdışı durumunu ve aktif VPN / Android Özel DNS yapılandırmasını algılamak için.",
                    "POST_NOTIFICATIONS: Kullanıcı tarafından kurulan program hatırlatıcılarını ve medya oynatma bildirimlerini göstermek için.",
                    "VIBRATE: Planlanan program hatırlatma bildirimlerinde titreşim desteği için.",
                    "WAKE_LOCK: Video oynatımı sırasında ekranın ve oynatıcının kesintisiz çalışmasını sağlamak için."
                )
            ),
            PrivacyPolicySection(
                id = "security-retention",
                number = "9",
                title = "Veri Güvenliği ve Veri Saklama Süreleri",
                paragraphs = listOf(
                    "Firebase Authentication, Firestore, Realtime Database, Cloud Functions, Google Play Billing doğrulaması ve Merkezi GitHub M3U indirmeleri aktarım sırasında HTTPS/TLS kullanır. Buna karşın kullanıcının kendi eklediği şifresiz (HTTP) medya yayın akışları ve şifreli DNS erişilemediğinde devreye giren klasik UDP/TCP 53 DNS sorguları şifrelenmemiş olabilir. Bulut fonksiyonlarının (Cloud Shell / canlı Firebase ortamı) çalışma yapılandırması istemci sürümünden bağımsız olarak güncellenebilir."
                ),
                bullets = listOf(
                    "Yerel Room veritabanı ve uygulama tercihleri: Siz silene, uygulama verilerini temizleyene veya uygulamayı kaldırana kadar cihazınızda kalır. Yerel Premium çevrimdışı önbelleği en fazla 24 saat geçerlidir ve çıkışta temizlenir.",
                    "Firebase Authentication, Firestore abonelik ve RTDN kayıtları: Hesap doğrulaması, abonelik hak yönetimi ve tekrar/dolandırıcılık koruması kapsamında ilgili Firebase / Google Cloud projelerinde saklanır; kod içinde tanımlı otomatik silme süresi (TTL) bulunmamaktadır.",
                    "Watch Party verileri: Oda kapatıldığında Realtime Database üzerindeki canlı oynatma ve çevrimiçi durum (presence) kayıtları kaldırılır (aktif odada senkronizasyon olayları en fazla son 50 kayıtla sınırlandırılır). Firestore üzerindeki kapatılan oda ve sohbet kayıtları için istemci veya fonksiyon kodunda tanımlı otomatik silme süresi bulunmamaktadır.",
                    "Cloud Functions günlükleri: Hata ayıklama ve güvenlik izleme amaçlı teknik sunucu günlükleri (ham belirteç ve anahtarlar maskelenerek; UID, durum kodu ve özet öneki içerebilir) Google Cloud Logging varsayılan saklama politikasına tabidir.",
                    "Destek e-postaları: polazmaison@gmail.com adresine gönderdiğiniz iletiler talebin sonuçlandırılması ve destek takibi için gerekli olduğu sürece saklanır."
                )
            ),
            PrivacyPolicySection(
                id = "rights-contact",
                number = "10",
                title = "Kullanıcı Gizlilik Hakları ve İletişim",
                paragraphs = listOf(
                    "Yerel oynatma listelerinizi, favorilerinizi, hatırlatıcılarınızı ve uygulama tercihlerinizi istediğiniz zaman uygulama içinden veya Android sistem ayarlarından silebilir, Google hesabınızdan çıkış yapabilir ve aboneliklerinizi Google Play üzerinden yönetebilirsiniz."
                ),
                bullets = listOf(
                    "Mevcut sürüm durumu: Soyken Play 40.0 sürümünde uygulama içi otomatik hesap silme ekranı veya otomatik hesap silme servisi bulunmamaktadır.",
                    "Gizlilik talepleri ve iletişim: Kişisel verileriniz hakkında bilgi alma, düzeltme veya manuel veri/hesap kaldırma talepleriniz ve tüm gizlilik sorularınız için bizimle e-posta üzerinden iletişime geçebilirsiniz.",
                    "İletişim e-posta adresi: polazmaison@gmail.com",
                    "Yayın ve telif notu: Soyken Play bir medya oynatıcıdır; kullanıcılar yalnızca yasal ve dağıtım/izleme yetkisine sahip oldukları içerikleri kullanmakla yükümlüdür."
                )
            )
        )
    )

    val englishDocument: PrivacyPolicyDocument = PrivacyPolicyDocument(
        language = PrivacyPolicyLanguage.EN,
        dialogTitle = "Privacy Policy",
        heroSubtitle = "Soyken Play v40.0 • com.aistudio.soykenplay.txvqen",
        lastUpdatedLabel = "Last Updated",
        lastUpdatedDate = LAST_UPDATED_EN,
        introSummary = "Soyken Play provides core media playback locally on your device without requiring an account. When you use Soyken Premium, Watch Party, the centralized VİP M3U list, or Soyken Smart Connect 2.0, only the data required for those features is processed. The app does not use personal data for advertising, includes no advertising SDKs, and does not sell user data to third parties.",
        closeButtonLabel = "Close",
        closeIconDescription = "Close privacy policy",
        sections = listOf(
            PrivacyPolicySection(
                id = "local-data",
                number = "1",
                title = "Data Stored Locally on Your Device",
                paragraphs = listOf(
                    "Your personal media data is stored locally in the on-device Room database (soyken_play.db) and local app preferences (SharedPreferences). Your personal M3U playlists, stream URLs, and watch history are not uploaded to Soyken Play servers."
                ),
                bullets = listOf(
                    "Local Room database: Imported M3U/M3U8 playlists, channels/movies/series records, favorites, playback resume progress, and program reminders.",
                    "Local app preferences: Dark/Light theme, notification toggle, background mini-player (PiP), Turbo fast connect, Smart Category pinned/recent/sort preferences, Watch Party chat/Danmaku display settings, and centralized VİP M3U sync metadata (ETag, Last-Modified, SHA-256).",
                    "Android backup note: The app declares standard Android backup support (allowBackup); if Android Auto Backup is enabled on your device, local database and preference files may be subject to Android system backup behavior."
                )
            ),
            PrivacyPolicySection(
                id = "google-auth",
                number = "2",
                title = "Google Sign-In and Firebase Authentication",
                paragraphs = listOf(
                    "Signing in is not required for standard local playback. When you choose to use Soyken Premium subscription verification or Watch Party, authentication is handled via Google Sign-In (Android Credential Manager) and Firebase Authentication. Anonymous authentication is not used."
                ),
                bullets = listOf(
                    "Processed data: Firebase User ID (UID), Google account email address, display name (displayName), and session authentication token (Firebase ID Token).",
                    "Purpose: Account authentication, linking verified Premium entitlements to your account, and identifying participants inside Watch Party rooms.",
                    "Sign-out: Signing out clears the active local session and cached Premium entitlement state on your device."
                )
            ),
            PrivacyPolicySection(
                id = "billing-rtdn-appcheck",
                number = "3",
                title = "Google Play Billing, Subscription Verification, RTDN, and Firebase App Check",
                paragraphs = listOf(
                    "Soyken Premium purchases, renewals, and cancellations are processed exclusively by Google Play Billing. Soyken Play never accesses or stores credit card or banking details."
                ),
                bullets = listOf(
                    "Server-side verification & Google Play Developer API: After purchase or restore, the purchase token (purchaseToken) and product ID (soyken_premium) are sent over HTTPS to Firebase Cloud Functions (verifyPlaySubscription) and verified via Google Play Developer API (Subscriptions V2).",
                    "RTDN (Real-Time Developer Notifications): Renewals, cancellations, holds, and refunds are synchronized server-side via Google Play RTDN (Cloud Pub/Sub -> playRtdnWebhook).",
                    "Firestore records: Verified entitlements are stored under /users/{uid}/entitlements/premium, along with server-only SHA-256 purchase token mappings (/play_purchase_tokens) and RTDN idempotency event records (/play_rtdn_events).",
                    "Local offline cache: Verified subscription status may be cached locally on-device for up to 24 hours to support brief offline usage.",
                    "Firebase App Check & Play Integrity: Release builds use Google Play Integrity via Firebase App Check (X-Firebase-AppCheck header) to verify authentic app requests and prevent abuse."
                )
            ),
            PrivacyPolicySection(
                id = "watch-party",
                number = "4",
                title = "Watch Party, Chat, and Danmaku",
                paragraphs = listOf(
                    "Watch Party lets participants synchronize playback state and exchange live room chat / floating Danmaku messages. Hosting a room requires active Soyken Premium; joining with a 6-character invite code is free for signed-in Google users."
                ),
                bullets = listOf(
                    "Firestore data: Room metadata, participant list (UID, display name, role), and room chat / Danmaku messages (watch_party_rooms, participants, messages).",
                    "Realtime Database data: Live playback synchronization state (play/pause, position, speed, live offset), the latest 50 sync events, and participant online/connection presence (presence, connectionStatus).",
                    "Strict stream privacy boundary: Only content metadata (title, type LIVE_TV/VOD, category or EPG hint) is shared. Your IPTV stream URLs, M3U links, usernames, or passwords are never transmitted to or stored on Watch Party servers.",
                    "Participant visibility: Your display name, online status, and chat / Danmaku messages are visible only to active participants inside the same room."
                )
            ),
            PrivacyPolicySection(
                id = "central-m3u",
                number = "5",
                title = "Centralized GitHub VİP M3U List and Automatic Updates",
                paragraphs = listOf(
                    "The \"Güncel M3U Listesini Yükle\" option in Settings is available to all users and counts toward free users' existing 1-playlist limit (Option B). No download or automatic update occurs unless you explicitly choose to install it."
                ),
                bullets = listOf(
                    "One-tap download & local storage: Upon your request, the M3U file is downloaded over HTTPS from the public GitHub RAW URL (raw.githubusercontent.com) and stored locally in Room as \"VİP\" (soyken://central-github-m3u).",
                    "Automatic and manual updates: While \"VİP\" remains installed, the app checks for changes on launch, on foreground return (minimum 6-hour interval), via periodic WorkManager background sync (~6 hours), and on manual tap using ETag, Last-Modified, and SHA-256 checks.",
                    "No identity identifiers sent: GitHub requests use a dedicated isolated HTTPS client separate from Smart Connect 2.0 and never transmit your Google account, Firebase UID, email address, or device ID.",
                    "Stopping updates: Removing the \"VİP\" playlist cancels pending background updates and clears local sync metadata.",
                    "Third-party hosting & content notice: GitHub servers and CDN infrastructure may process your IP address and standard HTTP connection metadata under GitHub's privacy policy. The central M3U file is publicly hosted; only content authorized for distribution should be used."
                )
            ),
            PrivacyPolicySection(
                id = "smart-connect",
                number = "6",
                title = "Soyken Smart Connect 2.0 and DNS Privacy",
                paragraphs = listOf(
                    "Soyken Smart Connect 2.0 performs automatic DNS speed benchmarking and automatic fallback switching between DNS providers to improve media playback startup and stability without using a VPN or proxy."
                ),
                bullets = listOf(
                    "Active DNS providers verified in source code: Android SYSTEM DNS; encrypted DoH/DoT-first providers Cloudflare, Google, Quad9, and AdGuard Unfiltered DNS; and classic UDP/TCP 53 fallback-only providers Comodo and OpenDNS.",
                    "Encrypted DNS priority & classic fallback: Encrypted DNS (DoH and DoT) is always prioritized. Classic DNS (Comodo / OpenDNS over UDP/TCP 53) is used only when encrypted providers are temporarily unreachable, and never on TLS verification errors.",
                    "VPN & Android Private DNS protection: Whenever an active VPN or Android Private DNS is detected (or for local/LAN domains), external DNS providers are automatically disabled and only Android SYSTEM DNS is used.",
                    "Query scope & external providers: Only media server hostnames are resolved; full stream URLs, usernames, passwords, tokens, or cookies are never stored in the DNS cache. External DNS providers queried may process your IP address and DNS lookup metadata under their own privacy policies."
                )
            ),
            PrivacyPolicySection(
                id = "support-email",
                number = "7",
                title = "Feature Requests & Suggestions and Issue Reporting",
                paragraphs = listOf(
                    "Both \"İstek & Öneri\" (Feature Requests & Suggestions) and \"Sorun Bildir\" (Issue Reporting) operate as user-initiated email flows using Android ACTION_SENDTO (mailto:polazmaison@gmail.com). The app does not send emails silently via a backend mail server; it prepares a draft in your own email app and sends it only if you confirm. On devices without an email client (such as Android TV), a clipboard copy alternative is provided."
                ),
                bullets = listOf(
                    "Feature Requests & Suggestions draft: Includes only your selected request type (Channel request, Movie request, Series request, Feature suggestion, Other), the subject/content title you enter, optional additional notes, and the app version. Personal account info, Firebase UID, device model, device IDs, and M3U URLs are not included.",
                    "Issue Reporting draft: Includes your selected issue type, optional note, selected channel metadata (channel number, name, category, local record ID, and cleaned stream URL), playlist name, detected duplicate channels, active player error text, app version, device manufacturer/model, Android version, and timestamp. You can review or edit all fields in your email app before sending.",
                    "Purpose of processing: Support emails you voluntarily send to polazmaison@gmail.com are used solely to review, troubleshoot, and respond to your inquiry."
                )
            ),
            PrivacyPolicySection(
                id = "permissions",
                number = "8",
                title = "App Permissions",
                paragraphs = listOf(
                    "Soyken Play requests only the Android permissions required for core functionality and does not request location, camera, microphone, contacts, or broad storage permissions."
                ),
                bullets = listOf(
                    "INTERNET: Streaming user-added media, connecting to Firebase services and Google Play subscription verification, downloading the optional centralized VİP M3U list, and Smart Connect DNS resolution.",
                    "ACCESS_NETWORK_STATE: Detecting network connectivity, offline states, and active VPN / Android Private DNS configurations.",
                    "POST_NOTIFICATIONS: Delivering user-scheduled program reminders and media playback notifications.",
                    "VIBRATE: Providing vibration feedback for scheduled program reminder notifications.",
                    "WAKE_LOCK: Keeping the screen and playback engine active during video playback."
                )
            ),
            PrivacyPolicySection(
                id = "security-retention",
                number = "9",
                title = "Data Security and Retention",
                paragraphs = listOf(
                    "Firebase Authentication, Firestore, Realtime Database, Cloud Functions, Google Play Billing verification, and centralized GitHub M3U downloads use HTTPS/TLS in transit. However, user-added unencrypted HTTP media streams and rare classic UDP/TCP 53 DNS fallback lookups may be unencrypted. Live cloud backend configurations (Cloud Shell / deployed Firebase environment) may operate independently of client builds."
                ),
                bullets = listOf(
                    "Local Room database & app preferences: Retained on your device until you delete them, clear app data, or uninstall the app. The local Premium offline cache is valid for up to 24 hours and is cleared on sign-out.",
                    "Firebase Authentication, Firestore subscription & RTDN records: Retained within Firebase / Google Cloud infrastructure to maintain authentication, subscription entitlements, and anti-replay protection; no automated TTL expiration is currently configured in source code.",
                    "Watch Party data: When a room closes, live Realtime Database playback and presence data are removed (sync events are capped at the latest 50 while active). Closed Firestore room and message documents do not currently have an automated deletion TTL configured in source code.",
                    "Cloud Functions logs: Operational and security logs (with raw tokens/keys redacted; may include UID, status codes, and token hash prefixes) follow default Google Cloud Logging retention settings.",
                    "Support emails: Messages voluntarily sent to polazmaison@gmail.com are retained only as long as needed to handle and follow up on your support request."
                )
            ),
            PrivacyPolicySection(
                id = "rights-contact",
                number = "10",
                title = "User Privacy Rights and Contact",
                paragraphs = listOf(
                    "You may delete your local playlists, favorites, reminders, and preferences at any time inside the app or via Android system settings, sign out of your Google account in the app, and manage or cancel subscriptions via Google Play."
                ),
                bullets = listOf(
                    "Current release scope: Soyken Play v40.0 does not currently provide an in-app automated account deletion flow or automated account deletion backend.",
                    "Privacy inquiries & requests: To ask questions about your data or request manual review, correction, or removal of cloud records associated with your account, please contact us by email.",
                    "Contact email: polazmaison@gmail.com",
                    "Media & copyright notice: Soyken Play is a media player; users are responsible for using only lawful content that they are authorized to access or distribute."
                )
            )
        )
    )
}
