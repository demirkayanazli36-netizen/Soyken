package com.example

import com.example.data.network.MediaNetworkClient
import com.example.data.network.MediaOkHttpDataSource
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

class MediaNetworkSystemDnsTest {

    @Before
    fun setUp() {
        MediaNetworkClient.resetToSystemDns()
    }

    @After
    fun tearDown() {
        MediaNetworkClient.resetToSystemDns()
    }

    @Test
    fun defaultMediaDnsUsesStandardSystemDns() {
        assertSame(Dns.SYSTEM, MediaNetworkClient.currentDnsResolver())
        val localhost = MediaNetworkClient.mediaDns.lookup("localhost")
        assertTrue(localhost.isNotEmpty())
        assertTrue(localhost.any { it.isLoopbackAddress })
    }

    @Test
    fun mediaHttpClientsPreserveCookiesRedirectsAndSystemDns() {
        val streamClient = MediaNetworkClient.createHttpClient(
            connectTimeoutMs = 6_000L,
            readTimeoutMs = 15_000L
        )
        assertSame(MediaNetworkClient.mediaDns, streamClient.dns)
        assertSame(MediaNetworkClient.sharedCookieJar, streamClient.cookieJar)
        assertSame(MediaNetworkClient.sharedConnectionPool, streamClient.connectionPool)
        assertTrue(streamClient.followRedirects)
        assertTrue(streamClient.followSslRedirects)
        assertTrue(streamClient.retryOnConnectionFailure)
        assertEquals(6_000, streamClient.connectTimeoutMillis)
        assertEquals(15_000, streamClient.readTimeoutMillis)

        val probeClient = MediaNetworkClient.createProbeHttpClient(
            connectTimeoutMs = 3_000L,
            readTimeoutMs = 3_500L,
            callTimeoutMs = 5_000L
        )
        assertSame(MediaNetworkClient.mediaDns, probeClient.dns)
        assertSame(MediaNetworkClient.sharedCookieJar, probeClient.cookieJar)
        assertSame(MediaNetworkClient.sharedConnectionPool, probeClient.connectionPool)
        assertTrue(probeClient.followRedirects)
        assertTrue(probeClient.followSslRedirects)
        assertFalse(probeClient.retryOnConnectionFailure)
        assertEquals(3_000, probeClient.connectTimeoutMillis)
        assertEquals(3_500, probeClient.readTimeoutMillis)
        assertEquals(5_000, probeClient.callTimeoutMillis)
    }

    @Test
    fun mediaOkHttpDataSourceFactoryCreatesConfiguredDataSource() {
        val factory = MediaOkHttpDataSource.Factory(
            connectTimeoutMs = 6_000L,
            readTimeoutMs = 15_000L
        ).apply {
            setUserAgent("SoykenPlayTest/1.0")
            setDefaultRequestProperties(
                mapOf(
                    "Referer" to "https://stream.example.org/",
                    "Origin" to "https://stream.example.org"
                )
            )
        }
        val dataSource = factory.createDataSource()
        assertNotNull(dataSource)
        assertTrue(dataSource is MediaOkHttpDataSource)
    }

    @Test
    fun futureDnsHookRoutesAlreadyCreatedClientsAndResetsCleanlyToSystemDns() {
        val client = MediaNetworkClient.createHttpClient()
        val expectedAddr = InetAddress.getByAddress("stream.example.org", byteArrayOf(198.toByte(), 51, 100, 10))
        val lookedUpHosts = mutableListOf<String>()

        MediaNetworkClient.setDnsResolver(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                lookedUpHosts.add(hostname)
                return listOf(expectedAddr)
            }
        })

        val resolved = client.dns.lookup("stream.example.org")
        assertEquals(listOf("stream.example.org"), lookedUpHosts)
        assertEquals(listOf(expectedAddr), resolved)

        MediaNetworkClient.resetToSystemDns()
        assertSame(Dns.SYSTEM, MediaNetworkClient.currentDnsResolver())
    }

    @Test
    fun legacyDnsPreferenceCleanupRemovesOnlyLegacyDnsKeysAndPreservesUserSettings() {
        val sampleKeys = listOf(
            "theme_mode",
            "video_quality",
            "turbo_stream_enabled",
            "background_mini_play",
            "notifications_enabled",
            "is_player_open",
            "last_channel_id",
            "last_stream_url",
            "watch_party_danmaku_enabled",
            "dns_mode",
            "dns_provider",
            "custom_dns_primary",
            "doh_url",
            "dot_host",
            "smart_dns_enabled"
        )

        val toRemove = MediaNetworkClient.findLegacyDnsKeys(sampleKeys)

        assertEquals(
            setOf(
                "dns_mode",
                "dns_provider",
                "custom_dns_primary",
                "doh_url",
                "dot_host",
                "smart_dns_enabled"
            ),
            toRemove
        )
        assertFalse("theme_mode" in toRemove)
        assertFalse("video_quality" in toRemove)
        assertFalse("turbo_stream_enabled" in toRemove)
        assertFalse("background_mini_play" in toRemove)
        assertFalse("notifications_enabled" in toRemove)
        assertFalse("is_player_open" in toRemove)
        assertFalse("last_channel_id" in toRemove)
        assertFalse("last_stream_url" in toRemove)
        assertFalse("watch_party_danmaku_enabled" in toRemove)
    }

    @Test
    fun hostExtractionAndIpLiteralDetectionWorkForAllMediaUrlForms() {
        assertEquals(
            "cdn.example.org",
            MediaNetworkClient.extractHostFromUrl("https://user:pass@cdn.example.org:8443/live/stream.m3u8?token=abc")
        )
        assertEquals(
            "192.0.2.44",
            MediaNetworkClient.extractHostFromUrl("http://192.0.2.44:8080/live/101.ts")
        )
        assertEquals(
            "[2001:db8::44]",
            MediaNetworkClient.extractHostFromUrl("http://[2001:db8::44]:8080/live/101.ts")
        )
        assertEquals(
            null,
            MediaNetworkClient.extractHostFromUrl("not-a-valid-url")
        )
        assertTrue(MediaNetworkClient.isIpLiteral("192.0.2.44"))
        assertTrue(MediaNetworkClient.isIpLiteral("[2001:db8::44]"))
        assertFalse(MediaNetworkClient.isIpLiteral("cdn.example.org"))
        assertFalse(MediaNetworkClient.isIpLiteral("999.1.1.1"))
    }
}
