package dev.forgesworn.skative.ui.nav

/** Top-level routes. Onboarding is a gate, not a bottom-nav destination. */
object SkativeDestinations {
    const val BAG = "bag"

    /** The social feed (navigation overhaul §5): friends' clips, and Everyone when the gate is open. */
    const val FEED = "feed"
    const val TIMELINE = "timeline"
    const val SPOTS = "spots"
    const val FRIENDS = "friends"
    const val SETTINGS = "settings"
    const val SEARCH = "search"
    const val IDENTITY = "identity"
    const val SCAN_FRIEND = "scan_friend"

    /** Value for value (decisions-v0.2 §13a). Reachable from Settings and from a claimed listing. */
    const val SUPPORT = "support"

    const val SPORT_ARG = "sport"
    const val CLAIM_ARG = "claimId"
    const val TRICK_ARG = "trickId"
    const val PUBKEY_ARG = "pubkey"
    const val PAYLOAD_ARG = "payload"
    const val SPOT_ARG = "spotId"
    const val TRAIN_ARG = "trainId"
    const val LINE_ARG = "lineId"
    const val EVENT_ARG = "eventAddress"
    const val CONTEXT_ARG = "contextId"

    /**
     * The rolling camera (decisions-v0.2 §16). The sport is optional in the
     * route (a deep link or an old back stack entry might have none) but
     * every in-app launch site passes the tab the rider had open, so "Tag
     * now" tags into the sport the roll was actually taken from instead of
     * guessing again from scratch (§35 review).
     */
    const val ROLL = "roll?$SPORT_ARG={$SPORT_ARG}"

    /** Which roll To sort opens on; absent for every unsorted take (§38b). */
    const val ROLL_ID_ARG = "rollId"

    /**
     * To sort (decisions-v0.2 §38b): the takes kept with Keep & roll on.
     * The sport is what the tagging flow it leads into tags as.
     */
    const val TO_SORT = "to_sort/{$SPORT_ARG}?$ROLL_ID_ARG={$ROLL_ID_ARG}"

    /** One game of SKATE by post (decisions-v0.2 §19). */
    const val GAME_ARG = "gameId"

    /** A kept roll, handed to the add-clip flow already picked (§16). */
    const val SOURCE_ARG = "source"

    /**
     * The spot is optional: "Add a clip here" arrives with one, the Bag's
     * button does not. So is the source: "Tag now" on a kept roll arrives with
     * the video already chosen (§16). So is the trick (and its context): the
     * trick page's "Add a clip of this" and its "next variant" chips arrive
     * with the tag step pre-filled (§35 review).
     */
    const val ADD_CLIP =
        "add_clip/{$SPORT_ARG}?$SPOT_ARG={$SPOT_ARG}&$SOURCE_ARG={$SOURCE_ARG}&$TRICK_ARG={$TRICK_ARG}&$CONTEXT_ARG={$CONTEXT_ARG}"

    /** Tagging a train: one clip, several riders (decisions-v0.2 §15). */
    const val ADD_TRAIN = "add_train/{$SPORT_ARG}?$SPOT_ARG={$SPOT_ARG}"

    /** One train, by its local id. */
    const val TRAIN = "train/{$TRAIN_ARG}"

    /** Tagging a line: the same rider, several tricks, one take (decisions-v0.2 §25o). */
    const val ADD_LINE = "add_line/{$SPORT_ARG}"

    /** One line, by its local id. */
    const val LINE = "line/{$LINE_ARG}"

    /** One game of SKATE, by its id (§19). */
    const val GAME = "game/{$GAME_ARG}"

    /**
     * §19's live move: the roll recorder in one-take mode, opened on the game
     * whose turn it is. A route of its own rather than a mode flag on [ROLL],
     * because the two screens share a camera and share nothing else -- no
     * window presets, no Keep, and leaving abandons the take.
     */
    const val LIVE_MOVE = "live_move/{$GAME_ARG}"
    const val SPOT = "spot/{$SPOT_ARG}"
    const val SPOT_EDIT = "spot_edit/{$SPOT_ARG}"
    const val SPOT_NEW = "spot_new"
    const val SPOT_CLAIM = "spot_claim/{$SPOT_ARG}"

    /** One calendar event, by its `31922:<pubkey>:<d>` coordinate (§13). */
    const val EVENT = "event/{$EVENT_ARG}"

    /** Announcing one. The spot is optional: the Events tab's button has none. */
    const val EVENT_NEW = "event_new?$SPOT_ARG={$SPOT_ARG}"

    /** Editing the rider's own event, by its address. Logged in only, like every route not on the logged-out list. */
    const val EVENT_EDIT = "event_edit/{$EVENT_ARG}"

