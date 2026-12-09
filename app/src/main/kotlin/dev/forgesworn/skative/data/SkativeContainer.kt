package dev.forgesworn.skative.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.AndroidKeystoreVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.PrefsKeyValueStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.media.roll.QuickKeep
import dev.forgesworn.skative.media.roll.RollWriter
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.Connectivity
import dev.forgesworn.skative.net.LnurlClient
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.OkHttpRelayTransport
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.notify.cancelWhenRiderLeaves
import dev.forgesworn.skative.social.FeedSync
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.NoNetworkYet
import dev.forgesworn.skative.social.OutboxProcessor
import dev.forgesworn.skative.social.OutboxService
import dev.forgesworn.skative.social.Publisher
import dev.forgesworn.skative.social.RoomOutboxStore
import dev.forgesworn.skative.social.SignerUnavailable
import dev.forgesworn.skative.social.checkSignsAs
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * A hand-rolled service locator. The app is small enough that a DI framework
 * would cost more than it saves, and keeping construction here means the
 * composables only ever see view models.
 */
class AppContainer internal constructor(internal val storage: RiderStorage) {
    private val context = storage

    // Before any of this rider's preferences is opened (review M4).
    init { storage.adoptLegacyPreferences() }

    val onboardingPreferences = OnboardingPreferences(context)


    /**
     * When this process started: a [QuickKeep] note older than this was left
     * by a process that died, and nothing can still be writing its take.
     */
    private val startedAtMillis: Long = System.currentTimeMillis()

    val database: SkativeDatabase = SkativeDatabase.build(context, storage.databaseName)

    val mediaStorage: MediaStorage = MediaStorage(context)

    val scrapbook: ScrapbookRepository = ScrapbookRepository(
        db = database,
        deleteClipFiles = { clip -> mediaStorage.deleteFilesFor(clip) },
        // §25m: a whole-take clip's file is also the take on the rolls shelf,
        // and a deleted claim must not take the rider's footage with it.
        takeFileFor = { sourceId -> mediaStorage.takeFile(sourceId) },
        // §36b: a friend who suggested a trick hears when the rider lands it.
        // Read when it fires: [suggestions] is built further down.
        onLanded = { sport, trickId, contextId, modifierIds ->
            suggestions.onLanded(sport, trickId, contextId, modifierIds)
        },
    )

    val catalogue: CatalogueRepository = CatalogueRepository(context.assets)

    val identity: IdentityStore = IdentityStore(
        IdentityStore.riderStore(PrefsKeyValueStore(context), PrefsKeyValueStore(context, "skative_profile_${storage.directory}")),
        AndroidKeystoreVault(),
    )

    val signers: SignerProvider = SignerProvider(identity)

    /** The newest kind 0 seen for each rider who logs in here; what a profile edit merges onto. */
    val ownProfiles: dev.forgesworn.skative.identity.OwnProfileCache =
        dev.forgesworn.skative.identity.OwnProfileCache(PrefsKeyValueStore(context, "skative_own_profiles"))

    /**
     * The one door every "this needs an account" tap goes through (login-gate
     * plan, part C): see [dev.forgesworn.skative.identity.LoginGate].
     */
    val loginGate: dev.forgesworn.skative.identity.LoginGate =
        dev.forgesworn.skative.identity.LoginGate(signers)
    val loginNavigation = dev.forgesworn.skative.ui.nav.LoginNavigation(signers)

    /**
     * One scope for everything that outlives a screen: the relay sockets, the
     * feed subscriptions and the outbox. Tied to the process, not to a
     * lifecycle, because a publish must not be cancelled by the rider putting
     * the phone in their pocket.
     */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val networkSettings: NetworkSettings = NetworkSettings(context)

    val connectivity: Connectivity = Connectivity(context)

    val relayPool: RelayPool = RelayPool(
        scope = appScope,
        transportFactory = { url -> OkHttpRelayTransport(url) },
    )

    /**
     * Drives a Signet pairing to completion on [appScope], not on whichever
     * `ViewModel` started it -- see
     * [dev.forgesworn.skative.identity.SignetPairingCoordinator].
     */
    val signetPairing: dev.forgesworn.skative.identity.SignetPairingCoordinator get() = SkativeContainer.pairing

    /**
     * Tries the remembered pairing again when there is a reason to think My
     * Signet might answer now: at start, when the network comes back, when
     * the app comes to the front, and when the rider asks.
     */
    val signetReconnect: dev.forgesworn.skative.identity.SignetReconnector =
        dev.forgesworn.skative.identity.SignetReconnector(
            scope = appScope,
            reconnect = { signetPairing.reconnect() },
        )

    val blossom: BlossomClient = BlossomClient()

    /** Friends' stickers, opened with the keys their clips came with (§35 item 2). */
    val remoteStickers: RemoteStickerCache =
        RemoteStickerCache(java.io.File(context.cacheDir, RemoteClipCache.DIRECTORY), blossom)

    internal val contacts = dev.forgesworn.skative.contacts.SignetContactsRepository(
        signers = signers,
        cache = dev.forgesworn.skative.contacts.ContactsCache(
            PrefsKeyValueStore(context, "skative_contacts_${storage.directory}"), AndroidKeystoreVault(),
        ),
        relay = dev.forgesworn.skative.contacts.ContactsRelayPool(appScope) { OkHttpRelayTransport(it) }.io(),
        scope = appScope,
        elapsedMs = android.os.SystemClock::elapsedRealtime,
        reconnectSignet = { signetReconnect.nudge() },
    )
    private val friendProfiles = dev.forgesworn.skative.identity.PublicFriendProfiles(
        relayPool,
        dev.forgesworn.skative.identity.OwnProfileCache(PrefsKeyValueStore(context, "skative_friend_profiles")),
        appScope,
    )
    val friends: FriendsRepository = FriendsRepository(database, identity, contacts = contacts, publicProfiles = friendProfiles)

    val parts: PartsRepository = PartsRepository(database, mediaStorage, dev.forgesworn.skative.media.FrameExtractor(context))

    val partPublisher: dev.forgesworn.skative.social.PartPublisher = dev.forgesworn.skative.social.PartPublisher(
        db = database, signers = signers,
        transport = dev.forgesworn.skative.social.PartTransport.of(relayPool),
        blossom = BlossomClient(BlossomClient.defaultClient.newBuilder()
            .writeTimeout(15, java.util.concurrent.TimeUnit.MINUTES).build()),
        server = { networkSettings.blossomServer.first() },
        recipients = { friends.privateRecipients() },
        publicAllowed = { feedGate.publicSharing.first() },
        cacheDir = context.cacheDir.resolve("part-outbox"),
    )

