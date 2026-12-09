package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.LoginState
import dev.forgesworn.skative.protocol.FeedAccess
import dev.forgesworn.skative.protocol.IdentityKind
import dev.forgesworn.skative.protocol.SignetDependantStatus.Stage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The Everyone feed's switch, wired to fakes.
 *
 * [dev.forgesworn.skative.protocol.FeedGate] already has the rule under test in
 * `protocol`; what is tested here is that the three sources are plumbed to it
 * the right way round -- which is the mistake that would actually ship, and
 * which would show a dependant a feed their guardian turned off.
 */
class FeedGatewayTest {

    private val kind = MutableStateFlow(IdentityKind.LOCAL)
    private val toggle = MutableStateFlow(false)
    private val stage = MutableStateFlow<Stage?>(null)
    private val unmanaged = MutableStateFlow(false)
    private val gateway = FeedGateway(kind, toggle, stage, unmanaged)

    @Test
    fun `a completed adult check opens Public and leaves Everyone behind its own opt in`() = runTest {
        kind.value = IdentityKind.SIGNET
        assertFalse(publicSharing())
        unmanaged.value = true
        assertTrue(publicSharing())
        assertTrue(gateway.coachContact.first())
        assertTrue(gateway.rsvpPublishing.first())
        assertEquals(FeedAccess.DisabledByUser, access())
        toggle.value = true
        assertEquals(FeedAccess.Enabled, access())
    }

    @Test
    fun `a guardian stage overrides any previous adult answer`() = runTest {
        kind.value = IdentityKind.SIGNET
        unmanaged.value = true
        toggle.value = true
        listOf(Stage.UNKNOWN, Stage.FULL_CONTROL, Stage.REQUEST_APPROVE, Stage.AUTONOMOUS_ALERTS, Stage.AUTONOMOUS_LOGGING).forEach {
            stage.value = it
            assertFalse(publicSharing())
            assertFalse(gateway.coachContact.first())
            assertFalse(gateway.rsvpPublishing.first())
            assertFalse(access().isOpen)
        }
    }

    private suspend fun access(): FeedAccess = gateway.access.first()

    @Test
    fun `off by default`() = runTest {
        assertEquals(FeedAccess.DisabledByUser, access())
        assertFalse(access().isOpen)
    }

    @Test
    fun `a local identity opens it by its own toggle`() = runTest {
        toggle.value = true
        assertEquals(FeedAccess.Enabled, access())
        assertTrue(access().isOpen)
    }

    @Test
    fun `a Signet identity with no status record is managed, not open`() = runTest {
        // Absence is not permission. A guardian's relay being unreachable, or
        // their record being dropped, looks exactly like "not a dependant"
        // from here, so §14's affirmative full-autonomy is required.
        kind.value = IdentityKind.SIGNET
        toggle.value = true
        assertIs<FeedAccess.ManagedBySignet>(access())
        assertFalse(access().isOpen)
    }

    @Test
    fun `a dependant short of full autonomy cannot turn it on`() = runTest {
        kind.value = IdentityKind.SIGNET
        toggle.value = true
        stage.value = Stage.REQUEST_APPROVE
        val managed = assertIs<FeedAccess.ManagedBySignet>(access())
        assertEquals(Stage.REQUEST_APPROVE, managed.stage)
        assertFalse(access().isOpen)
    }

    @Test
    fun `full autonomy hands the decision back to the rider`() = runTest {
        kind.value = IdentityKind.SIGNET
        stage.value = Stage.FULL_AUTONOMY
        assertEquals(FeedAccess.DisabledByUser, access())
        toggle.value = true
        assertEquals(FeedAccess.Enabled, access())
    }

    @Test
    fun `a stage this build cannot read is not permission`() = runTest {
        kind.value = IdentityKind.SIGNET
        toggle.value = true
        stage.value = Stage.UNKNOWN
        assertIs<FeedAccess.ManagedBySignet>(access())
    }

    @Test
    fun `a stage cached against a local key is ignored, not obeyed`() = runTest {
        // Switching away from Signet should forget the cache, but if a stale
        // stage does survive it must not manage an identity no guardian holds.
        kind.value = IdentityKind.LOCAL
        toggle.value = true
        stage.value = Stage.FULL_CONTROL
        assertEquals(FeedAccess.Enabled, access())
    }

    @Test
    fun `the toggle is remembered per identity, never per device`() {
        // Two riders on one phone -- a grown-up's local key and a child's
        // Signet pairing -- must not share one consent to the open feed.
        val rider = "a".repeat(64)
        val sibling = "b".repeat(64)
        assertTrue(FeedPreferences.feedEnabledKeyName(rider) != FeedPreferences.feedEnabledKeyName(sibling))
        assertTrue(FeedPreferences.feedEnabledKeyName(rider) != "feed_enabled")
        assertEquals(
            FeedPreferences.feedEnabledKeyName(rider),
            FeedPreferences.feedEnabledKeyName(rider.uppercase()),
        )
    }

    // ---- Public sharing (§4) ---------------------------------------------

    private suspend fun publicSharing(): Boolean = gateway.publicSharing.first()

    /**
     * §4: "The app treats any Signet-derived identity as private-by-default
     * with Public disabled until the guardian enables it in Signet." Written
     * down and never built until now.
     */
    @Test
    fun `a local identity may always share Public`() = runTest {
        assertTrue(publicSharing(), "the rule is about a Signet-derived identity, not about everybody")
    }

    @Test
    fun `a Signet identity with no status record cannot share Public`() = runTest {
        kind.value = IdentityKind.SIGNET
        assertFalse(publicSharing(), "an unread stage is not permission")
    }

    @Test
    fun `a dependant short of full autonomy cannot share Public`() = runTest {
        kind.value = IdentityKind.SIGNET
        listOf(Stage.FULL_CONTROL, Stage.REQUEST_APPROVE, Stage.AUTONOMOUS_ALERTS, Stage.UNKNOWN).forEach {
            stage.value = it
            assertFalse(publicSharing(), "$it is not the guardian turning Public on")
        }
    }

    @Test
    fun `full autonomy opens Public`() = runTest {
        kind.value = IdentityKind.SIGNET
        stage.value = Stage.FULL_AUTONOMY
        assertTrue(publicSharing())
    }

    /** The rider's own feed switch says nothing about their own clips. */
    @Test
    fun `turning the open feed off does not close Public`() = runTest {
        toggle.value = false
        assertTrue(publicSharing())
    }

    @Test
    fun `a login is a Signet identity, and logged out is nobody's to manage`() {
        assertEquals(IdentityKind.LOCAL, FeedGateway.identityKind(LoginState.LoggedOut))
        assertEquals(IdentityKind.SIGNET, FeedGateway.identityKind(LoginState.LoggedIn("ab".repeat(32))))
    }
}
