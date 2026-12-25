package io.github.agentram.xraykeeper.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessStatusTest {
    private val day = AccessStatus.DAY_MS
    private val now = 1_800_000_000_000L

    @Test
    fun readsTheStandardUserinfoHeader() {
        val status = accessStatus("upload=100; download=62000000000; total=100000000000; expire=1800604800", null)!!
        assertEquals(62_000_000_100L, status.usedBytes)
        assertEquals(100_000_000_000L, status.totalBytes)
        assertEquals(1_800_604_800_000L, status.expiresAt)
        assertNull(status.state)
    }

    @Test
    fun zeroOrMissingLimitsMeanNone() {
        assertNull(accessStatus("upload=0; download=5; total=0; expire=0", null))
        assertNull(accessStatus(null, null))
        assertNull(accessStatus("garbage; total=-5; expire=abc", "empty"))
        assertNull(accessStatus("x".repeat(600) + "; expire=1800604800", null))
        assertEquals(AccessNotice.NearQuota(Long.MAX_VALUE - 1, Long.MAX_VALUE),
            accessNotice(AccessStatus(usedBytes = Long.MAX_VALUE - 1, totalBytes = Long.MAX_VALUE), now))
        assertEquals(AccessStatus(expiresAt = 1_000L), accessStatus("expire=1", null))
    }

    @Test
    fun emptyAnswersExplainWhy() {
        assertEquals(ACCESS_EXPIRED, accessStatus(null, "expired")?.state)
        assertEquals(ACCESS_QUOTA, accessStatus("total=10; download=10", "quota")?.state)
        assertNull(accessStatus(null, "disabled"))
    }

    @Test
    fun noticesFollowDatesAndUsage() {
        // A passed date or a full counter warns; only the provider's own state replaces the connection reason.
        val dated = accessNotice(AccessStatus(expiresAt = now - day), now)!!
        assertEquals(AccessNotice.Ended(now - day, confirmed = false), dated)
        assertFalse(dated.blocking)
        assertTrue(accessNotice(AccessStatus(state = ACCESS_EXPIRED), now)!!.blocking)
        assertEquals(AccessNotice.QuotaReached(false), accessNotice(AccessStatus(usedBytes = 10, totalBytes = 10), now))
        assertTrue(accessNotice(AccessStatus(state = ACCESS_QUOTA), now)!!.blocking)
        assertEquals(AccessNotice.EndsSoon(now + 3 * day), accessNotice(AccessStatus(expiresAt = now + 3 * day), now))
        assertNull(accessNotice(AccessStatus(expiresAt = now + 30 * day), now))
        assertEquals(AccessNotice.NearQuota(80, 100), accessNotice(AccessStatus(usedBytes = 80, totalBytes = 100), now))
        assertNull(accessNotice(AccessStatus(usedBytes = 79, totalBytes = 100), now))
        assertTrue(AccessNotice.QuotaReached().blocking)
        assertFalse(AccessNotice.EndsSoon(now).blocking)
    }

    @Test
    fun endedAccessKeepsProfilesAndIsSaved() {
        val profile = Profile("p", "Primary", "example.test", "tls", "fixture-link")
        val library = Library().import(ImportPreview(listOf(PreviewRow(profile.name, profile.host, profile.transport, null, profile)),
            "https://subscriptions.example.test/sub/fixture"))
        val source = library.subscriptions.single()
        val ended = library.noteAccess(source, SubscriptionDownload(null, null, null, 500, AccessStatus(state = ACCESS_QUOTA)))
        assertEquals(1, ended.profiles.size)
        assertEquals(library.selected, ended.selected)
        assertEquals(ACCESS_QUOTA, ended.subscriptions.single().access?.state)
        assertEquals(ended, decodeLibrary(ended.encode()))
        val resumed = ended.replace(ended.subscriptions.single(), listOf(profile),
            SubscriptionDownload("fixture", null, null, 600, AccessStatus(usedBytes = 1, totalBytes = 10)))
        assertEquals(AccessStatus(usedBytes = 1, totalBytes = 10), resumed.subscriptions.single().access)
        assertEquals("expired", emptyDownload(SubscriptionDownload(null, null, null, 1, AccessStatus(state = ACCESS_EXPIRED))).code
            .removePrefix("access_"))
    }
}
