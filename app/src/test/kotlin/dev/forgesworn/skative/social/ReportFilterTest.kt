package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.SignetStatusSync
import dev.forgesworn.skative.data.StatusTestCache
import dev.forgesworn.skative.data.StatusTestRelays
import dev.forgesworn.skative.data.childPairedTo
import dev.forgesworn.skative.data.guardianStatus
import dev.forgesworn.skative.data.selfSigningPersona
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.SeenPubkeyEntity
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.protocol.FilterItem
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.protocol.TierAction
import dev.forgesworn.skative.protocol.TierSettings
import dev.forgesworn.skative.protocol.Verdict
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ReportFilter] over a real Room database: the reports, the strikes and the
 * overrides are rows, the filter is the real [dev.forgesworn.skative.protocol.ContentFilter].
 */
class ReportFilterTest : RoomTest() {

    private val signers = loggedInSigners()
    private val me get() = signers.requirePubkey().lowercase()
    private val author = "a".repeat(64)
    private val friend = "f".repeat(64)
    private val friend2 = "e".repeat(64)
    private val itemKey = "30580:$author:clip-1"
    private val item = FilterItem(itemKey, author)

    private var clock = 1_800_000_000_000L
    private val day = 24L * 3600 * 1000

    private class FakePreferences : ReportFilterPreferences {
        val stage = MutableStateFlow<SignetDependantStatus.Stage?>(null)
        val settings = MutableStateFlow<Map<String, TierSettings>>(emptyMap())
        override val dependantStage: Flow<SignetDependantStatus.Stage?> = stage
        override fun tierSettings(pubkey: String): Flow<TierSettings> =
            settings.map { it[pubkey] ?: TierSettings.ADULT }
        override suspend fun setTierAction(pubkey: String, tier: ReportTier, action: TierAction) {
            val old = settings.value[pubkey] ?: TierSettings.ADULT
            settings.value = settings.value + (pubkey to TierSettings(
                a = if (tier == ReportTier.A) action else old.a,
                b = if (tier == ReportTier.B) action else old.b,
                c = if (tier == ReportTier.C) action else old.c,
            ))
        }
        override suspend fun setTierSettings(pubkey: String, settings: TierSettings) {
            this.settings.value = this.settings.value + (pubkey to settings)
        }
    }

    private val prefs = FakePreferences()

    /**
     * Most cases here are about the filter, not about who is a dependant, so by default a null stage stands for
     * an adult whose status read found no record ([SignetStatusSync.Policy.likelyAdult]); the cases about who is a
     * dependant pass a real [SignetStatusSync]'s answer instead.
     */
    private fun filter(
        dependant: Flow<Boolean> = prefs.stage.map { SignetStatusSync.Policy(stage = it, likelyAdult = it == null).dependant },
    ) = ReportFilter(
        db = db,
        signers = signers,
        friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
        preferences = prefs,
        now = { clock },
        dependantSource = dependant,
    )

    private suspend fun befriend(pubkey: String) {
        db.friendDao().upsert(FriendEntity(pubkey = pubkey, name = null, nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
    }

    private suspend fun report(
        reporter: String,
        type: ReportType,
        at: Long = clock / 1000 - 3600,
        key: String? = itemKey,
        withdrawn: Boolean = false,
    ) {
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "$reporter:$at:$type:$key", owner = me, reporterPubkey = reporter, authorPubkey = author, itemKey = key,
                nipType = type.nipValue, skativeType = type.label, isPrivate = true, withdrawn = withdrawn, note = "",
                createdAt = at, receivedAt = clock,
            ),
        )
    }

    private suspend fun verdict(f: ReportFilter = filter(), item: FilterItem = this.item): Verdict = f.verdictFor(item).first()

    @Test
    fun `a trusted friend's report hides what the rider's settings hide, and blurs what they blur`() = runBlocking {
        befriend(friend)
        val f = filter()
        report(friend, ReportType.ILLEGAL)

        assertIs<Verdict.Hide>(verdict(f))
        val shown = f.filter(flowOf(listOf("x"))) { item }.first()
        assertTrue(shown.isEmpty(), "Hide removes the item from the list")

        db.reportSeenDao().delete(me, db.reportSeenDao().all(me).single().id)
        report(friend, ReportType.NUDITY)
        val blurred = f.filter(flowOf(listOf("x"))) { item }.first().single()
        assertEquals("x", blurred.first)
        val blur = assertIs<Verdict.Blur>(blurred.second)
        assertEquals(ReportTier.B, blur.reason.tier)
        assertEquals(listOf(ReportType.NUDITY), blur.reason.types)
        assertEquals(true, blur.reason.trusted)
    }

