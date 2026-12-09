package dev.forgesworn.skative.core

import kotlinx.serialization.Serializable

/**
 * The local scrapbook domain model (decisions-v0.2 §3). Pure data: no Android
 * types, no persistence concerns, so a future iOS port can reuse it via KMP.
 */

/**
 * A video the rider imported from the camera roll. The file itself is never
 * copied — only its hash and metadata are kept, so the record survives the
 * source being deleted.
 */
@Serializable
data class SourceVideo(
    val id: String,
    val sha256: String,
    val capturedAt: Long? = null,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val contentUri: String? = null,
    /** Where the video came from: [SourceOrigin]. */
    val origin: String = SourceOrigin.IMPORT,
)

/**
 * How a [SourceVideo] arrived. A string rather than an enum so a build that
 * has never heard of a future origin still reads the row rather than throwing
 * on it -- the same reason the rest of the model stores its enums as tokens.
 */
object SourceOrigin {
    /** Picked out of the camera roll with the photo picker. */
    const val IMPORT = "import"

    /** Kept off the roll recorder's ring buffer (decisions-v0.2 §16). */
    const val ROLL = "roll"

    /**
     * One take of a game of SKATE's live move, sent the moment it stopped
     * (decisions-v0.2 §19).
     *
     * The same camera and the same ring as [ROLL] -- what makes it a
     * different origin is that nobody chose it out of anything afterwards:
     * the rider pressed Record with a trick already named on the screen, and
     * what came out went to the opponent without a picker in between. §19
     * asks the claim's source video to say so, and this is where it says it.
     */
    const val LIVE = "live"
}

/**
 * A trimmed clip written into the app's own storage, together with the frame
 * and square crop chosen for its sticker. Many clips can derive from one
 * source video (lines, long session recordings).
 */
@Serializable
data class Clip(
    val id: String,
    val sourceVideoId: String,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val filePath: String,
    val thumbnailPath: String,
    val stickerFrameMs: Long,
    /** Left edge of the square sticker crop, as a fraction of the frame width. */
    val stickerCropX: Float,
    /** Top edge of the square sticker crop, as a fraction of the frame height. */
    val stickerCropY: Float,
    /** Side of the square sticker crop, as a fraction of the frame's shorter side. */
    val stickerCropSize: Float,
    /** sha256 of the trimmed file, which is what a published claim references. */
    val sha256: String,
    val createdAt: Long,
    /**
     * The trimmed file's own pixel size, when something has measured it.
     *
     * Null rather than the source video's numbers: a clip is a re-encode and
     * need not share them, and a NIP-71 `dim` taken from the wrong one is what
     * makes another client letterbox the clip.
     */
    val width: Int? = null,
    val height: Int? = null,
    /**
     * The quarter turn the rider put on this clip, clockwise, when the file's
     * own rotation metadata was wrong.
     *
     * Already baked into [filePath] -- the trimmer turns the frames on the way
     * out -- and kept here so a re-cut and a re-extracted sticker agree with
     * the file that was written. Null is every clip made before there was a
     * button, and reads as upright.
     */
    val rotation: Int? = null,
    /**
     * Where the claimed range starts inside [filePath], when the file holds
     * more than the claim (§42): an accepted train offer keeps the whole train
     * and the rider's segment is the claim. Null for every other clip, whose
     * file *is* the trimmed range.
     */
    val fileStartMs: Long? = null,
    /**
     * The train's chapters, when this clip is a whole train (§42): who is on
     * screen when, in the file's own time. Opaque here -- written and read by
     * `dev.forgesworn.skative.protocol.TrainChapters` -- and null for any
     * other clip.
     */
    val chapters: String? = null,
    /**
     * The sha256 of the whole-train blob an accepted §42 offer delivered, for
     * a clip whose file is that train. A share of the claim onwards cuts the
     * rider's range out and names this as its `source`, so the filmer's vouch
     * -- bound to the claim with this blob as its clip -- keeps counting.
     * Null for every other clip.
     */
    val sourceBlobSha256: String? = null,
) {
    val durationMs: Long get() = trimEndMs - trimStartMs

    /** Where in [filePath] the claimed range starts: 0 unless the file is longer than the claim. */
    val rangeStartInFileMs: Long get() = fileStartMs ?: 0

    /** Where in [filePath] the claimed range ends. */
    val rangeEndInFileMs: Long get() = rangeStartInFileMs + durationMs
}