    /** Set on the event's back stack entry when the edit form has just saved, so the detail can say so. */
    const val EVENT_EDITED_KEY = "event_edited"
    /**
     * The player, on a deck (decisions-v0.2 §20b).
     *
     * A descriptor, never a list: a route argument outlives the process in the
     * back stack, and a list of claim ids in one would be stale the moment a
     * clip is deleted. The kind and the key say which pile, the start says
     * which clip was tapped, and `PlayerViewModel` resolves the rest from the
     * scrapbook every time it opens.
     */
    const val DECK_KIND_ARG = "deckKind"
    const val DECK_KEY_ARG = "deckKey"
    const val START_ARG = "start"
    /** The row that was tapped (navigation overhaul §2); absent on an origin with one row and on old routes. */
    const val SHELF_ARG = "shelf"
    const val PLAYER = "player/{$DECK_KIND_ARG}/{$DECK_KEY_ARG}?$START_ARG={$START_ARG}&$SHELF_ARG={$SHELF_ARG}"

    /**
     * 0.4.3's player pattern, byte for byte, still registered (navigation
     * overhaul review, P2-4).
     *
     * Navigation names a destination by its pattern's hash, and a saved back
     * stack names its entries by that id. Adding `shelf` to [PLAYER] changed
     * the id, so a stack saved by 0.4.3 with a player in it -- any tab's --
     * would find no such destination on restore and crash. Kept as a second
     * destination that draws the same player, with no row. Never change it.
     */
    const val PLAYER_V043 = "player/{$DECK_KIND_ARG}/{$DECK_KEY_ARG}?$START_ARG={$START_ARG}"

    /**
     * Both, as the graph registers them. A route without a shelf matches
     * both patterns equally and lands on either; they draw the same player.
     */
    val PLAYER_ROUTES: List<String> = listOf(PLAYER, PLAYER_V043)
    const val TRICK = "trick/{$SPORT_ARG}/{$TRICK_ARG}"

    /** The in-app tutorial player (§32c). The argument is a canonical YouTube URL, cleaned again on arrival. */
    const val TUTORIAL_URL_ARG = "url"
    const val TUTORIAL_PLAYER = "tutorial/{$TUTORIAL_URL_ARG}"
    /**
     * An uploaded tutorial's player (§29a). [TUTORIAL_FROM_ARG] is the friend who shared it; absent for the
     * rider's own upload, because an empty path segment does not route.
     */
    const val TUTORIAL_ID_ARG = "tutorialId"
    const val TUTORIAL_FROM_ARG = "from"
    const val TUTORIAL_DOWNLOAD_ARG = "download"
    const val TUTORIAL_VIDEO = "tutorial_video/{$TUTORIAL_ID_ARG}?$TUTORIAL_FROM_ARG={$TUTORIAL_FROM_ARG}&$TUTORIAL_DOWNLOAD_ARG={$TUTORIAL_DOWNLOAD_ARG}"

    /** Uploading a video as a tutorial for one trick (§29a); the trick is fixed by the page it starts from. */
    const val ADD_TUTORIAL = "add_tutorial/{$SPORT_ARG}/{$TRICK_ARG}"

    /** Every trick of a sport and where the rider is at on it (§41). */
    const val TRICKS = "tricks/{$SPORT_ARG}"
    /** The part editor for a sport (§37a.1), logged in only. */
    const val PART = "part/{$SPORT_ARG}"
    const val PARTS = "parts/{$SPORT_ARG}"
    const val PART_ID_ARG = "partId"
    const val SAVED_PART = "saved_part/{$PART_ID_ARG}"
    /**
     * A friend's page. [CHALLENGE_ARG], when present, is a sport id: the page
     * opens its challenge dialog in that sport (a friend's suggestion's "Make
     * it a game" sends the rider here).
     */
    const val CHALLENGE_ARG = "challenge"
    const val FRIEND = "friend/{$PUBKEY_ARG}?$CHALLENGE_ARG={$CHALLENGE_ARG}"
    const val WITNESS_PICKER = "witness/{$PUBKEY_ARG}"
    const val WITNESS_CLAIM = "witness_claim/{$PAYLOAD_ARG}"

    fun addClip(
        sportId: String,
        spotId: String? = null,
        sourceVideoId: String? = null,
        trickId: String? = null,
        contextId: String? = null,
    ): String {
        val query = listOfNotNull(
            spotId?.let { "$SPOT_ARG=" + encode(it) },
            sourceVideoId?.let { "$SOURCE_ARG=" + encode(it) },
            trickId?.let { "$TRICK_ARG=" + encode(it) },
            contextId?.let { "$CONTEXT_ARG=" + encode(it) },
        )
        return "add_clip/$sportId" + if (query.isEmpty()) "" else "?" + query.joinToString("&")
    }

    fun toSort(sportId: String, rollId: String? = null): String =
        "to_sort/" + encode(sportId) + (rollId?.let { "?$ROLL_ID_ARG=" + encode(it) } ?: "")

    fun roll(sportId: String? = null): String =
        "roll" + (sportId?.let { "?$SPORT_ARG=" + encode(it) } ?: "")