    val publisher: Publisher = Publisher(
        db = database,
        partPublisher = { partPublisher },
        scrapbook = scrapbook,
        friends = friends,
        signers = signers,
        pool = relayPool,
        blossom = blossom,
        media = mediaStorage,
        settings = networkSettings,
        cacheDir = context.cacheDir.resolve("outbox"),
        // Read when a job runs, not now: [sponsorships] is built further down,
        // and a brand owner should see their own team the moment they approve
        // somebody rather than when the event comes back off a relay.
        sponsorships = { sponsorships },
        // The same, for §21d: a venue's owner should see their coach on the
        // listing the moment they vouch, not when a relay echoes it back.
        coaches = { coaches },
        ownProfiles = ownProfiles,
        // §4 and §21c, read at the tap and at the send. Wrapped in a lazy
        // `flow` for [sponsorships]' reason: [feedGate] is built further down,
        // and the builder's body does not run until something collects it,
        // which is long after the container is assembled.
        publicSharing = flow { emitAll(feedGate.publicSharing) },
        rsvpPublishing = flow { emitAll(feedGate.rsvpPublishing) },
        ownName = { identity.profile.value.displayName },
        // Report abuse v1a, decision 3: a dependant's report is never published. Read at the tap and again in the
        // job, failing closed (decisions v0.2 §57): anyone not likely an adult or at full autonomy is a dependant.
        // A lambda because [signetStatus] is built further down.
        reporterIsDependant = { signetStatus.isDependantNow() },
        // Q1: a public report waits until My Signet has been asked since this sign-in, trying a read itself if
        // the start-up one has not finished; until then the rider reads as a dependant anyway.
        reporterStageKnown = { signetStatus.ensureAttempted() },
        // The daily limit counts new reports sent from this phone, kept apart from the rows a withdrawal deletes.
        reportQuota = object : dev.forgesworn.skative.social.ReportQuota {
            override suspend fun count(sinceMs: Long): Int = feedPreferences.count(sinceMs)
            override suspend fun record(atMs: Long) = feedPreferences.record(atMs)
        },
        // §42: an accepted whole train is shared onwards as a cut of the
        // rider's own segment, never the train.
        cutRange = { input, startMs, endMs, output ->
            dev.forgesworn.skative.media.ClipTrimmer(context)
                .trim(android.net.Uri.fromFile(input), startMs, endMs, output)
        },
    )

    val outboxStore: RoomOutboxStore = RoomOutboxStore(database)

    val outbox: OutboxService = OutboxService(
        scope = appScope,
        processor = OutboxProcessor(
            outboxStore,
            activePubkey = { signers.activePubkey.value },
            signerReachable = { signers.signetReachable.value },
        ) { job, progress ->
            // Nothing goes out until at least one relay is up: a publish
            // attempted while the sockets are still opening would burn one of
            // the job's few attempts on a race rather than on a real failure.
            //
            // And if none comes up, the job does not run at all. It used to
            // run anyway -- every relay TimedOut, nothing accepted, throw --
            // which spent an attempt on a network that was never there and
            // FAILED the job after five polls in the rider's pocket.
            if (!relayPool.awaitReady()) throw NoNetworkYet("no relay is up yet")
            // Asked again after the wait for a relay, which can be long enough
            // for My Signet to have gone quiet: every job signs, and one that
            // cannot is waiting, not failing.
            if (!signers.signetReachable.value) throw SignerUnavailable("My Signet isn't answering right now.")
            // And whether it is still the same rider: the wait is long enough
            // to log out and in as somebody else.
            signers.checkSignsAs(job)
            publisher.run(job, progress)
        },
        online = connectivity.online,
        activePubkey = signers.activePubkey,
        signerReachable = signers.signetReachable,
        waitingCount = { pubkey -> outboxStore.observeWaitingCount(pubkey) },
        onWake = { relayPool.wakeAll() },
        // A delete of an old tutorial copy that ran out of attempts while its server was down: nothing shows
        // it to the rider, so once per process it goes back to the queue.
        onStart = { outboxStore.reviveBlobDeletes(System.currentTimeMillis()) },
    )

    /** Trains: one clip, several riders (decisions-v0.2 §15). */
    val trains: TrainsRepository = TrainsRepository(database)

    /**
     * What actually cuts a train up.
     *
     * After [outbox] on purpose: a friend's segment ends with a queued offer,
     * and a saver holding a half-built queue would have nowhere to put it.
     */
    val trainSaver: TrainSaver = TrainSaver(
        context = context.applicationContext,
        trains = trains,
        scrapbook = scrapbook,
        catalogue = catalogue,
        media = mediaStorage,
        db = database,
        publisher = publisher,
        outbox = outbox,
    )

    /** Lines: the same rider, several tricks, one take (decisions-v0.2 §25o). */
    val lines: LinesRepository = LinesRepository(database, deleteClipFiles = { clip -> mediaStorage.deleteFilesFor(clip) })

    /** Cuts a line into its tricks, each an ordinary claim. */
    val lineSaver: LineSaver = LineSaver(
        context = context.applicationContext,
        lines = lines,
        scrapbook = scrapbook,
        catalogue = catalogue,
        media = mediaStorage,
        db = database,
    )

    /** The rider's side of a train: the offers inbox, Accept and Decline (§15). */
    val offers: dev.forgesworn.skative.social.OffersRepository =
        dev.forgesworn.skative.social.OffersRepository(
            db = database,
            scrapbook = scrapbook,
            catalogue = catalogue,
            media = mediaStorage,
            blossom = blossom,
            publisher = publisher,
            cacheDir = context.cacheDir.resolve("offers"),
        )

    /**
     * The game of SKATE by post (§19).
     *
     * After [publisher] and before [feed]: it queues challenges and moves, and
     * the inbox hands it what arrives. Neither edge is a cycle -- games knows
     * nothing about the feed.
     */
    val games: dev.forgesworn.skative.social.GamesRepository =
        dev.forgesworn.skative.social.GamesRepository(
            db = database,
            scrapbook = scrapbook,
            signers = signers,
            publisher = publisher,
            progression = { progressionPreferences.settings.first() },
        )

    /** What the rider said "not for me" to on the Bag's suggestions, and the friends muted for them. */
    val suggestionPreferences: SuggestionPreferences = SuggestionPreferences(context)

    /**
     * Friends suggesting tricks (§36b). After [games] and before [feed], which
     * hands it the two rumors; [scrapbook] reaches it by lambda
     * (`onLanded`), because it is built first.
     */
    val suggestions: dev.forgesworn.skative.social.SuggestionsRepository =
        dev.forgesworn.skative.social.SuggestionsRepository(
            db = database,
            friends = friends,
            signers = signers,
            publisher = publisher,
            scrapbook = scrapbook,
            mutes = suggestionPreferences,
            kick = { outbox.kick() },
        )