/** A skate session: one local date, optionally at a spot. Clips group into it automatically. */
@Serializable
data class Session(
    val id: String,
    /** ISO-8601 local date, `YYYY-MM-DD`. */
    val date: String,
    val spotId: String? = null,
    val spotName: String? = null,
    val createdAt: Long,
)

/**
 * A place to skate: a park, a plaza, a bank behind a supermarket
 * (decisions-v0.2 §12).
 *
 * A spot is deliberately not blurred the way a claim is. §4's precision cap of
 * 5 is about where a *rider* was; a skatepark is a public place, and a
 * directory nobody can navigate to is not a directory. So [geohash] is held at
 * precision 8 (about twenty metres) and [latitude]/[longitude] are kept when
 * they are known, which is what "Open in maps" and the OpenStreetMap note link
 * need. [ClaimMapping] still truncates to 5 before anything is published on a
 * claim.
 *
 * [kind], [surface], [access], [status] and [source] are strings rather than
 * enums on purpose: a record can arrive from a stranger's client with a value
 * this build has never heard of, and showing "wormhole" is better than
 * dropping the spot. [SpotVocabulary] holds the values the app itself offers.
 */
/**
 * One price on the door of an indoor park (decisions-v0.2 §12).
 *
 * The amount is a string because it is a printed price rather than
 * arithmetic: "8.00" is what the sign says, and a record that arrives saying
 * "8.50" should come back out saying "8.50" rather than 8.5.
 */
@Serializable
data class SpotPrice(
    val label: String,
    val amount: String,
    val currency: String = "GBP",
    val note: String? = null,
)

/**
 * One repeating slot in a park's week: the scooter night, the BMX-only hour,
 * the beginners' session (decisions-v0.2 §12).
 *
 * [weekday] is ISO -- 1 is Monday, 7 is Sunday -- which is what
 * `java.time.DayOfWeek.getValue()` gives, so nothing has to guess where the
 * week starts. [start] and [end] are 24-hour `HH:MM` in the park's own local
 * time; a park does not keep its timetable in UTC and neither does this.
 */
@Serializable
data class SpotSession(
    val title: String = "",
    /** Which sports the slot is for. Empty means everyone. */
    val sports: List<String> = emptyList(),
    /** 1 = Monday … 7 = Sunday. */
    val weekday: Int,
    val start: String,
    val end: String,
    val note: String? = null,
    val price: String? = null,
)