    fun addTrain(sportId: String, spotId: String? = null): String =
        "add_train/$sportId" + (spotId?.let { "?$SPOT_ARG=" + encode(it) } ?: "")

    fun train(trainId: String): String = "train/" + encode(trainId)

    fun addLine(sportId: String): String = "add_line/" + encode(sportId)

    fun line(lineId: String): String = "line/" + encode(lineId)

    fun game(gameId: String): String = "game/" + encode(gameId)

    fun liveMove(gameId: String): String = "live_move/" + encode(gameId)

    /** A seeded spot id is `osm:way:123456`, and a colon is not a path segment. */
    fun spot(spotId: String): String = "spot/" + encode(spotId)

    fun spotEdit(spotId: String): String = "spot_edit/" + encode(spotId)

    fun spotClaim(spotId: String): String = "spot_claim/" + encode(spotId)

    /** An event address carries colons, which a path segment will not take. */
    fun event(address: String): String = "event/" + encode(address)

    fun eventEdit(address: String): String = "event_edit/" + encode(address)

    fun newEvent(spotId: String? = null): String =
        "event_new" + (spotId?.let { "?$SPOT_ARG=" + encode(it) } ?: "")

    /**
     * Percent-encodes one nav argument.
     *
     * [android.net.Uri.encode], not [java.net.URLEncoder]. URLEncoder does
     * HTML *form* encoding, which writes a space as '+', while Navigation
     * reads an argument back with [android.net.Uri.decode], which turns "%20"
     * into a space and leaves a '+' exactly where it is. So a trick called
     * "Backside Boardslide" went into a route and came out of the witness
     * screen as "Backside+Boardslide" -- and the same for every spot, event
     * and brand name with a space in it.
     */
    private fun encode(value: String): String = android.net.Uri.encode(value)

    /**
     * The player on a deck. Keys carry colons and spaces, so both are encoded.
     * [shelf] (navigation overhaul §2) is added only when there is one, so
     * every route built before rows is the same string it always was.
     */
    fun player(kind: String, key: String, startId: String, shelf: String? = null): String =
        "player/" + encode(kind) + "/" + encode(key) + "?$START_ARG=" + encode(startId) +
            shelf?.let { "&$SHELF_ARG=" + encode(it) }.orEmpty()

    fun trick(sportId: String, trickId: String): String = "trick/" + encode(sportId) + "/" + encode(trickId)

    fun tutorialPlayer(url: String): String = "tutorial/" + encode(url)

    fun tutorialVideo(from: String?, id: String, downloadHash: String? = null): String {
        val query = listOfNotNull(
            from?.let { "$TUTORIAL_FROM_ARG=" + encode(it) },
            downloadHash?.takeIf { from != null }?.let { "$TUTORIAL_DOWNLOAD_ARG=" + encode(it) },
        ).joinToString("&")
        return "tutorial_video/" + encode(id) + query.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
    }

    fun addTutorial(sportId: String, trickId: String): String = "add_tutorial/" + encode(sportId) + "/" + encode(trickId)

    fun tricks(sportId: String): String = "tricks/" + encode(sportId)

    fun part(sportId: String): String = "part/" + encode(sportId)
    fun parts(sportId: String): String = "parts/" + encode(sportId)
    fun savedPart(id: String): String = "saved_part/" + encode(id)

    fun friend(pubkey: String, challengeSportId: String? = null): String =
        "friend/" + encode(pubkey) + (challengeSportId?.let { "?$CHALLENGE_ARG=" + encode(it) } ?: "")

    fun witnessPicker(pubkey: String): String = "witness/" + encode(pubkey)

    /** The scanned `skative-claim:v1:` payload is JSON, so it has to be encoded whole. */
    fun witnessClaim(payload: String): String =
        "witness_claim/" + encode(payload)
}

data class BottomNavItem(
    val route: String,
    val label: String,
)

/**
 * The bottom bar (navigation overhaul §5): the rider's own bag first, the
 * social feed a close second. Settings is not a tab: it is the gear at the
 * right end of every top-level screen's header (decisions §55).
 */
val BottomNavItems = listOf(
    BottomNavItem(SkativeDestinations.BAG, "Bag"),
    BottomNavItem(SkativeDestinations.FEED, "Feed"),
    BottomNavItem(SkativeDestinations.TIMELINE, "Timeline"),
    BottomNavItem(SkativeDestinations.SPOTS, "Spots"),
    BottomNavItem(SkativeDestinations.FRIENDS, "Friends"),
)

/**
 * Tabs that are the rider's own, gated at the tap rather than left to render
 * empty (login-gate plan, part C decisions): a logged-out tap opens the login
 * sheet and carries on into the tab. Spots is the logged-out landing, and
 * Settings stays open from its gear there.
 */
val GatedTabs: Set<String> = setOf(
    SkativeDestinations.BAG,
    SkativeDestinations.FEED,
    SkativeDestinations.TIMELINE,
    SkativeDestinations.FRIENDS,
)