    /** Whether tutorials play in Skative's own player (§32c). Off by default. */
    val tutorialPreferences: TutorialPreferences = TutorialPreferences(context)

    /** The one request Skative makes to Google for a tutorial before a tap: its title, at save time. */
    val youTubeOEmbed: dev.forgesworn.skative.net.YouTubeOEmbed = dev.forgesworn.skative.net.YouTubeOEmbed()

    /** Saved YouTube tutorial links, the rider's own and friends' (§32, §35 session 11). */
    val tutorials: dev.forgesworn.skative.social.TutorialsRepository =
        dev.forgesworn.skative.social.TutorialsRepository(
            db = database,
            friends = friends,
            signers = signers,
            publisher = publisher,
            kick = { outbox.kick() },
        )

    /**
     * Uploaded tutorial videos, the rider's own and friends' (§29a, §35
     * session 14). A friend's is fetched into the same cache a friend's clip is,
     * under a name made from its address.
     */
    val tutorialVideos: dev.forgesworn.skative.social.TutorialVideosRepository =
        dev.forgesworn.skative.social.TutorialVideosRepository(
            db = database,
            friends = friends,
            signers = signers,
            publisher = publisher,
            tutorialsDir = mediaStorage.tutorialsDir,
            cache = RemoteClipCache(java.io.File(context.cacheDir, RemoteClipCache.DIRECTORY), blossom),
            kick = { outbox.kick() },
            jobsFor = { id -> outboxStore.observeForClaim(id) },
            trim = { sourceUri, startMs, endMs, output, sourceWidth, sourceHeight, rotationDegrees, maxShortSide, onProgress ->
                dev.forgesworn.skative.media.ClipTrimmer(context).trim(
                    sourceUri = sourceUri,
                    startMs = startMs,
                    endMs = endMs,
                    output = output,
                    sourceWidth = sourceWidth,
                    sourceHeight = sourceHeight,
                    rotationDegrees = rotationDegrees,
                    onProgress = onProgress,
                    maxShortSide = maxShortSide,
                )
            },
        )

    /**
     * The gift-wrap inbox, and the one thing it cannot do for itself.
     *
     * §15's automatic filmer vouch is queued rather than published inline --
     * an acceptance can arrive on a train, in a car park, with no signal --
     * and the queue is the publisher's. Handed in as a lambda because the
     * publisher would otherwise need a FeedSync of its own and the container
     * would have a cycle in it.
     */
    val reportInbox: dev.forgesworn.skative.social.ReportInbox = dev.forgesworn.skative.social.ReportInbox(
        db = database,
        friends = friends,
    )

    val feed: FeedSync = FeedSync(
        feedCacheDir = context.cacheDir.resolve("feed"),
        db = database,
        friends = friends,
        signers = signers,
        pool = relayPool,
        onAccepted = { acceptance ->
            val vouch = dev.forgesworn.skative.protocol.FilmerVouch.forAcceptance(acceptance)
            if (vouch != null) {
                publisher.vouch(
                    claimAddress = vouch.claimAddress,
                    claimantPubkey = vouch.claimantPubkey,
                    claimContentHash = vouch.claimContentHash,
                    method = vouch.method,
                    clean = vouch.clean,
                    comment = vouch.comment,
                    // Wrapped, decided by [PublishGate.wrapVouch]: the claim it
                    // names is Private (§4), and a public attestation would
                    // publish the existence of one.
                    role = dev.forgesworn.skative.protocol.FilmerVouch.FILMER,
                )
                outbox.kick()
            }
        },
        // §17: a rider asking a brand for flow. Kept only when this device's
        // rider is the brand's verified owner -- the repository checks that,
        // because it is a question about the ownership table rather than
        // about the wrap.
        onSponsorRequest = { rumor, sender, me ->
            runCatching { sponsorships.ingestRequest(rumor, sender, me) }
        },
        // §19: the challenge, the moves and the one private disagreement.
        games = games,
        openedWraps = dev.forgesworn.skative.social.DataStoreOpenedWraps(context),
        // §36b: a friend's trick suggestion and "I landed it".
        suggestions = suggestions,
        // §32: a friend's saved YouTube link and its withdrawal.
        tutorials = tutorials,
        // §29a, §29b: a friend's uploaded tutorial and a friend's "it worked for me".
        tutorialVideos = tutorialVideos,
        // Report abuse v1a: private reports, second looks and public reports.
        reports = reportInbox,
    )

    val spotPreferences: SpotPreferences = SpotPreferences(context)

    /** The bundled towns and cities "Choose a town" searches. */
    val towns: TownCatalogue = TownCatalogue(context.assets)

    /**
     * The area the rider chose for the directory (§46), shared by the Spots
     * and Events tabs so choosing it on one moves the other. Only the
     * truncated cell is stored; the phone's own fix stays in memory.
     */
    val directoryArea: DirectoryArea = DirectoryArea(
        load = spotPreferences::directoryLocation,
        save = spotPreferences::setDirectoryLocation,
        scope = appScope,
        townsNamed = towns::named,
    )

    /** The roll recorder's window and resolution, remembered between rolls (§16). */
    val rollPreferences: RollPreferences = RollPreferences(context)

    /** How many distinct landed clips put a trick in the bag (§3, default three). */
    val progressionPreferences: ProgressionPreferences = ProgressionPreferences(context)

    /** Writes a kept roll into the gallery, and registers what it wrote (§16). */
    val rollWriter: dev.forgesworn.skative.media.roll.RollWriter =
        dev.forgesworn.skative.media.roll.RollWriter(context.applicationContext)

    val rollLibrary: dev.forgesworn.skative.media.roll.RollLibrary =
        dev.forgesworn.skative.media.roll.RollLibrary(context.applicationContext, mediaStorage)

    /** The Everyone feed's switch and the guardian's cached word about it (§14). */
    val feedPreferences: FeedPreferences = FeedPreferences(context)

    /** My Signet's word about this pairing, including whether an adult's read completed without a record. */
    val signetStatus: SignetStatusSync = SignetStatusSync(signers, StatusRelays.of(relayPool), feedPreferences)

