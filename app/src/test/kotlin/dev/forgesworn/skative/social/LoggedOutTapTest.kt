package dev.forgesworn.skative.social

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.FeedPreferences
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.SpotsRepository
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.SpotFlagEntity
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A tap that ends in a queued job, made while logged out (§45): refused
 * before it changes anything, rather than doing its local half and then
 * failing to queue the rest.
 */
class LoggedOutTapTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private val signers = loggedInSigners()

    private val pool = RelayPool(
        scope = scope,
        initialRelays = listOf("wss://nowhere.example"),
        transportFactory = { DeadTransport() },
    )

    private val friends by lazy { FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())) }

    private val publisher by lazy {
        Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = friends,
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("logged-out-tap-test"),
        )
    }

    private val claimId = "claim-1"

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    /** A claim that went out Public: deleting or narrowing it has to queue a withdrawal. */
    private suspend fun publishedClaim() {
        db.claimDao().upsert(
            Claim(
                id = claimId,
                sport = Sport.fromId("skate"),
                trickId = "ollie",
                contextId = "flat",
                modifierIds = emptyList(),
                label = "Ollie",
                clipId = "clip-1",
                sessionId = "session-1",
                performedAt = 1_700_000_000,
                claimedAt = 1_700_000_001,
                publishedAt = 1_700_000_500,
                visibility = Visibility.PUBLIC,
                outcome = Outcome.LANDED,
            ).toEntity(),
        )
        db.claimPublicationDao().setPublication(
            id = claimId,
            visibility = Visibility.PUBLIC.name,
            publishedAt = 1_700_000_500,
            eventJson = """{"id":"${"a".repeat(64)}"}""",
            eventId = "a".repeat(64),
            blobSha256 = null,
            blobUrl = null,
            stickerUrl = null,
            contentKeyHex = null,
            publishedClipSha256 = null,
        )
    }

    @Test
    fun `deleting a published claim while logged out leaves it where it is`() = runBlocking {
        publishedClaim()
        signers.disconnect()

        assertFailsWith<NotLoggedIn> { publisher.deleteClaim(claimId) }

        assertNotNull(db.claimDao().byId(claimId), "gone from the bag with nothing queued to take it off the relays")
        Unit
    }

    @Test
    fun `deleting a never-published claim while logged out needs no login`() = runBlocking {
        db.claimDao().upsert(
            Claim(
                id = claimId,
                sport = Sport.fromId("skate"),
                trickId = "ollie",
                contextId = "flat",
                modifierIds = emptyList(),
                label = "Ollie",
                clipId = "clip-1",
                sessionId = "session-1",
                performedAt = 1_700_000_000,
                claimedAt = 1_700_000_001,
                publishedAt = null,
                visibility = Visibility.PRIVATE,
                outcome = Outcome.LANDED,
            ).toEntity(),
        )
        signers.disconnect()

        // Nothing to withdraw from a relay, so nothing here needs somebody
        // logged in to ask for it back (part C decisions).
        publisher.deleteClaim(claimId)

        assertEquals(null, db.claimDao().byId(claimId))
    }

    @Test
    fun `narrowing a published claim while logged out leaves its tier alone`() = runBlocking {
        publishedClaim()
        signers.disconnect()

        assertFailsWith<NotLoggedIn> { publisher.share(claimId, Visibility.PRIVATE) }

        assertEquals(Visibility.PUBLIC.name, db.claimPublicationDao().byId(claimId)?.visibility)
    }

    @Test
    fun `muting while logged out mutes nobody`() = runBlocking {
        val preferences = FeedPreferences(context)
        val mutes = MuteRepository(db, signers, pool, preferences, publisher)
        val stranger = "f".repeat(64)
        signers.disconnect()

        assertFailsWith<NotLoggedIn> { mutes.mute(stranger) }

        assertTrue(stranger !in mutes.muted(), "muted here with the list never sent")
    }

    @Test
    fun `taking a flag back while logged out keeps the flag`() = runBlocking {
        val spots = SpotsRepository(
            db = db,
            assets = context.assets,
            signers = signers,
            friends = friends,
            publisher = publisher,
            scope = scope,
        )
        db.spotFlagDao().upsert(
            SpotFlagEntity(
                id = "flag-1",
                spotId = "spot-1",
                spotAddress = "30581:${"b".repeat(64)}:spot-1",
                authorPubkey = signers.requirePubkey(),
                reason = "closed",
                note = "",
                createdAt = 1_700_000_000,
                eventId = "c".repeat(64),
            ),
        )
        signers.disconnect()

        assertFailsWith<NotLoggedIn> { spots.removeFlag("flag-1") }

        assertNotNull(db.spotFlagDao().byId("flag-1"), "gone here, and still up on every relay")
        Unit
    }
}