@Serializable
data class Spot(
    val id: String,
    val name: String,
    val geohash: String? = null,
    /** How many characters of [geohash] are meaningful. Derived unless a caller says otherwise. */
    val precision: Int = geohash?.length ?: 0,
    /** park | indoor | street | pump-track | bowl | diy | classic | shop | builder | supplier | brand | coach. */
    val kind: String = SpotVocabulary.KIND_PARK,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** skate, scooter, bmx. */
    val sports: List<String> = emptyList(),
    /** bowl, mini-ramp, vert, street, rails, ledges, stairs, flat, pump-track, foam-pit. */
    val features: List<String> = emptyList(),
    /** concrete | wood | tarmac | metal | mixed. */
    val surface: String? = null,
    val areaM2: Int? = null,
    val indoor: Boolean? = null,
    val lit: Boolean? = null,
    /** free | paid | private. */
    val access: String? = null,
    val hours: String? = null,
    /**
     * The IANA zone the spot's own clock runs on, when it says.
     *
     * `hours` is OSM `opening_hours`, which has no zone in it -- a sign on a
     * gate does not need one -- so something has to supply it, and it must not
     * be the *rider's* device: a rider on holiday, or an emigrant looking up
     * the park they grew up at, would be told a park is open when it shut an
     * hour ago. §12's seed is GB, so [SpotZone] falls back to Europe/London;
     * this is how a spot outside it says otherwise.
     */
    val tz: String? = null,
    val website: String? = null,
    val description: String? = null,
    /** Blossom URLs of photos of the spot, uploaded in the clear: a park is public. */
    val photos: List<String> = emptyList(),
    /** open | closed | unknown. */
    val status: String = SpotVocabulary.STATUS_UNKNOWN,
    /** osm | user | classic: what the attribution hangs on. */
    val source: String = SpotVocabulary.SOURCE_USER,
    /** `osm:way:123456` and the like, so a correction can be sent back upstream. */
    val sourceRef: String? = null,
    /** What it costs to get in, for the indoor parks that charge (§12). */
    val prices: List<SpotPrice> = emptyList(),
    /** The weekly timetable, for the parks that run sessions (§12). */
    val sessions: List<SpotSession> = emptyList(),
    /** An ICS feed of one-off sessions the weekly timetable does not carry. */
    val calendarUrl: String? = null,
    val phone: String? = null,
    /** What a shop stocks. Free text: the names §17's picker could not match. */
    val brands: String? = null,
    /**
     * The brand listings this shop stocks: spot ids of `brand` records
     * (decisions-v0.2 §17, repeatable `carries`).
     *
     * Stored on the shop and nowhere else, exactly as [builtBy] is stored on
     * the park -- [SpotBrands.stockedBy] derives the brand's side. [brands]
     * stays beside it for the names a picker could not match to a listing.
     */
    val carries: List<String> = emptyList(),
    /** A business with no door to walk through. False for a directory entry with a geohash. */
    val onlineOnly: Boolean? = null,
    /**
     * The businesses that designed or built this park: spot ids of `builder`
     * or `supplier` records (decisions-v0.2 §13, repeatable `built_by`).
     *
     * The link is stored here and nowhere else. A builder's own listing does
     * not keep the reverse list -- [SpotBuilders.builtParks] derives it -- so
     * there is only ever one place for the two sides to disagree, and there
     * is not one.
     */
    val builtBy: List<String> = emptyList(),
    /** The year the park opened, when anybody has said (§13's `built_year`). */
    val builtYear: Int? = null,
    /**
     * How a coach teaches: `1to1`, `group` (decisions-v0.2 §21a).
     *
     * Empty on everything that is not a coach, and free text rather than an
     * enum for the reason [kind] is: a listing off a relay may say something
     * this build has never heard of, and it is still a listing.
     */
    val formats: List<String> = emptyList(),
    /** How many riders a group session needs before it runs (§21a). */
    val minRiders: Int? = null,
    /** The age groups a coach takes, in their own words (§21a). */
    val ages: List<String> = emptyList(),
    /**
     * The spot ids a coach covers (§21a's repeatable `spot`).
     *
     * A roaming coach with no base says where they work with [geohash] at
     * precision 4 instead -- a county-sized cell -- so this being empty is not
     * "nowhere", it is "ask the area".
     */
    val covers: List<String> = emptyList(),
    /** Seconds since the epoch, as the winning kind 30581 was created. */
    val updatedAt: Long = 0,
    /** The pubkey of whoever last edited it, or null for a seeded row nobody has touched. */
    val updatedBy: String? = null,
) {
    /** A spot the app seeded from OpenStreetMap, which is the only kind with an OSM note to file. */
    val isSeeded: Boolean get() = source == SpotVocabulary.SOURCE_OSM || source == SpotVocabulary.SOURCE_CLASSIC

    /** The coordinates, from the file if it had them and from the geohash if it did not. */
    fun coordinates(): Pair<Double, Double>? {
        val lat = latitude
        val lon = longitude
        if (lat != null && lon != null) return lat to lon
        val decoded = geohash?.let { Geohash.decode(it) } ?: return null
        return decoded.latitude to decoded.longitude
    }
}

/** MVP sharing tiers (decisions-v0.2 §2). Every new claim starts PRIVATE. */
@Serializable
enum class Visibility {
    PRIVATE,
    FRIENDS,
    PUBLIC,
}

/**
 * Whether the rider rolled away or not (decisions-v0.2 §20a, §30).
 *
 * Four outcomes now. A **bail** is stepping off before commitment; a **fail**
 * is committing and not landing -- the slam, the missed catch; a **sketchy**
 * is committed and rode away, but not the full trick -- the owner's own
 * "almost". The distinction is the rider's own, and it is the only one they
 * asked for.
 *
 * [BAIL], [FAIL] and [SKETCHY] all count towards *attempting* and none counts
 * towards landed or in-the-bag, so every rule that decides what a rider can
 * do asks `== LANDED` rather than `!= BAIL`: a new outcome must never be able
 * to sneak into the bag by not being the one that was excluded.
 */
@Serializable
enum class Outcome {
    LANDED,
    BAIL,
    FAIL,
    SKETCHY,
    ;

    /** Whether this is one of the three "not landed, but worth keeping" outcomes. */
    val isAttempt: Boolean get() = this != LANDED

    /**
     * Whether this is one of "Fails & Bails" section's two outcomes (§30).
     *
     * Narrower than [isAttempt]: [SKETCHY] is also an attempt, but it keeps a
     * section of its own rather than folding into "Fails & Bails", so a rule
     * that means specifically that chip asks this rather than `!= LANDED`.
     */
    val isFailOrBail: Boolean get() = this == BAIL || this == FAIL
}