    /**
     * Everything the feed's switch depends on, in one flow.
     *
     * Built here rather than in a view model because two screens read it --
     * Settings, to draw the toggle, and the Friends tab, to decide whether the
     * segment exists at all -- and two copies of the rule would be two chances
     * for them to disagree.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val feedGate: FeedGateway = FeedGateway(
        identityKind = signers.login.map { FeedGateway.identityKind(it) },
        // Per identity, not per device: the switch belongs to the rider who
        // set it, and a phone that holds two riders must not hand one of them
        // the other's consent.
        // Logged out, there is no rider to have switched it on.
        userToggle = signers.activePubkey.flatMapLatest { pubkey ->
            pubkey?.let { feedPreferences.feedEnabled(it) } ?: kotlinx.coroutines.flow.flowOf(false)
        },
        // The policy whole, so the stage and the adult answer always come from the same moment.
        guardian = signetStatus.policy,
    )

    /**
     * [feedGate]'s answer as this process last heard it, held from the moment
     * the container exists (navigation overhaul review, P3-1).
     *
     * [FeedGateway.access] is a cold combine of DataStore reads: a screen
     * collecting it afresh sees nothing for a frame or more, and had to guess.
     * Started eagerly here, a Feed tab composed again -- back from the
     * player, back from Settings with the switch just turned off -- reads the
     * real answer on its first frame. Null only in the first moments of a cold
     * start, before the first read lands; a screen reads that as closed, and
     * the Everyone player waits for a real answer.
     */
    val feedAccess: kotlinx.coroutines.flow.StateFlow<dev.forgesworn.skative.protocol.FeedAccess?> =
        feedGate.access.stateIn(appScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, null)

    /** The rider's own moderation of the open feed: NIP-51 mutes (§14). */
    val mutes: dev.forgesworn.skative.social.MuteRepository = dev.forgesworn.skative.social.MuteRepository(
        db = database,
        signers = signers,
        pool = relayPool,
        preferences = feedPreferences,
        publisher = publisher,
        contacts = contacts,
    )

    /** The reports the rider has made, and withdrawing them (§35 session 7). */
    val reports: dev.forgesworn.skative.social.ReportsRepository = dev.forgesworn.skative.social.ReportsRepository(
        db = database,
        signers = signers,
        publisher = publisher,
        isDependant = { signetStatus.isDependantNow() },
    )

    /**
     * The report filter (report abuse v1a): every feed that shows other
     * riders' clips runs its items through [dev.forgesworn.skative.social.ReportFilter.filter]
     * (S3 wires it in), and the "It's fine" and settings calls go through it.
     */
    val reportFilter: dev.forgesworn.skative.social.ReportFilter = dev.forgesworn.skative.social.ReportFilter(
        db = database,
        signers = signers,
        friends = friends,
        preferences = feedPreferences,
        dependantSource = signetStatus.dependant,
    )

    /**
     * The Everyone feed's subscription.
     *
     * Like [spotSync] and unlike [feed], it is not started with the process: a
     * rider with the feed switched off must not be paying for a subscription
     * to every skate video on Nostr, and one who has never opened the segment
     * should not either.
     */
    val everyoneFeed: EveryoneFeedSync = EveryoneFeedSync(
        db = database,
        relays = StatusRelays.of(relayPool),
        mutes = mutes,
        me = { signers.activePubkey.value.orEmpty() },
        canShow = mutes::publicFeedAllowed,
        partCacheDir = context.cacheDir.resolve(RemoteClipCache.DIRECTORY),
    )

    /** The ICS feeds spots name, fetched on demand and cached for an hour (§12). */
    val calendars: CalendarFeeds = CalendarFeeds()

    /**
     * The Spots tab's filters, for as long as the process lives (§12).
     *
     * Here rather than in the view model so that leaving the tab and coming
     * back does not silently drop what the rider ticked, and deliberately not
     * in DataStore: a filter is where the rider is *today*, and a phone opened
     * next week in another town should start from everything rather than from
     * "indoor, open now" and an empty list.
     */
    val spotFilter: kotlinx.coroutines.flow.MutableStateFlow<dev.forgesworn.skative.core.SpotFilter> =
        kotlinx.coroutines.flow.MutableStateFlow(dev.forgesworn.skative.core.SpotFilter())

    val spots: SpotsRepository = SpotsRepository(
        db = database,
        assets = context.assets,
        signers = signers,
        friends = friends,
        publisher = publisher,
        scope = appScope,
        // §4/§21c: a spot record, a flag and a reply are public and place the
        // rider at a named park; a dependant's are refused like a Public clip.
        // Lazy for the reason [publisher]'s gates are: [feedGate] is built later.
        publicPublishing = flow { emitAll(feedGate.publicSharing) },
    )

    /**
     * The Spots tab's subscription. Unlike [feed] it is not started here: a
     * rider who never opens the tab should not be paying for a subscription to
     * two thousand parks (decisions-v0.2 §12).
     */
    val spotSync: SpotSync = SpotSync(spots, relayPool)

    /** Jams, comps and lessons: the Events segment of the Spots tab (§13). */
    val events: EventsRepository = EventsRepository(
        db = database,
        signers = signers,
        publisher = publisher,
        // §21c: a dependant's answer to an event is kept on their phone and
        // never published. The same gate the coach contact link reads, for
        // the same reason it is not [feedGate.access].
        rsvpPublishing = feedGate.rsvpPublishing,
        // An event, its edits and its call-off name a place and a time the
        // host will be at, so they close on the same stage as a Public clip.
        publicPublishing = flow { emitAll(feedGate.publicSharing) },
    )

    /** The Events segment's subscription, opened and closed with the tab like [spotSync]. */
    val eventSync: EventSync = EventSync(events, spots, relayPool)

    /**
     * "Rides for", as resolved from a brand's word and never from a rider's
     * (§17).
     *
     * After [spots] because the daily well-known pass needs the directory and
     * the ownership table, and before nothing: the sponsorships show on the
     * Identity screen, on friend rows, on feed author lines and on clip
     * screens, so like the supporter badge there is no one screen whose
     * lifetime the subscription could follow.
     */
    val sponsorships: SponsorshipRepository = SponsorshipRepository(database)

    /**
     * What has been said about coaches (§21d).
     *
     * After [spots] because attesting that a coach works somewhere is refused
     * unless the rider is a verified owner of that spot, and that check reads
     * the ownership table.
     */
    val coaches: CoachesRepository = CoachesRepository(
        db = database,
        publisher = publisher,
        signers = signers,
        spots = spots,
    )

    /**
     * The subscription behind the coach attestations: by subject for the
     * venues' and riders' word, and by author for the pinned verifier's.
     *
     * Not tied to a screen's lifetime, like the sponsorships: a coach's badges
     * show on a spot page, a coach's page and a trick's "Get coached" line.
     */
    val coachSync: CoachSync = CoachSync(coaches = coaches, spots = spots, pool = relayPool)

    val sponsorshipSync: SponsorshipSync = SponsorshipSync(
        sponsorships = sponsorships,
        spots = spots,
        pool = relayPool,
    )

