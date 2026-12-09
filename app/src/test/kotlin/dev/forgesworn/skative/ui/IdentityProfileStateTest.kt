package dev.forgesworn.skative.ui

import dev.forgesworn.skative.identity.Profile
import dev.forgesworn.skative.ui.identity.IdentityUiState
import dev.forgesworn.skative.ui.identity.SignetLine
import dev.forgesworn.skative.ui.identity.signetLine
import dev.forgesworn.skative.ui.identity.withLoginProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdentityProfileStateTest {
    @Test
    fun `a retained identity screen discards the old owner's unsaved draft`() {
        val stale = IdentityUiState(pubkeyHex = "a".repeat(64), displayName = "Old draft", savedName = "Old rider", nip05 = "old@example.com")
        val updated = stale.withLoginProfile("b".repeat(64), false, Profile("New handle", "new@example.com"))
        assertEquals("New handle", updated.displayName)
        assertEquals("New handle", updated.savedName)
        assertEquals("new@example.com", updated.nip05)
        assertFalse(updated.profileDirty)
    }

    @Test
    fun `setup profile updates reach a retained screen while same-owner drafts survive refresh`() {
        val owner = "a".repeat(64)
        val blank = IdentityUiState(pubkeyHex = owner)
        val ready = blank.withLoginProfile(owner, true, Profile("Chosen handle"))
        assertEquals("Chosen handle", ready.displayName)
        assertEquals("Chosen handle", ready.savedName)
        val edited = ready.copy(displayName = "My draft")
        val refreshed = edited.withLoginProfile(owner, false, Profile("Changed elsewhere"))
        assertEquals("My draft", refreshed.displayName)
        assertEquals("Chosen handle", refreshed.savedName)
        assertFalse(refreshed.signetReachable)
    }

    @Test
    fun `an unanswered request reads as waiting for approval, not as a dead connection`() {
        assertEquals(SignetLine.SIGNING, signetLine(reachable = true, awaitingReply = false, reconnecting = false))
        assertEquals(SignetLine.WAITING_FOR_APPROVAL, signetLine(reachable = false, awaitingReply = true, reconnecting = false))
        // No request in flight: it never answered at all.
        assertEquals(SignetLine.NOT_ANSWERING, signetLine(reachable = false, awaitingReply = false, reconnecting = false))
        // A reconnect is out asking: the connection itself is what is in question.
        assertEquals(SignetLine.NOT_ANSWERING, signetLine(reachable = false, awaitingReply = true, reconnecting = true))
    }

    @Test
    fun `the screen state carries whether a request is awaiting a reply`() {
        val owner = "a".repeat(64)
        val state = IdentityUiState(pubkeyHex = owner).withLoginProfile(owner, false, Profile("Blake"), awaitingReply = true)
        assertTrue(state.signetAwaitingReply)
        assertFalse(state.withLoginProfile(owner, true, Profile("Blake")).signetAwaitingReply)
    }
}

class SignetLineHintTest {
    @Test fun `only a My Signet that is not answering gets the removed-identity line`() {
        kotlin.test.assertEquals(
            "If you removed this identity from My Signet, log out and log in again.",
            dev.forgesworn.skative.ui.identity.signetLineHint(SignetLine.NOT_ANSWERING),
        )
        kotlin.test.assertNull(dev.forgesworn.skative.ui.identity.signetLineHint(SignetLine.SIGNING))
        kotlin.test.assertNull(dev.forgesworn.skative.ui.identity.signetLineHint(SignetLine.WAITING_FOR_APPROVAL))
    }
}
