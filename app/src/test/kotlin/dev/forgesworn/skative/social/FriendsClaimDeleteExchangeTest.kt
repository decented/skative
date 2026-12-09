package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.RemoteStickerCache
import dev.forgesworn.skative.data.db.*
import dev.forgesworn.skative.identity.*
import dev.forgesworn.skative.net.*
import dev.forgesworn.skative.protocol.*
import kotlinx.coroutines.*
import java.nio.file.Files
import kotlin.test.*

/** Real signatures, gift wraps, Room and cache files; each deletion intake works independently. */
class FriendsClaimDeleteExchangeTest : RoomTest() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://delete.test")
    private val pool = RelayPool(scope, listOf(relay.url), transportFactory = { relay.newTransport() })
    private val signer = KeyGen.randomSigner()
    private val other = KeyGen.randomSigner()
    private val me = loggedInSigners()
    private val cache = Files.createTempDirectory("friends-withdrawals").toFile()
    private var clock = 1_800_000_000_000L
    private val friends by lazy { FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())) }
    private val feed by lazy { FeedSync(db, friends, me, pool, now = { clock }, feedCacheDir = cache) }
    private val address get() = "30580:${signer.pubkeyHex}:clip-1"
    private val hash = "a".repeat(64)
    private val key = "b".repeat(64)
    private val image = "https://blossom.test/${"c".repeat(64)}"

    @AfterTest fun cleanup() { scope.cancel(); cache.deleteRecursively() }

    private suspend fun befriend(signer: Signer = this.signer) {
        db.friendDao().upsert(FriendEntity(signer.pubkeyHex, "Friend", null, 1, "QR", null))
    }

    private fun claim(at: Long) = SkativeClaim(
        id = "clip-1", sport = "skate", trick = "ollie", visibility = Visibility.FRIENDS,
        clipHash = hash, urls = listOf("https://blossom.test/$hash"), image = image,
    ).toUnsigned(at).let { it.copy(content = ClipCrypto.ClipKey(hash, key).toJson().toString()) }

    private suspend fun wrap(rumor: UnsignedEvent, sender: Signer = signer) {
        feed.receiveGiftWrap(Nip59.wrap(rumor, sender, me.requirePubkey(), clock / 1000))
    }

    private fun cachedFiles(): List<java.io.File> {
        val cacheKey = Digests.sha256(address.toByteArray()).toHex()
        val stickerKey = assertNotNull(RemoteStickerCache.keyFor(image, key))
        return listOf("$cacheKey.mp4", "$cacheKey.blob", "$cacheKey.mp4.part", "$cacheKey.blob.part",
            "$stickerKey-sticker.jpg", "$stickerKey-sticker.blob", "$stickerKey-sticker.blob.part")
            .map { cache.resolve(it).apply { writeText("cached") } }
    }

    private suspend fun deletion(at: Long, sender: Signer = signer, target: String = address) = sender.sign(
        UnsignedEvent(kind = 5, createdAt = at, tags = listOf(listOf("a", target)), content = ""),
    )

    @Test fun `kind 5 removes the claim caches and vouches`() = runBlocking<Unit> {
        befriend(); wrap(claim(100))
        val files = cachedFiles()
        db.vouchDao().upsert(VouchEntity("v", address, other.pubkeyHex, signer.pubkeyHex, hash, "watched", true, "", 100, null))
        // One this rider issued: their own record of saying so stays (review A P1-1).
        db.vouchDao().upsert(VouchEntity("mine", address, me.requirePubkey(), signer.pubkeyHex, hash, "watched", true, "", 100, null))
        feed.receiveClaimDeletion(deletion(101))
        assertNull(db.remoteClaimDao().byAddress(address))
        assertTrue(files.none { it.exists() })
        assertEquals(listOf("mine"), db.vouchDao().forClaim(address).map { it.id })
        assertEquals(101L, db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, address)?.withdrawnAt)
    }

    @Test fun `wrapped withdrawal alone removes the row and both caches`() = runBlocking<Unit> {
        befriend(); wrap(claim(100)); val files = cachedFiles()
        wrap(SkativeClaim.withdrawal("clip-1", 101))
        assertNull(db.remoteClaimDao().byAddress(address)); assertTrue(files.none { it.exists() })
        assertNotNull(db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, address))
    }

    @Test fun `out of order wraps stay out and newer shares return`() = runBlocking<Unit> {
        befriend(); wrap(SkativeClaim.withdrawal("clip-1", 101)); wrap(claim(100))
        assertNull(db.remoteClaimDao().byAddress(address))
        // A share at the withdrawal's own second wins, whichever came first (review A P3-1).
        wrap(claim(101))
        assertEquals(101L, db.remoteClaimDao().byAddress(address)?.createdAt)
        wrap(claim(102))
        assertEquals(102L, db.remoteClaimDao().byAddress(address)?.createdAt)
        assertNull(db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, address))
        wrap(SkativeClaim.withdrawal("clip-1", 101))
        assertEquals(102L, db.remoteClaimDao().byAddress(address)?.createdAt)
    }

    @Test fun `held share wins ties and tombstone time never decreases`() = runBlocking<Unit> {
        befriend(); wrap(claim(100)); wrap(SkativeClaim.withdrawal("clip-1", 100))
        assertNotNull(db.remoteClaimDao().byAddress(address))
        wrap(SkativeClaim.withdrawal("clip-1", 99))
        assertEquals(100L, db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, address)?.withdrawnAt)
    }

    @Test fun `another author cannot withdraw a friend claim or train`() = runBlocking<Unit> {
        befriend(); befriend(other); wrap(claim(100))
        feed.receiveClaimDeletion(deletion(101, other))
        // A withdrawal's coordinate always comes from the authenticated seal, never its content.
        wrap(SkativeClaim.withdrawal("clip-1", 101), other)
        assertNotNull(db.remoteClaimDao().byAddress(address))
        assertNull(db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, address))
        wrap(train(100)); wrap(FriendTrains.withdrawal(hash, 21, 101), other)
        assertNotNull(db.remoteTrainDao().byId("${signer.pubkeyHex}:$hash"))
    }

    @Test fun `refresh clears old public deletions without since or k`() = runBlocking<Unit> {
        befriend(); assertTrue(pool.awaitReady(5_000))
        relay.seed(signer.sign(claim(100).copy(content = "")))
        feed.refreshOnce(); assertNotNull(db.remoteClaimDao().byAddress(address))
        relay.seed(deletion(101)); feed.refreshOnce()
        assertNull(db.remoteClaimDao().byAddress(address))
        val filter = relay.reqs().flatten().first { it.kinds == listOf(5) }
        assertNull(filter.since); assertEquals(500, filter.limit); assertTrue(filter.tags.isEmpty())
        assertTrue(signer.pubkeyHex in assertNotNull(filter.authors))
        assertTrue(me.requirePubkey() in assertNotNull(filter.authors))
    }

    @Test fun `live kind 5 subscription clears leftovers`() = runBlocking<Unit> {
        befriend(); assertTrue(pool.awaitReady(5_000)); wrap(claim(100))
        feed.start(scope)
        withTimeout(5_000) { while (relay.reqs().flatten().none { it.kinds == listOf(5) }) delay(10) }
        relay.inject(deletion(101))
        withTimeout(5_000) { while (db.remoteClaimDao().byAddress(address) != null) delay(10) }
        assertNull(relay.reqs().flatten().first { it.kinds == listOf(5) }.since)
        feed.stop()
    }

    private fun train(at: Long): UnsignedEvent = Nip71Video(
        kind = 21, title = "Train", hashtags = listOf("skative", "skateboarding", Publisher.TRAIN_HASHTAG),
        variants = listOf(Nip71Video.Imeta("https://blossom.test/$hash", "video/mp4", hash, image = image)),
    ).toUnsigned(at).copy(content = ClipCrypto.ClipKey(hash, key).toJson().toString())

    @Test fun `train deletion evicts caches and rejects old wraps`() = runBlocking<Unit> {
        befriend(); wrap(train(100))
        val id = "${signer.pubkeyHex}:$hash"; val trainAddress = "train:$id"
        val cacheKey = Digests.sha256(trainAddress.toByteArray()).toHex()
        val file = cache.resolve("$cacheKey.mp4").apply { writeText("cached") }
        val sticker = cache.resolve("${RemoteStickerCache.keyFor(image, key)}-sticker.jpg").apply { writeText("sticker") }
        wrap(FriendTrains.withdrawal(hash, 21, 101))
        assertNull(db.remoteTrainDao().byId(id)); assertFalse(file.exists()); assertFalse(sticker.exists())
        assertEquals(101L, db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, trainAddress)?.withdrawnAt)
        wrap(train(100)); assertNull(db.remoteTrainDao().byId(id))
        wrap(train(102)); assertNotNull(db.remoteTrainDao().byId(id))
        assertNull(db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, trainAddress))
    }

    @Test fun `withdrawals cap skew expire and keep 200 per author`() = runBlocking<Unit> {
        befriend()
        feed.withdrawClaim(address, signer.pubkeyHex, Long.MAX_VALUE)
        assertEquals(clock / 1000 + 86400, db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, address)?.withdrawnAt)
        for (i in 0..200) { clock += 1000; feed.withdrawClaim("30580:${signer.pubkeyHex}:c$i", signer.pubkeyHex, clock / 1000) }
        assertNull(db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, address))
        clock += 31L * 86400 * 1000
        feed.withdrawClaim(address, signer.pubkeyHex, clock / 1000)
        assertNull(db.remoteWithdrawalDao().byAddress(signer.pubkeyHex, "30580:${signer.pubkeyHex}:c200"))
    }

    @Test fun `old app rejects a withdrawal without sport or trick`() {
        val rumor = SkativeClaim.withdrawal("clip-1", 100)
        assertNull(SkativeClaim.parse(rumor)); assertNull(ClipCrypto.parseFriendRumor(rumor))
        assertEquals("clip-1", SkativeClaim.parseWithdrawal(rumor))
    }

    /** Review A P1-1: the self-wrap of a Friends -> Private never costs the rider their friends' vouches. */
    @Test fun `my own withdrawn claim keeps every vouch on it`() = runBlocking<Unit> {
        val mine = me.requireSigner()
        val myAddress = "30580:${mine.pubkeyHex}:clip-1"
        wrap(claim(100), sender = mine)
        assertNotNull(db.remoteClaimDao().byAddress(myAddress))
        db.vouchDao().upsert(VouchEntity("friend", myAddress, other.pubkeyHex, mine.pubkeyHex, hash, "watched", true, "", 100, null))

        wrap(SkativeClaim.withdrawal("clip-1", 101), sender = mine)

        assertNull(db.remoteClaimDao().byAddress(myAddress))
        assertEquals(listOf("friend"), db.vouchDao().forClaim(myAddress).map { it.id })
    }

    /** Review A P3-1: a tie keeps the share in either arrival order, for trains as for claims. */
    @Test fun `a train share at the withdrawal's second wins in either order`() = runBlocking<Unit> {
        befriend()
        val id = "${signer.pubkeyHex}:$hash"
        wrap(FriendTrains.withdrawal(hash, 21, 100)); wrap(train(100))
        assertNotNull(db.remoteTrainDao().byId(id))
        wrap(FriendTrains.withdrawal(hash, 21, 100))
        assertNotNull(db.remoteTrainDao().byId(id))
    }
}