    /** The LNURL-pay round trip's HTTP half. Two GETs; the parsing is the protocol's. */
    val lnurl: LnurlClient = LnurlClient()

    /** The project's Lightning provider key, learned from its own LNURL endpoint (§13a). */
    val supportPreferences: SupportPreferences = SupportPreferences(context, lnurl)

    /**
     * The supporter badge, from zap receipts and the project's attestations
     * (§13a).
     *
     * The provider key is handed in as a supplier rather than a value: it is
     * fetched over the network the first time a receipt turns up, and a
     * receipt that arrives before this device knows who witnesses payments
     * grants nothing.
     */
    val support: SupportRepository = SupportRepository(
        db = database,
        providerKey = { supportPreferences.providerPubkey() },
    )

    /**
     * The badge's subscription.
     *
     * Started with the process rather than with a tab, unlike [spotSync]: the
     * badge shows on friend rows, on vouches and on business listings all over
     * the app, so there is no one screen whose lifetime it could follow. It is
     * inert while the project key is unset, so an unconfigured build pays
     * nothing for it.
     */
    val supportSync: SupportSync = SupportSync(support, relayPool)

    /**
     * Which half of the Spots tab the rider is looking at (§13).
     *
     * Here rather than in the view model for the same reason [spotFilter] is:
     * opening a spot and coming back should not silently throw the rider from
     * Events to Places. Not in DataStore either -- the segment is where they
     * are right now, not a setting.
     */
    val spotsSegment: kotlinx.coroutines.flow.MutableStateFlow<dev.forgesworn.skative.ui.events.SpotsSegment> =
        kotlinx.coroutines.flow.MutableStateFlow(dev.forgesworn.skative.ui.events.SpotsSegment.PLACES)

    /**
     * List, Calendar or Map: which way the rider is reading the events (§18d).
     *
     * Kept beside [spotsSegment] and for its reason -- opening an event and
     * coming back must not drop somebody from the map into a list -- and out
     * of DataStore for it too: this is where they are now, not a setting they
     * chose once. It also matters that it is not in the view model, because
     * the map has a MapView that is disposed the moment the view changes, and
     * a view choice that reset on recreation would refetch tiles for nothing.
     */
    val eventsView: kotlinx.coroutines.flow.MutableStateFlow<dev.forgesworn.skative.ui.events.EventsView> =
        kotlinx.coroutines.flow.MutableStateFlow(dev.forgesworn.skative.ui.events.EventsView.LIST)

    /**
     * A `bunker://` or `nostrconnect://` link the launcher handed us, waiting
     * for the Identity screen to pick it up.
     *
     * Here rather than in a nav argument because it arrives at the *activity*,
     * before there is a nav graph to put it on, and it must survive the hop to
     * the Identity screen. Consumed exactly once, by [dev.forgesworn.skative
     * .ui.identity.IdentityViewModel]: it lands in the paste field and the
     * rider still presses Connect. Nothing external gets to re-point this
     * phone's signer on its own.
     */
    val pendingSignerUri: kotlinx.coroutines.flow.MutableStateFlow<String?> =
        kotlinx.coroutines.flow.MutableStateFlow(null)

    /**
     * Where an export or a restore actually runs (decisions-v0.2 §7).
     *
     * On [appScope] rather than on a view model's, because backing up is the
     * one thing in the app that a rider starts and then walks away from: the
     * old code cancelled a half-written zip the moment they left Settings and
     * left a truncated file sitting at the name they chose.
     */
    val backups: dev.forgesworn.skative.data.export.BackupCoordinator =
        dev.forgesworn.skative.data.export.BackupCoordinator(appScope)

    /** The automatic backup's own settings and history (§35 session 4). */
    val autoBackupPreferences: dev.forgesworn.skative.data.export.AutoBackupPreferences =
        dev.forgesworn.skative.data.export.AutoBackupPreferences(context)

    /** Settings > Notifications: on/off, how often, Wi-Fi only (§25d). */
    val notificationPreferences: dev.forgesworn.skative.notify.NotificationPreferences =
        dev.forgesworn.skative.notify.NotificationPreferences(context)

    /** The periodic inbox check's schedule, re-established in [startSocial] and on every Settings change (§25d). */
    val inboxScheduler: dev.forgesworn.skative.notify.InboxCheckScheduler =
        dev.forgesworn.skative.notify.InboxCheckScheduler(context.applicationContext, storage.owner)

    /** What the inbox check has already told this rider about (§25d). */
    val inboxLedger: dev.forgesworn.skative.notify.InboxLedger =
        dev.forgesworn.skative.notify.DataStoreInboxLedger(context)

    /** Whether any activity is on screen; registered by the Application. */
    val foreground get() = SkativeContainer.foreground

    /**
     * Everywhere the inbox check looks for something to tell the rider about
     * (§25d). To notify about a new kind of thing, implement
     * [dev.forgesworn.skative.notify.InboxSource] and add it to this list.
     */
    val inboxSources: List<dev.forgesworn.skative.notify.InboxSource> = listOf(
        dev.forgesworn.skative.notify.GamesSource(games = { games.observeGames().first() }, friends = friends),
        dev.forgesworn.skative.notify.OffersSource(db = database, friends = friends),
        dev.forgesworn.skative.notify.VouchesSource(db = database, friends = friends),
        dev.forgesworn.skative.notify.SuggestionsSource(
            incoming = {
                dev.forgesworn.skative.data.OnboardingPreferences(context).enabledSports.first().flatMap { sport ->
                    suggestions.observeIncoming(sport, limit = Int.MAX_VALUE).first()
                }
            },
            friends = friends,
            label = { suggestion ->
                dev.forgesworn.skative.core.ClaimLabel.build(
                    catalogue.catalogue(suggestion.sport),
                    suggestion.trickId,
                    suggestion.contextId,
                    suggestion.modifierIds,
                )
            },
        ),
    )

    private val inboxPoster: dev.forgesworn.skative.notify.AndroidInboxPoster =
        dev.forgesworn.skative.notify.AndroidInboxPoster(context)

    val inboxNotifier: dev.forgesworn.skative.notify.InboxNotifier =
        dev.forgesworn.skative.notify.InboxNotifier(
            sources = inboxSources,
            heldWraps = { me -> database.heldGiftWrapDao().countFor(me) },
            ledger = inboxLedger,
            poster = inboxPoster,
            activePubkey = { signers.activePubkey.value },
            isForeground = { foreground.isForeground },
        )

    /** WorkManager scheduling for it, and the "Back up now" one-off (§35 session 4). */
    val autoBackupScheduler: dev.forgesworn.skative.data.export.AutoBackupScheduler =
        dev.forgesworn.skative.data.export.AutoBackupScheduler(context.applicationContext, storage.owner)

