package io.github.agentram.xraykeeper.tunnel

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProfilesTest {
    private val endpoint = "https://subscriptions.example.test/sub/fixture"
    private val tls = Profile("tls-id", "TLS", "example.test", "tls", "fixture-tls")
    private val reality = Profile("reality-id", "REALITY", "example.test", "reality", "fixture-reality")

    @Test fun refreshKeepsTheSelectionOnAChangedOrRemovedProfile() {
        val initial = Library().import(
            ImportPreview(listOf(tls.row(), reality.row(), PreviewRow("XHTTP", tls.host, "xhttp", "xhttp_unencrypted", null)), endpoint),
        )
        val source = initial.subscriptions.single()
        val renamed = initial.replace(source, listOf(tls.copy(name = "New name"), reality))
        assertEquals(initial.selected, renamed.selected)
        assertEquals("New name", renamed.active?.name)
        // A running VPN continues with the same name, else with the first profile of the list.
        val changed = initial.replace(source, listOf(tls.copy(id = "new-id"), reality))
        assertEquals("TLS", changed.active?.name)
        assertNotEquals(initial.selected, changed.selected)
        val newCredential = initial.replace(source, listOf(tls.copy(link = "new-credential"), reality))
        assertEquals("new-credential", newCredential.active?.link)
        assertEquals("REALITY", initial.replace(source, listOf(reality)).active?.name)
        assertNull(initial.replace(source, emptyList()).selected)
        assertEquals(initial, decodeLibrary(initial.encode()))
    }

    @Test fun refreshCannotRestoreDeletedSubscriptionOrMatchAnIndependentProfile() {
        val manual = Library().import(ImportPreview(listOf(tls.row()), null))
        val withSource = manual.import(ImportPreview(listOf(tls.row()), endpoint))
        assertNotEquals(withSource.manual.single().id, withSource.subscriptions.single().profiles.single().id)
        val source = withSource.subscriptions.single()
        val removed = withSource.removeSubscription(source.id)
        assertThrows(TunnelIssue::class.java) { removed.replace(source, listOf(reality)) }
        assertEquals(manual, removed)
    }

    @Test fun oldProfilesLoadAndAnInterruptedActivationKeepsItsReceipt() {
        val saved = Library().import(ImportPreview(listOf(tls.row()), null))
        val legacy = JSONObject(saved.encode().toString(Charsets.UTF_8)).apply { remove("activation") }
        assertEquals(saved, decodeLibrary(legacy.toString().toByteArray(Charsets.UTF_8)))
        val pending = saved.copy(pending = PendingActivation("fixture-code", "fixture-receipt"))
        assertEquals(pending, decodeLibrary(pending.encode()))
    }

    @Test fun upgradeDetachesOnlyAccountProfilesAndRetainsSelectionUntilNewAccess() {
        val retired = "https://subscriptions.example.test/account/profiles"
        val original = Library().import(ImportPreview(listOf(tls.row()), retired))
            .import(ImportPreview(listOf(reality.row()), endpoint))
            .import(ImportPreview(listOf(reality.row()), null))
            .copy(pending = PendingActivation("expired", "opaque"))
        val old = JSONObject(original.encode().toString(Charsets.UTF_8)).apply {
            put("account", "legacy credential")
            put("accountId", "legacy identity")
            remove("cachedAccess")
            remove("needsNewAccess")
        }
        var persisted: Library? = null
        val upgraded = decodeLibrary(old.toString().toByteArray()) { persisted = it }
        assertEquals(upgraded, persisted)
        assertEquals(original.active, upgraded.active)
        assertEquals(original.manual, upgraded.manual)
        assertEquals(original.subscriptions.last(), upgraded.subscriptions.single())
        assertTrue(upgraded.needsNewAccess)
        assertNull(upgraded.pending)
        val cleaned = upgraded.encode().toString(Charsets.UTF_8)
        assertFalse(cleaned.contains("legacy credential"))
        assertFalse(cleaned.contains("/account/profiles"))
        assertEquals(upgraded, decodeLibrary(upgraded.encode()))

        val refreshed = upgraded.import(ImportPreview(listOf(tls.copy(name = "Updated TLS").row()),
            "https://subscriptions.example.test/sub/replacement"))
        assertFalse(refreshed.needsNewAccess)
        assertTrue(refreshed.cachedAccess.isEmpty())
        assertEquals("Updated TLS", refreshed.active?.name)
    }

    @Test fun failedRefreshPreservesLastSuccessAndPersistsOnlySafeIssue() {
        val initial = Library().import(ImportPreview(listOf(tls.row()), endpoint, SubscriptionDownload(
            "synthetic list", null, null, 100,
        )))
        val original = initial.subscriptions.single()
        val failed = initial.noteRefreshFailure(original, 200, "subscription_tls")
        val saved = decodeLibrary(failed.encode()).subscriptions.single()
        assertEquals(100L, saved.updatedAt)
        assertEquals(200L, saved.attemptedAt)
        assertEquals("subscription_tls", saved.refreshIssue)
        assertEquals(original.profiles, saved.profiles)
        val unsanitized = failed.noteRefreshFailure(saved, 300, original.url)
        assertEquals("unknown", unsanitized.subscriptions.single().refreshIssue)
        val recovered = failed.replace(saved, listOf(tls), SubscriptionDownload("fixture", null, null, 400))
        assertNull(recovered.subscriptions.single().refreshIssue)
        assertEquals(400L, recovered.subscriptions.single().attemptedAt)
    }

    @Test fun libraryWrittenByVersion035StillLoads() {
        // Literal file of 0.3.5: no "access" key in subscriptions.
        val old = """{"schema":1,"selected":"s1/tls-id","cachedAccess":[],"needsNewAccess":false,"activation":null,"manual":[],
            "subscriptions":[{"id":"s1","url":"$endpoint","profiles":[{"id":"s1/tls-id","name":"TLS","host":"example.test",
            "transport":"tls","link":"fixture-tls"}],"updatedAt":5,"disabled":false,"attemptedAt":5,"rejected":[]}]}"""
        val library = decodeLibrary(old.toByteArray())
        assertEquals("TLS", library.active?.name)
        assertNull(library.subscriptions.single().access)
        assertFalse(String(library.encode()).contains("\"access\":{"))
    }

    private fun Profile.row() = PreviewRow(name, host, transport, null, this)
}
