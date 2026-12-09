package dev.forgesworn.skative.ui.trick

import dev.forgesworn.skative.core.FirstTutorial
import dev.forgesworn.skative.core.SavedTutorial
import dev.forgesworn.skative.core.LinkKind
import dev.forgesworn.skative.core.TutorialWorkedGate
import dev.forgesworn.skative.core.UploadedTutorial
import dev.forgesworn.skative.data.SignetStatusSync
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.protocol.TierAction
import dev.forgesworn.skative.protocol.TierSettings
import dev.forgesworn.skative.protocol.TutorialWorked
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.ReportFilter
import dev.forgesworn.skative.social.ReportFilterPreferences
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.UploadedTutorialItem
import dev.forgesworn.skative.ui.common.FlagLine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An uploaded tutorial through the real report filter and onto the trick
 * page's rows and the suggestion chip (§29a, "The filter and reports").
 */
class TutorialFilterTest : RoomTest() {

    private val signers = loggedInSigners()
    private val me get() = signers.requirePubkey().lowercase()
    private val friend = "f".repeat(64)
    private val clock = 1_800_000_000_000L

    private class Prefs : ReportFilterPreferences {
        val stage = MutableStateFlow<SignetDependantStatus.Stage?>(null)
        override val dependantStage: Flow<SignetDependantStatus.Stage?> = stage
        override fun tierSettings(pubkey: String): Flow<TierSettings> = flowOf(TierSettings.ADULT)
        override suspend fun setTierAction(pubkey: String, tier: ReportTier, action: TierAction) = Unit
        override suspend fun setTierSettings(pubkey: String, settings: TierSettings) = Unit
    }

    private val prefs = Prefs()

    private fun filter() = ReportFilter(
        db = db,
        signers = signers,
        friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
        preferences = prefs,
        dependantSource = prefs.stage.map { SignetStatusSync.Policy(stage = it, likelyAdult = it == null).dependant },
        now = { clock },
    )

    private suspend fun befriend(pubkey: String) {
        db.friendDao().upsert(FriendEntity(pubkey = pubkey, name = null, nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
    }

    private fun upload(id: String, own: Boolean = false, at: Long = 100, notForU18: Boolean = false): UploadedTutorialItem {
        val author = if (own) me else friend
        return UploadedTutorialItem(
            id = id,
            tutorial = UploadedTutorial(
                TutorialWorked.address(author, id), "Title $id", if (own) null else friend, at, 65_000, "skate", "ollie",
            ),
            authorPubkey = author,
            notForU18 = notForU18,
            filePath = null,
            width = null,
            height = null,
            workedAt = null,
        )
    }

    private suspend fun report(item: UploadedTutorialItem, type: ReportType) {
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "$friend:${item.id}:$type", owner = me, reporterPubkey = friend, authorPubkey = item.authorPubkey,
                itemKey = item.address, nipType = type.nipValue, skativeType = type.label, isPrivate = true, withdrawn = false,
                note = "", createdAt = clock / 1000 - 3600, receivedAt = clock,
            ),
        )
    }

    private suspend fun judged(vararg items: UploadedTutorialItem) =
        TutorialUploads.judged(filter(), flowOf(items.toList())).first()

    private val ownLink = SavedTutorial("l1", "https://www.youtube.com/watch?v=abc", LinkKind.VIDEO, "Link", "flat", emptyList(), null, 50)

    @Test
    fun `hide is gone from the list and the chip`() = runBlocking {
        befriend(friend)
        val hidden = upload("a")
        val fine = upload("b", at = 90)
        report(hidden, ReportType.ILLEGAL)

        val list = judged(hidden, fine)
        assertEquals(listOf("b"), list.map { it.first.id })
        assertEquals(listOf("b"), TutorialUploads.sections(emptyList(), list).friendUploads.map { TutorialUploads.idOf(it) })
        val chip = TutorialUploads.chips(emptyMap(), list)["ollie"]
        assertEquals("b", TutorialUploads.idOf(assertIs<FirstTutorial.Upload>(chip).tutorial))
    }

    @Test
    fun `blur is listed with the flag and kept off the chip`() = runBlocking {
        befriend(friend)
        val blurred = upload("a")
        report(blurred, ReportType.NUDITY)

        val list = judged(blurred)
        assertIs<Verdict.Blur>(list.single().second)
        val row = TutorialUploads.row(list.single().first, list.single().second, "Fay", null)
        assertEquals(blurred.address, row.flag?.itemKey)
        assertEquals("Fay", row.authorName)
        // The chip passes it over for the rider's own link; with no link there is no chip at all.
        assertEquals(FirstTutorial.Link(ownLink.url), TutorialUploads.chips(mapOf("ollie" to listOf(ownLink)), list)["ollie"])
        assertNull(TutorialUploads.chips(emptyMap(), list)["ollie"])
    }

    @Test
    fun `an unreported upload has no flag and the rider's own comes first`() = runBlocking {
        befriend(friend)
        val own = upload("o", own = true, at = 10)
        val theirs = upload("t", at = 200)

        val list = judged(theirs, own)
        assertTrue(list.all { it.second is Verdict.Show })
        assertNull(TutorialUploads.row(own, Verdict.Show, "Me", null).flag)
        assertNull(TutorialUploads.row(own, Verdict.Show, "Me", null).authorName)
        val chip = assertIs<FirstTutorial.Upload>(TutorialUploads.chips(mapOf("ollie" to listOf(ownLink)), list)["ollie"])
        assertEquals("o", TutorialUploads.idOf(chip.tutorial))
    }

    @Test
    fun `a dependant gets no Show on a blurred tutorial`() = runBlocking {
        befriend(friend)
        prefs.stage.value = SignetDependantStatus.Stage.FULL_CONTROL
        val blurred = upload("a")
        report(blurred, ReportType.NUDITY)

        // A dependant's tier B is Hide, so the list drops it; the player, opened on the single item, still
        // covers it, and the cover has no Show.
        assertTrue(judged(blurred).isEmpty())
        val verdict = filter().verdictFor(ReportItems.filterItem(blurred)).first()
        assertTrue(FlagLine.covers(verdict))
        assertFalse(FlagLine.canShow(verdict, dependant = true))
        assertTrue(FlagLine.canShow(verdict, dependant = false))
    }

    @Test
    fun `a not-for-under-18s tutorial is hidden from a dependant`() = runBlocking {
        befriend(friend)
        val tagged = upload("a", notForU18 = true)

        prefs.stage.value = SignetDependantStatus.Stage.FULL_CONTROL
        assertTrue(judged(tagged).isEmpty(), "gone from the dependant's list, and so from the chip")
        assertTrue(TutorialUploads.chips(emptyMap(), judged(tagged)).isEmpty())

        prefs.stage.value = null
        val adult = judged(tagged).single().second
        assertFalse(FlagLine.covers(adult) && !FlagLine.canShow(adult, dependant = false))
    }

    @Test
    fun `the worked gate needs a landed trick and never the rider's own`() {
        assertFalse(TutorialWorkedGate.canMark(isOwn = true, landedTrickIds = listOf("ollie"), trickId = "ollie"))
        assertFalse(TutorialWorkedGate.canMark(isOwn = false, landedTrickIds = listOf("kickflip"), trickId = "ollie"))
        assertTrue(TutorialWorkedGate.canMark(isOwn = false, landedTrickIds = listOf("kickflip", "ollie"), trickId = "ollie"))
    }
}