    /**
     * The over-Nostr update check and the download it leads to (§8).
     *
     * Both here rather than in the Settings composable, for the reason
     * [backups] is: they used to be `remember`ed inside a LazyColumn item, so
     * scrolling the Updates section off the screen threw away the answer the
     * relays had given and cancelled a 66 MB download that was a minute from
     * finishing -- and said nothing about either.
     *
     * Not this rider's either: the app being updated is the phone's, so both
     * are held once per process by [SkativeContainer]. Kept here, a login or
     * logout mid-download cancelled it with this container's [appScope], and
     * the install-result receiver told a fresh installer nobody had started.
     */
    val updateChecker: dev.forgesworn.skative.update.UpdateChecker
        get() = SkativeContainer.updateChecker(context)

    val updates: dev.forgesworn.skative.update.ApkInstaller
        get() = SkativeContainer.apkInstaller(context)

    /**
     * Where an update check runs: the process-level scope the updater lives
     * in, not [appScope], so a rider swap mid-check does not cancel it.
     */
    val updateScope: CoroutineScope
        get() = SkativeContainer.updateScope

    /**
     * When this APK was installed.
     *
     * The spot seed reloads once per install or upgrade, and during dogfooding
     * the version code does not move while the seed files do -- so the install
     * time is the only stamp that actually changes on `adb install -r`.
     */
    private val installStamp: Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    /** Starts the long-lived machinery. Called once, from the Application. */
    internal fun retire() {
        signers.onHeldSignTimeout = null
        foreground.onLeftForeground = null
        appScope.cancel()
        connectivity.stop()
        inboxPoster.cancelAll()
    }