    @Test
    fun `an unreported item is shown, and logged out nothing is flagged`() = runBlocking {
        befriend(friend)
        assertEquals(Verdict.Show, verdict())
    }

    private suspend fun threeStrangers(firstSeenAt: Long): List<String> {
        val strangers = (1..3).map { "%064x".format(it + 1000) }
        strangers.forEachIndexed { i, it -> report(it, ReportType.HARASSMENT, at = clock / 1000 - 2 * day / 1000 + i) }
        strangers.forEach { db.seenPubkeyDao().insertIgnore(SeenPubkeyEntity(it, firstSeenAt)) }
        return strangers
    }

    private suspend fun aboutMe(reporter: String, at: Long = clock / 1000 - 3600, key: String = "30580:$me:mine", type: ReportType = ReportType.HARASSMENT) {
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "$reporter:$at:$key", owner = me, reporterPubkey = reporter, authorPubkey = me, itemKey = key,
                nipType = type.nipValue, skativeType = type.label, isPrivate = false, withdrawn = false, note = "",
                createdAt = at, receivedAt = clock,
            ),
        )
    }

    @Test
    fun `the own-clip line lists Kin and Kith, and counted strangers only`() = runBlocking {
        befriend(friend)
        val fresh = "%064x".format(7001)
        val old = "%064x".format(7002)
        val neverSeen = "%064x".format(7003)
        db.seenPubkeyDao().insertIgnore(SeenPubkeyEntity(fresh, clock - day))
        db.seenPubkeyDao().insertIgnore(SeenPubkeyEntity(old, clock - 8 * day))
        listOf(friend, fresh, old, neverSeen).forEach { aboutMe(it) }

        val shown = filter().observeAbout("30580:$me:mine").first().map { it.reporterPubkey }.toSet()

        // A fresh key, and one this app never recorded, are not on the page. Kin and Kith, and a counted stranger, are.
        assertEquals(setOf(friend, old), shown)
    }

    @Test
    fun `a pile-on of strangers is one line on the own-clip page`() = runBlocking {
        val strangers = (1..7).map { "%064x".format(8000 + it) }
        strangers.forEachIndexed { i, who ->
            db.seenPubkeyDao().insertIgnore(SeenPubkeyEntity(who, clock - 8 * day))
            aboutMe(who, at = clock / 1000 - 2 * day / 1000 + i * 60)
        }
        assertEquals(1, filter().observeAbout("30580:$me:mine").first().size, "more than five in an hour count as one")
    }

    @Test
    fun `a report that arrives after It's fine flags the item even if it is dated before it`() = runBlocking<Unit> {
        befriend(friend)
        befriend(friend2)
        val f = filter()
        report(friend, ReportType.SPAM)
        assertNotNull(f.markFine(itemKey))
        assertEquals(Verdict.Show, verdict(f))

        clock += 60_000
        // Signed yesterday, received just now.
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "late", owner = me, reporterPubkey = friend2, authorPubkey = author, itemKey = itemKey,
                nipType = ReportType.ILLEGAL.nipValue, skativeType = null, isPrivate = true, withdrawn = false, note = "",
                createdAt = clock / 1000 - 86_400, receivedAt = clock,
            ),
        )
        assertIs<Verdict.Hide>(verdict(f))
    }

    @Test
    fun `a dependant's It's fine on a tier C report does not loosen that friend's later tier B report`() = runBlocking<Unit> {
        befriend(friend)
        val f = filter()
        prefs.stage.value = SignetDependantStatus.Stage.FULL_CONTROL
        // The child said "It's fine" on two of this friend's tier C reports, so the friend has two strikes.
        db.reporterStrikeDao().upsert(dev.forgesworn.skative.data.db.ReporterStrikeEntity(me, friend, 2))
        assertEquals(2, f.strikes.first()[friend])

        report(friend, ReportType.HARASSMENT, key = "30580:$author:other")
        assertIs<Verdict.Hide>(verdict(f, FilterItem("30580:$author:other", author)))
    }

    @Test
    fun `an own tier C report blurs for the rider`() = runBlocking<Unit> {
        report(me, ReportType.SPAM)
        assertIs<Verdict.Blur>(verdict())
    }

    @Test
    fun `strangers first seen yesterday do not count`() = runBlocking {
        threeStrangers(firstSeenAt = clock - day)
        assertEquals(Verdict.Show, verdict())
    }

    @Test
    fun `three strangers first seen eight days ago blur, the milliseconds column read as milliseconds`() = runBlocking {
        threeStrangers(firstSeenAt = clock - 8 * day)
        val blur = assertIs<Verdict.Blur>(verdict())
        assertEquals(false, blur.reason.trusted)
        assertEquals(3, blur.reason.count)
    }

    @Test
    fun `strangers never seen by this app do not count`() = runBlocking {
        val strangers = (1..3).map { "%064x".format(it + 1000) }
        strangers.forEachIndexed { i, it -> report(it, ReportType.HARASSMENT, at = clock / 1000 - 2 * day / 1000 + i) }
        assertEquals(Verdict.Show, verdict())
    }

    @Test
    fun `a dependant's looser choices are stored but the effective setting is clamped`() = runBlocking<Unit> {
        befriend(friend)
        val f = filter()
        prefs.stage.value = SignetDependantStatus.Stage.FULL_CONTROL
        f.setTierAction(ReportTier.B, TierAction.SHOW)
        f.setTierAction(ReportTier.C, TierAction.SHOW)

        assertEquals(TierAction.SHOW, f.storedSettings.first().b, "the choice is kept as made")
        assertEquals(TierAction.HIDE, f.settings.first().b, "but a child can only tighten")
        assertEquals(TierAction.BLUR, f.settings.first().c)
        assertEquals(true, f.dependant.first())

        report(friend, ReportType.HARASSMENT)
        assertIs<Verdict.Hide>(verdict(f))

        // The guardian lifts it: the stored choice is in force again.
        prefs.stage.value = SignetDependantStatus.Stage.FULL_AUTONOMY
        assertIs<Verdict.ShowWithNote>(verdict(f))
        // An adult chooses the stricter settings for themselves.
        f.useStricterSettings()
        assertIs<Verdict.Hide>(verdict(f))
    }

    @Test
    fun `it's fine shows the item, gives the reporter a strike, and a new reporter brings it back`() = runBlocking {
        befriend(friend)
        befriend(friend2)
        val f = filter()
        report(friend, ReportType.NUDITY, at = clock / 1000 - 7200)
        assertIs<Verdict.Blur>(verdict(f))

        val receipt = assertNotNull(f.markFine(itemKey))

        assertEquals(Verdict.Show, verdict(f))
        assertEquals(listOf(friend), receipt.struck)
        assertEquals(mapOf(friend to 1), f.strikes.first())
        assertNotNull(db.reportOverrideDao().byKey(me, itemKey))

        clock += 3_600_000
        report(friend2, ReportType.NUDITY, at = clock / 1000 - 10)
        assertIs<Verdict.Blur>(verdict(f), "a new reporter is judged on their own")

        // Fine again: the new reporter is struck, the first is not struck twice.
        val second = assertNotNull(f.markFine(itemKey))
        assertEquals(listOf(friend2), second.struck)
        assertEquals(mapOf(friend to 1, friend2 to 1), f.strikes.first())
        assertEquals(Verdict.Show, verdict(f))

        f.undoFine(second)
        assertEquals(mapOf(friend to 1), f.strikes.first())
        assertEquals(receipt.previousOverride, null)
        assertIs<Verdict.Blur>(verdict(f), "back to the first fine, which does not cover the second reporter")

        f.undoFine(receipt)
        assertTrue(f.strikes.first().isEmpty())
        assertNull(db.reportOverrideDao().byKey(me, itemKey))

        // Reset is per reporter.
        f.markFine(itemKey)
        f.resetStrikes(friend)
        assertEquals(setOf(friend2), f.strikes.first().keys)
    }

    @Test
    fun `markFine does nothing on an item nobody reported`() = runBlocking {
        val f = filter()
        assertNull(f.markFine(itemKey))
        assertNull(db.reportOverrideDao().byKey(me, itemKey))
    }

    @Test
    fun `a dependant cannot say it's fine to a tier B report, but can to a tier C one`() = runBlocking<Unit> {
        befriend(friend)
        prefs.stage.value = SignetDependantStatus.Stage.REQUEST_APPROVE
        val f = filter()
        report(friend, ReportType.HARASSMENT)
        assertIs<Verdict.Hide>(verdict(f))

        assertNull(f.markFine(itemKey), "refused: tier B")
        assertNull(db.reportOverrideDao().byKey(me, itemKey), "no override recorded")
        assertTrue(f.strikes.first().isEmpty(), "and no strike")
        assertIs<Verdict.Hide>(verdict(f))

        // Tier C on another item is blurred for a child, and may be overruled.
        val spamKey = "30580:$author:clip-2"
        report(friend, ReportType.SPAM, key = spamKey)
        assertIs<Verdict.Blur>(verdict(f, FilterItem(spamKey, author)))
        val receipt = assertNotNull(f.markFine(spamKey))
        assertEquals(listOf(friend), receipt.struck)
        assertEquals(Verdict.Show, verdict(f, FilterItem(spamKey, author)))

        // The sharer's own tag is tier B: a child cannot overrule an item that carries it.
        val taggedKey = "30580:$author:clip-3"
        report(friend, ReportType.SPAM, key = taggedKey)
        assertNull(f.markFine(taggedKey, contentWarningU18 = true))
        assertIs<Verdict.Hide>(verdict(f, FilterItem(taggedKey, author, contentWarningU18 = true)))
    }

    @Test
    fun `a rider's own items are never hidden from them`() = runBlocking {
        val f = filter()
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "x", owner = me, reporterPubkey = me, authorPubkey = me, itemKey = "30580:$me:mine", nipType = "illegal",
                skativeType = null, isPrivate = true, withdrawn = false, note = "", createdAt = clock / 1000, receivedAt = clock,
            ),
        )
        assertEquals(Verdict.Show, verdict(f, FilterItem("30580:$me:mine", me)))
    }

    @Test
    fun `a withdrawn report no longer flags`() = runBlocking {
        befriend(friend)
        report(friend, ReportType.ILLEGAL, at = clock / 1000 - 100)
        assertIs<Verdict.Hide>(verdict())
        report(friend, ReportType.ILLEGAL, at = clock / 1000 - 50, withdrawn = true)
        assertEquals(Verdict.Show, verdict())
    }

    // --- who gets the child defaults fails closed (decisions v0.2 §57) ---

    private val guardian = KeyGen.randomSigner()

    @Test
    fun `a known dependant whose guardian's newer record is unreadable keeps the child defaults`() = runBlocking<Unit> {
        befriend(friend)
        val child = childPairedTo(guardian)
        val sync = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        sync.refreshOnce()
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 100), child.transportSigner)
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 200, version = 99), child.transportSigner)
        // The raw cache now holds UNKNOWN, which the old reading took for an adult.
        prefs.stage.value = SignetDependantStatus.Stage.UNKNOWN
        val f = filter(sync.dependant)

        assertEquals(true, f.dependant.first())
        assertEquals(TierSettings.DEPENDANT, f.settings.first(), "clamped to the child defaults")
        report(friend, ReportType.HARASSMENT)
        assertIs<Verdict.Hide>(verdict(f))
        assertNull(f.markFine(itemKey), "a dependant cannot overrule a tier B flag")
        assertNull(db.reportOverrideDao().byKey(me, itemKey))

        // The sharer's own "not for under-18s" tag still counts for them.
        val tagged = FilterItem("30580:$author:tagged", author, contentWarningU18 = true)
        report(friend, ReportType.SPAM, key = tagged.itemKey)
        assertIs<Verdict.Hide>(verdict(f, tagged))
    }

    @Test
    fun `a child with no record yet, or an unknown stage, gets the child defaults`() = runBlocking<Unit> {
        val child = childPairedTo(guardian)
        val sync = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        sync.refreshOnce()
        assertEquals(true, filter(sync.dependant).dependant.first(), "no record on a child's own endpoint")

        sync.ingest(guardianStatus(guardian, child.transportPubkey, "supervised-weekends"), child.transportSigner)
        assertEquals(true, filter(sync.dependant).dependant.first(), "a stage this build does not know")

        // With no answer from the status reader at all, the raw cache alone also fails closed.
        prefs.stage.value = null
        val unwired = ReportFilter(
            db = db,
            signers = signers,
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            preferences = prefs,
            now = { clock },
        )
        assertEquals(true, unwired.dependant.first())
    }

    @Test
    fun `a likely adult and a full-autonomy rider keep the adult defaults`() = runBlocking<Unit> {
        befriend(friend)
        val adult = SignetStatusSync(selfSigningPersona(), StatusTestRelays(), StatusTestCache())
        adult.refreshOnce()
        val f = filter(adult.dependant)
        assertEquals(false, f.dependant.first())
        assertEquals(TierSettings.ADULT, f.settings.first())
        report(friend, ReportType.NUDITY)
        assertIs<Verdict.Blur>(verdict(f))
        assertNotNull(f.markFine(itemKey), "an adult may say it's fine")

        val child = childPairedTo(guardian)
        val autonomous = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        autonomous.refreshOnce()
        autonomous.ingest(guardianStatus(guardian, child.transportPubkey, "full-autonomy"), child.transportSigner)
        assertEquals(false, filter(autonomous.dependant).dependant.first())
    }
}