/**
 * The rider's record that they did a trick, on a context, with modifiers, on a
 * clip. Carries the three timestamps decided in §2: when it was performed,
 * when it was claimed locally, and when (if ever) it was published.
 */
@Serializable
data class Claim(
    val id: String,
    val sport: Sport,
    val trickId: String,
    val contextId: String,
    val modifierIds: List<String> = emptyList(),
    /** Human-readable rendering, computed by [ClaimLabel] and published alongside the ids. */
    val label: String,
    val clipId: String,
    val sessionId: String,
    val performedAt: Long,
    val claimedAt: Long,
    val publishedAt: Long? = null,
    val visibility: Visibility = Visibility.PRIVATE,
    val spotId: String? = null,
    val filmedByPubkey: String? = null,
    val caption: String? = null,
    val outcome: Outcome = Outcome.LANDED,
    /**
     * The local date of [performedAt], `YYYY-MM-DD`, as the rider's own clock
     * read it when the claim was made (§4, §6). Kept rather than derived
     * because it is the wire's `performed` tag and so inside the content hash
     * every vouch binds to: worked out afresh from [performedAt] it moved with
     * the phone's time zone, and a rider who flew home orphaned every vouch on
     * a late-evening clip. Null until the row is first written, which fills it.
     */
    val performedDate: String? = null,
    /**
     * The rider's per-claim opt-in to publish the exact spot on a *Public*
     * claim ("Show which park this was at"). Default off: §4's default is a
     * 5 km geohash and nothing more precise without a deliberate choice.
     * Friends-tier claims carry the spot regardless of this flag -- they are
     * delivered encrypted to trusted friends only, so the tier itself is the
     * opt-in.
     */
    val showSpotPublicly: Boolean = false,
    /**
     * The sharer's own "Not for under-18s" (report abuse v1a, decision 9). It
     * goes out as a `content-warning` = `u18` tag on the claim and its video,
     * and a dependant's feed treats a tagged clip as a tier B flag.
     */
    val notForU18: Boolean = false,
    /** Opt-in to one Public kind 1 note (§56). */
    val postToNostrFeed: Boolean = false,
    /**
     * The train this claim was cut from, when it came out of one
     * (decisions-v0.2 §15).
     *
     * Set on the filmer's own segments as they are saved, and on a rider's
     * claim only if they made the train themselves -- a rider who accepted a
     * clip offer is not a party to the filmer's train and does not get its id.
     */
    val trainId: String? = null,
    /**
     * The [dev.forgesworn.skative.protocol.ClipOffer] this claim came from,
     * for a claim made by accepting one.
     *
     * Kept so the acceptance that goes back to the filmer can name the offer
     * it answers, and so a second delivery of the same offer is recognised as
     * one already taken rather than shown again in the inbox.
     */
    val offerId: String? = null,
    /**
     * The line this claim is one trick of (decisions-v0.2 §25o), when it came
     * out of one. A line's tricks are ordinary claims; this is how the clip
     * sheet finds its way back to the take they were cut from.
     */
    val lineId: String? = null,
    /**
     * The brands the rider tagged on the tag step (decisions-v0.2 §17).
     *
     * "Whose board is in this clip", which is the rider's own word and needs
     * nobody's corroboration -- and is a different statement from "rides
     * for", which needs a brand's. The two are drawn differently wherever
     * both appear.
     */
    val brandIds: List<String> = emptyList(),
) {
    val variantKey: TrickVariantKey
        get() = TrickVariantKey.of(sport, trickId, contextId, modifierIds)
}

/**
 * Identity of a trick variant: a trick, on a context, with a canonical set of
 * modifiers. Progression state is tracked per variant (§3). Build one with
 * [of] so the modifier list is always deduplicated and sorted.
 */
@Serializable
data class TrickVariantKey(
    val sport: Sport,
    val trickId: String,
    val contextId: String,
    val modifierIds: List<String> = emptyList(),
) {
    init {
        require(modifierIds == modifierIds.distinct().sorted()) {
            "modifierIds must be deduplicated and sorted; use TrickVariantKey.of()"
        }
    }

    companion object {
        fun of(
            sport: Sport,
            trickId: String,
            contextId: String,
            modifierIds: List<String> = emptyList(),
        ): TrickVariantKey = TrickVariantKey(sport, trickId, contextId, modifierIds.distinct().sorted())
    }
}