    fun startSocial() {
        signers.onHeldSignTimeout = { signetPairing.reconnect() }
        connectivity.start()
        contacts.start()
        // §45: a remembered pairing is the login. Its session is brought back
        // in the background; if My Signet is quiet the rider stays logged in
        // and only `signers.signetReachable` says so -- until the network
        // comes back or the app comes to the front, when it is tried again.
        signetReconnect.nudge()
        signetReconnect.watch(connectivity.online)
        appScope.launch {
            networkSettings.relays.distinctUntilChanged().collect { relayPool.setRelays(it) }
        }
        // The inbox notifications name one rider's friends; logging out or
        // switching rider takes them down (notifications review P3-7).
        appScope.launch { inboxPoster.cancelWhenRiderLeaves(signers.activePubkey) }
        // Re-opened on every change of `activePubkey`, not started once: the
        // gift-wrap subscription is filtered on `#p` = this device's own
        // pubkey (FeedSync.start), and logging in, out, or as somebody else
        // changes that pubkey without restarting the
        // process. `start` closes its old subscriptions first, so this is
        // just re-subscribing under the current identity, the same thing
        // `signetStatus` below already does for the guardian's status record.
        appScope.launch {
            combine(signers.activePubkey, friends.observeFriends()) { owner, people ->
                owner to people.map { it.pubkey }
            }.distinctUntilChanged().collect { runCatching { feed.start(appScope) } }
        }
        // §29a: a fetched tutorial of somebody who is no longer a friend does
        // not stay on the phone. An empty list is as likely My Signet not
        // having answered yet as everyone being gone, and the cache is only a
        // cache, so an empty list clears nothing.
        appScope.launch {
            friends.observeFriends().map { people -> people.mapTo(mutableSetOf()) { it.pubkey } }
                .distinctUntilChanged()
                .collect { current -> if (current.isNotEmpty()) runCatching { tutorialVideos.onFriendsChanged(current) } }
        }
        // Gift wraps that came in while My Signet was quiet are opened the
        // moment it answers -- as the login they were addressed to.
        appScope.launch {
            combine(signers.activePubkey, signers.signetReachable) { pubkey, reachable -> pubkey to reachable }
                .distinctUntilChanged()
                .collect { (pubkey, reachable) -> if (pubkey != null && reachable) runCatching { feed.openHeldWraps() } }
        }
        // The guardian's stage decides whether a segment exists, so it is read
        // with the process rather than with the screen that shows it: a
        // dependant must not see the Everyone segment for the half second
        // before the first relay answers.
        appScope.launch {
            // Not the login alone: re-pairing to another bunker, or the same
            // bunker handing this device to a sibling, can leave the login
            // where it was while making the cached stage somebody else's.
            combine(
                signers.activePubkey,
                signers.signetConnection,
                signers.signInGeneration,
                relayPool.health.map { health -> health.values.any { it == dev.forgesworn.skative.net.RelayHealth.CONNECTED } }.distinctUntilChanged(),
            ) { pubkey, connection, generation, connected ->
                Triple(pubkey to connection?.endpointPubkey, generation, connected)
            }.distinctUntilChanged().collect { _ ->
                // `start` also keeps retrying a first read that no relay answered, until one does or this
                // pairing changes (decisions v0.2 §57).
                runCatching {
                    signetStatus.start(appScope)
                    signetStatus.refreshOnce()
                }
            }
        }
        // §14: a feed that is off is not there. When the gate shuts -- the
        // rider's switch, a guardian's stage, or a change of identity -- the
        // cache of strangers' clips and names goes with it, or "off" would be
        // a rendering decision rather than a real one.
        appScope.launch {
            feedGate.access.collect { access ->
                if (!access.isOpen) runCatching { everyoneFeed.clearCache() }
            }
        }
        appScope.launch { runCatching { spots.ensureSeeded(installStamp, spotPreferences) } }
        // The automatic backup's schedule (§35 session 4) lives in
        // WorkManager, not in DataStore, so a process that starts fresh --
        // the OS reclaimed it, a restore brought the setting back on a phone
        // that had never scheduled it -- has to re-establish the periodic
        // job from what was persisted rather than assume it is still there.
        appScope.launch {
            runCatching {
                if (autoBackupPreferences.enabled.first()) {
                    autoBackupScheduler.schedule(autoBackupPreferences.intervalDays.first())
                } else autoBackupScheduler.cancel()
            }
        }
        // §25d: the inbox check's schedule is WorkManager's, so a fresh process
        // (or a restore that brought the setting back) re-establishes it from
        // what was persisted, as the automatic backup does.
        // Only while somebody is logged in: logged out, the periodic job would
        // cold-start the app every interval for nothing (notifications review
        // P3-10), so it is cancelled on logout and put back on login.
        appScope.launch {
            signers.activePubkey.map { it != null }.distinctUntilChanged().collect { loggedIn ->
                runCatching {
                    if (dev.forgesworn.skative.notify.InboxCheckScheduler.wanted(loggedIn, notificationPreferences.enabled.first())) {
                        inboxScheduler.schedule(
                            notificationPreferences.intervalHours.first(),
                            notificationPreferences.wifiOnly.first(),
                        )
                    } else {
                        inboxScheduler.cancel()
                    }
                }
            }
        }
        // §25d: what the rider saw in the app while it was open is not news
        // once they leave it, so the ledger is brought up to date -- without
        // posting -- the moment the last activity stops.
        val leavingCheck = dev.forgesworn.skative.notify.LeavingCheck(enabled = { notificationPreferences.enabled.first() }, notifier = inboxNotifier)
        foreground.onLeftForeground = {
            appScope.launch { runCatching { leavingCheck.run() } }
        }
        // §17: the sponsorships of everybody this device has a reason to name
        // -- the rider, their friends, and the authors of the clips it holds
        // -- plus the daily read of each claimed brand's own domain.
        appScope.launch {
            runCatching {
                // The evidence first, and the network second. §17's rows are
                // durable and the kind 31000s behind them are what makes them
                // true, so they are read back and re-resolved before a screen
                // can show a badge -- otherwise a sponsorship revoked or
                // expired while the phone was off is displayed until a relay
                // happens to mention that rider again.
                sponsorships.load()
                val known = buildList {
                    signers.activePubkey.value?.let { add(it) }
                    addAll(friends.friends().map { it.pubkey })
                    addAll(
                        database.remoteClaimDao().feedAuthorsForContacts(
                            friendPubkeys = friends.friends().map { it.pubkey },
                            me = signers.activePubkey.value.orEmpty().lowercase(),
                            limit = SPONSORSHIP_AUTHOR_LIMIT,
                        ),
                    )
                }
                sponsorshipSync.start(appScope, known)
                sponsorshipSync.refreshOnce(known)
                sponsorshipSync.refreshWellKnown()
            }
        }
        // §21d: what the venues, the riders and the verifier have said about
        // the coaches this device holds listings for.
        appScope.launch {
            runCatching {
                coachSync.start(appScope)
                coachSync.refreshOnce()
            }
        }
        // The badge, for everybody this device has a reason to know about:
        // the rider, their friends, and the owners of the listings they hold.
        // A no-op while the project key is unset (§13a).
        appScope.launch {
            runCatching {
                val known = buildList {
                    signers.activePubkey.value?.let { add(it) }
                    addAll(friends.friends().map { it.pubkey })
                    addAll(database.spotOwnerDao().allPubkeys())
                }
                supportSync.start(appScope, known)
                supportSync.refreshOnce(known)
            }
        }
        // §38c: a take that leaves To sort starts §25m's clock then.
        trackToSortExits()
        // The files nothing names any more (decisions-v0.2 §7). A clip's three
        // files are written before its row is, so a save that was killed --
        // back tapped mid-trim, the process reaped -- leaves litter no screen
        // will ever mention again. Once per launch, off the main thread, and
        // only files older than the sweep's grace period.
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val clips = database.clipDao().all()
                val knownClipIds = clips.mapTo(mutableSetOf()) { it.id }
                // §25m, and *before* the orphan sweep: a whole-take save that
                // the OS reaped between moving the take into `clips` and
                // writing the row left the rider's only copy of that take
                // looking exactly like litter. The marker beside it says
                // otherwise, and this is where it is read.
                mediaStorage.restoreAdoptedTakes(knownClipIds).forEach { sourceId ->
                    runCatching {
                        scrapbook.setSourceContentUri(
                            sourceId,
                            dev.forgesworn.skative.media.roll.TakeChoice.uriOf(mediaStorage.takeFile(sourceId)),
                        )
                    }
                }
                // §16: a roll whose file the rider deleted from their gallery, and
                // an import nothing was left cut from, are rows standing for
                // nothing -- and the roll ones put a tile on the shelf that will
                // never open. Run *after* the restore above, not concurrently with
                // it: a ROLL source row whose take was already moved into `clips/`
                // (adoption marker present, clip row not yet committed when the
                // process was reaped) must survive long enough for the restore to
                // put the take back, or this sweep deletes the row out from under
                // it and the restored take is invisible on the rolls shelf.
                // §38c, also before anything is swept: a Keep & roll on whose
                // row was never written (the process went between the file and
                // the row) is registered again, into To sort, from the note
                // left beside it.
                recoverQuickKeeps()
                runCatching { scrapbook.removeDeadSources(rollLibrary::stillThere) }
                mediaStorage.sweepOrphans(
                    knownClipIds = knownClipIds,
                    knownSourceIds = database.sourceVideoDao().all().mapTo(mutableSetOf()) { it.id },
                )
                // §29a: a tutorial whose transcode the OS cut short before its
                // row was written. Every login's own rows, not the active one's:
                // `tutorials/` is shared by all of them.
                mediaStorage.sweepTutorials(database.tutorialVideoDao().all().map { it.id to it.filePath })
                // §25m: the takes nothing is cutting from any more. A take is
                // kept while a train is being built from it or a second clip
                // has been cut out of it, and swept a few days after it has
                // done its job -- see TakeSweep, which is the rule.
                // §38c: a quick keep nobody has sorted is the rider's to
                // decide about, not the three-day clock's.
                val swept = mediaStorage.sweepTakes(
                    clipCounts = clips.groupingBy { it.sourceVideoId }.eachCount(),
                    trainSources = (database.trainDao().sourceVideoIds() + database.lineDao().sourceVideoIds()).toSet(),
                    toSortSources = scrapbook.toSortIds(),
                )
                // A row pointing at a file that has just been deleted draws a
                // tile on the shelf that will never open; cleared here, which
                // also lets removeDeadSources retire the row on the next launch
                // if nothing was ever cut from it.
                swept.forEach { sourceId ->
                    runCatching { scrapbook.clearSourceFile(sourceId, mediaStorage.takeFile(sourceId)) }
                }
                // And the staging directory beside them: a restore that the
                // OS killed half way through leaves the whole extracted zip
                // there, secret key included, and nothing else has ever
                // looked at it.
                mediaStorage.sweepAbandonedRestores()
            }
        }
        outbox.start()
    }

    /**
     * Acts on every [QuickKeep] note in `takes` (decisions-v0.2 §38c): a
     * stale one goes, one this process wrote waits for its own write, and a
     * take the rider kept with no row naming it is registered into To sort.
     * One note that will not read or one file that will not register must
     * not stop the rest.
     */
    private suspend fun recoverQuickKeeps() {
        mediaStorage.quickKeepMarkers().forEach { marker ->
            val sourceId = marker.name.removeSuffix(QuickKeep.MARKER_SUFFIX)
            val take = mediaStorage.takeFile(sourceId)
            val note = QuickKeep.read(marker) ?: QuickKeep.Note(QuickKeep.UNKNOWN_ROLL, take.lastModified())
            runCatching {
                val recovery = QuickKeep.recoveryOf(
                    hasRow = database.sourceVideoDao().byId(sourceId) != null,
                    hasTake = take.isFile,
                    noteModifiedAt = marker.lastModified(),
                    processStartedAt = startedAtMillis,
                )
                when (recovery) {
                    QuickKeep.Recovery.DROP -> marker.delete()
                    QuickKeep.Recovery.WAIT -> Unit
                    QuickKeep.Recovery.REGISTER -> {
                        val source = rollLibrary.register(
                            written = RollWriter.Written(
                                uri = Uri.fromFile(take),
                                displayName = take.name,
                                durationMs = 0L,
                                width = 0,
                                height = 0,
                            ),
                            keptAtMillis = note.keptAtMillis,
                            deviceMake = Build.MANUFACTURER,
                            deviceModel = Build.MODEL,
                            origin = SourceOrigin.ROLL,
                            id = sourceId,
                        )
                        scrapbook.saveQuickKeep(source, note.rollId)
                        marker.delete()
                    }
                }
            }.onFailure { failure ->
                Log.w("SkativeContainer", "a quick keep would not register; its note stays", failure)
                // Counted, and let go only when the take will not decode
                // either, on enough launches that it is not one bad moment.
                runCatching {
                    when (QuickKeep.afterFailure(note, takeDecodes = rollLibrary.decodes(take))) {
                        QuickKeep.AfterFailure.DROP -> marker.delete()
                        QuickKeep.AfterFailure.KEEP ->
                            QuickKeep.write(marker, note.copy(failedAttempts = note.failedAttempts + 1))
                    }
                }
            }
        }
    }

    /**
     * Touches the take of every quick keep that leaves To sort while the app
     * is running (§38c, review 2026-09-23), so §25m's few days before the
     * sweep start from when the rider sorted it rather than from when it was
     * kept. The first reading is the baseline: nothing is touched for what
     * was already sorted before this launch.
     */
    private fun trackToSortExits() {
        appScope.launch(Dispatchers.IO) {
            var before: Set<String>? = null
            scrapbook.observeToSort().collect { rows ->
                val now = rows.mapTo(mutableSetOf()) { it.source.id }
                before?.let { previous ->
                    QuickKeep.leftToSort(previous, now).forEach { id ->
                        runCatching {
                            val take = mediaStorage.takeFile(id)
                            if (take.isFile) take.setLastModified(System.currentTimeMillis())
                        }
                    }
                }
                before = now
            }
        }
    }
}

/**
 * As many feed authors as §17's `#p` filter should be asked about.
 *
 * Well inside [Sponsorships.MAX_SUBJECTS], because the rider and their
 * friends go in the same filter and they are the ones who must not be
 * crowded out.
 */
private const val SPONSORSHIP_AUTHOR_LIMIT = 120

object SkativeContainer {
    internal val foreground = dev.forgesworn.skative.notify.ForegroundTracker()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val current = kotlinx.coroutines.flow.MutableStateFlow<AppContainer?>(null)
    internal val accounts = current.asStateFlow()
    private var running = false
    internal lateinit var pairing: dev.forgesworn.skative.identity.SignetPairingCoordinator
        private set

    /** The phone's updater, shared by every rider's container: see [AppContainer.updates]. */
    internal val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var updateChecker: dev.forgesworn.skative.update.UpdateChecker? = null
    private var apkInstaller: dev.forgesworn.skative.update.ApkInstaller? = null

    @Synchronized
    internal fun updateChecker(context: Context): dev.forgesworn.skative.update.UpdateChecker =
        updateChecker ?: dev.forgesworn.skative.update.UpdateChecker.create(context.applicationContext)
            .also { updateChecker = it }

    @Synchronized
    internal fun apkInstaller(context: Context): dev.forgesworn.skative.update.ApkInstaller =
        apkInstaller ?: dev.forgesworn.skative.update.ApkInstaller(context.applicationContext, updateScope)
            .also { apkInstaller = it }

    private fun deviceIdentity(context: Context) = IdentityStore(
        IdentityStore.riderStore(PrefsKeyValueStore(context), PrefsKeyValueStore(context, "skative_login")),
        AndroidKeystoreVault(),
    )

    @Synchronized
    fun get(context: Context): AppContainer {
        current.value?.let { return it }
        val app = context.applicationContext
        val login = deviceIdentity(app)
        val owner = login.loggedInPubkey()?.takeIf { RiderStorage.validOwner(it) }
        if (owner == null && login.loggedInPubkey() != null) login.forgetSignet()
        val initial = AppContainer(RiderStorage(app, owner))
        pairing = dev.forgesworn.skative.identity.SignetPairingCoordinator(
            scope = sessionScope,
            signers = initial.signers,
            currentProvider = { checkNotNull(current.value).signers },
            transportFactory = { url -> OkHttpRelayTransport(url) },
            onDrop = { Log.w("SignetPairing", "discarded a pairing response: $it") },
            onPaired = ::paired,
        )
        current.value = initial
        return initial
    }

    @Synchronized
    internal fun start(context: Context) {
        if (running) return
        val initial = get(context)
        running = true
        initial.startSocial()
    }

    @Synchronized
    internal fun paired(remote: dev.forgesworn.skative.protocol.Signer, uri: String, endpoint: String?, name: String?) {
        val old = checkNotNull(current.value)
        if (old.storage.owner == remote.pubkeyHex.lowercase()) {
            old.signers.useSignet(remote, uri, endpoint, name)
            return
        }
        val app = old.storage.applicationContext
        val storage = RiderStorage(app, remote.pubkeyHex)
        old.signers.disconnect()
        deviceIdentity(app).rememberSignet(uri, remote.pubkeyHex, endpoint, name)
        val next = AppContainer(storage)
        check(next.signers.attachSession(remote))
        replace(old, next)
    }

    @Synchronized
    fun logOut(expected: AppContainer) {
        if (current.value !== expected || expected.storage.owner == null) return
        expected.signers.disconnect()
        replace(expected, AppContainer(RiderStorage(expected.storage.applicationContext, null)))
    }

    private fun replace(old: AppContainer, next: AppContainer) {
        if (old.storage.owner == null && next.storage.owner != null) {
            old.loginGate.handOffTo(next.loginGate)?.let { next.loginNavigation.request(it) }
        }
        old.retire()
        current.value = next
        if (running) next.startSocial()
        sessionScope.launch {
            old.relayPool.close()
        }
    }
}
