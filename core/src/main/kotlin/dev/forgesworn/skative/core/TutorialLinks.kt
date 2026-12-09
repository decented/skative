package dev.forgesworn.skative.core

/** One saved YouTube link tagged to a variant, as the trick page lists it (§41, §32). */
data class SavedTutorial(
    val id: String,
    /** The canonical URL. */
    val url: String,
    val kind: LinkKind,
    val title: String,
    val contextId: String,
    val modifierIds: List<String>,
    /** The friend who shared it, or null for the rider's own save. */
    val fromPubkey: String?,
    /** Seconds. */
    val savedAt: Long,
    /** Own saves only: whether the rider shares it with their friends. */
    val shared: Boolean = false,
)

/** Friends' saves of one video or playlist, shown as one row. */
data class TutorialGroup(
    val url: String,
    val kind: LinkKind,
    val title: String,
    /** The friends who saved it, newest save first, each once. */
    val savers: List<String>,
    val newestAt: Long,
)

/**
 * One tutorial video uploaded inside Skative, as the trick page lists it
 * (§29a, §35 session 14). Pure: the app maps its stored row to this.
 */
data class UploadedTutorial(
    /** `30596:<author>:<d>`, the tutorial's only key. For an own upload, built from the rider's own pubkey. */
    val address: String,
    val title: String,
    /** The friend who shared it, or null for the rider's own upload. */
    val fromPubkey: String?,
    /** Seconds. */
    val createdAt: Long,
    val durationMs: Long,
    val sport: String = "",
    val trickId: String = "",
    val contextId: String = "",
    val modifierIds: List<String> = emptyList(),
    /** Own uploads only: whether the rider shares it with their friends. */
    val shared: Boolean = false,
)

/** What the "Tutorial" chip opens: an uploaded video or a YouTube link. */
sealed interface FirstTutorial {
    data class Upload(val tutorial: UploadedTutorial) : FirstTutorial
    data class Link(val url: String) : FirstTutorial
}

/**
 * The trick page's Tutorials section, in §32a's order: [ownUploads], then the
 * rider's own YouTube saves ([own]), then [friendUploads], then friends'
 * YouTube saves ([friends]).
 */
data class TutorialSections(
    val own: List<SavedTutorial>,
    val friends: List<TutorialGroup>,
    val ownUploads: List<UploadedTutorial> = emptyList(),
    val friendUploads: List<UploadedTutorial> = emptyList(),
) {
    val isEmpty: Boolean get() = own.isEmpty() && friends.isEmpty() && ownUploads.isEmpty() && friendUploads.isEmpty()

    /**
     * What the "Tutorial" chip opens, by the section order: the rider's newest
     * upload, else their newest YouTube save, else a friend's newest upload,
     * else the friends' most-saved link.
     */
    val firstTutorial: FirstTutorial? get() =
        ownUploads.firstOrNull()?.let { FirstTutorial.Upload(it) }
            ?: own.firstOrNull()?.let { FirstTutorial.Link(it.url) }
            ?: friendUploads.firstOrNull()?.let { FirstTutorial.Upload(it) }
            ?: friends.firstOrNull()?.let { FirstTutorial.Link(it.url) }

    /**
     * The YouTube link the chip opens when it opens a link at all: the rider's
     * newest own save, else the friends' most-saved. Uploads are not links;
     * see [firstTutorial] for the chip when uploads exist.
     */
    val first: String? get() = own.firstOrNull()?.url ?: friends.firstOrNull()?.url
}

/**
 * §32a's order for tutorials: the rider's uploads, their YouTube saves,
 * friends' uploads (§29a), then friends' YouTube saves.
 */
object TutorialOrder {

    /**
     * Your own uploads first, newest first, then your own saves, newest first.
     * Then friends' uploads, newest first, and last friends' saves grouped by
     * canonical URL, one row per video: most friends first, then the newest
     * save, then the URL so the order never wobbles. Uploads that tie on time
     * go by address.
     */
    fun sections(items: List<SavedTutorial>, uploads: List<UploadedTutorial> = emptyList()): TutorialSections {
        val own = items.filter { it.fromPubkey == null }
            .sortedWith(compareByDescending<SavedTutorial> { it.savedAt }.thenBy { it.id })

        val friends = items.filter { it.fromPubkey != null }
            .groupBy { it.url }
            .map { (url, saves) ->
                val newestFirst = saves.sortedWith(compareByDescending<SavedTutorial> { it.savedAt }.thenBy { it.id })
                val newest = newestFirst.first()
                TutorialGroup(
                    url = url,
                    kind = newest.kind,
                    title = commonTitle(newestFirst),
                    savers = newestFirst.mapNotNull { it.fromPubkey }.distinct(),
                    newestAt = newest.savedAt,
                )
            }
            .sortedWith(
                compareByDescending<TutorialGroup> { it.savers.size }
                    .thenByDescending { it.newestAt }
                    .thenBy { it.url },
            )

        val newestFirst = compareByDescending<UploadedTutorial> { it.createdAt }.thenBy { it.address }
        val ownUploads = uploads.filter { it.fromPubkey == null }.sortedWith(newestFirst)
        val friendUploads = uploads.filter { it.fromPubkey != null }.sortedWith(newestFirst)
        return TutorialSections(own, friends, ownUploads, friendUploads)
    }

    /**
     * What most of the savers called the video, so one friend re-sharing a
     * popular link with a misleading title does not rename it for the rest. A
     * tie goes to the newest save's title.
     */
    private fun commonTitle(newestFirst: List<SavedTutorial>): String {
        val counts = newestFirst.groupingBy { it.title }.eachCount()
        val top = counts.values.max()
        return newestFirst.first { counts.getValue(it.title) == top }.title
    }

    /** "Saved by Sam, Alex" for one or two friends, "Saved by 3 friends" from three. */
    fun savedBy(names: List<String>): String = when {
        names.isEmpty() -> ""
        names.size <= NAMED_LIMIT -> "Saved by " + names.joinToString(", ")
        else -> "Saved by ${names.size} friends"
    }

    private const val NAMED_LIMIT = 2
}

/** Which variant the "Save a YouTube link" sheet starts on (§32, §35 session 11). */
object TutorialVariantDefault {

    /**
     * The context the rider uses most for this trick, from the contexts of
     * their own claims of it; else flat, when the trick has it; else the
     * trick's first context. A tie goes to the context the trick lists first.
     * Null only for a trick that lists none.
     */
    fun context(trickContexts: List<String>, claimContexts: List<String>): String? {
        val used = claimContexts.filter { it in trickContexts }.groupingBy { it }.eachCount()
        val top = used.maxByOrNull { it.value }?.value
        if (top != null) return trickContexts.first { used[it] == top }
        return trickContexts.firstOrNull { it == "flat" } ?: trickContexts.firstOrNull()
    }
}

/** Settings > "Play tutorials inside Skative" (§32c). Off by default. */
data class TutorialSettings(val playInApp: Boolean = false)

/**
 * Whether a tutorial plays in Skative's own player rather than opening out to
 * YouTube. The U18 build (§23) will pass `isU18 = true` and so always opens
 * out, so a child's viewing stays under the supervision set up on YouTube.
 */
fun opensInApp(settings: TutorialSettings, isU18: Boolean = false): Boolean = settings.playInApp && !isU18

/** Where the in-app player may go next. */
sealed interface PlayerNavigation {
    data object Allow : PlayerNavigation
    data object Block : PlayerNavigation
    data class OpenOut(val url: String) : PlayerNavigation
}

/** Why the in-app player gave up, and the line the rider is shown. */
data class PlayerError(val code: String, val reason: String)

/**
 * The in-app player's rules (§32c), pure so they can be tested without a
 * WebView.
 *
 * The embed is loaded through a small page of ours rather than as the top
 * URL, because the only way to hear the player say "embedding is off" (errors
 * 101 and 150) is the IFrame API's `onError`, and the only way to hear that
 * with no JavaScript interface is for the page to put it in its own title.
 */
object TutorialPlayback {

    const val EMBED_HOST = "https://www.youtube-nocookie.com"

    /**
     * The origin the player page is served under (the WebView's base URL):
     * the app's own id as a host, the identity YouTube's embedded-player
     * guidance asks an app to present as its referrer.
     *
     * Not [EMBED_HOST]: under the embed's own origin the page and the player
     * frame would be same-origin, so Google's player code could script our
     * page, and the embed would count as first-party, which lifts WebView's
     * third-party-cookie blocking. Under an origin of ours the frame is
     * cross-origin and third-party, and the IFrame API still has a real
     * `https` origin and referrer to send. Not a `.invalid` host: YouTube
     * wants an identity it can attribute, and a reserved name says there is
     * none. Nothing is ever fetched from it; it only names the page.
     */
    const val PAGE_ORIGIN = "https://dev.forgesworn.skative"
    private const val ERROR_PREFIX = "skative-error:"

    /**
     * The page the WebView loads. Everything interpolated is an id that
     * [YouTubeLinks] has already held to `[A-Za-z0-9_-]`, or a number, so
     * nothing a sender wrote can reach the script as code.
     */
    fun playerPage(link: CleanResult.Ok): String {
        val config = when (link) {
            is CleanResult.Playlist -> "playerVars:{playsinline:1,rel:0,listType:'playlist',list:'${link.listId}'}"
            is CleanResult.Video -> buildString {
                append("videoId:'").append(link.videoId).append("',playerVars:{playsinline:1,rel:0")
                link.listId?.let { append(",list:'").append(it).append('\'') }
                link.startSeconds?.let { append(",start:").append(it) }
                append('}')
            }
        }
        return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;height:100%;background:#000}#p{width:100%;height:100%}</style></head>
<body><div id="p"></div><script>
function fail(c){document.title='$ERROR_PREFIX'+c}
var s=document.createElement('script');s.src='https://www.youtube.com/iframe_api';s.onerror=function(){fail('load')};document.head.appendChild(s);
function onYouTubeIframeAPIReady(){new YT.Player('p',{host:'$EMBED_HOST',width:'100%',height:'100%',$config,events:{onError:function(e){fail(e.data)},onReady:function(){document.title='skative-ready'}}})}
</script></body></html>"""
    }

    /** The error the page reported in its title, if it reported one. Any error falls back to opening out. */
    fun errorFromTitle(title: String?): PlayerError? {
        if (title == null || !title.startsWith(ERROR_PREFIX)) return null
        val code = title.removePrefix(ERROR_PREFIX)
        val reason = when (code) {
            "101", "150" -> "The uploader has turned off playing this video outside YouTube."
            "100" -> "This video is not available any more."
            "load" -> "The player could not load. Are you offline?"
            "render" -> "The player stopped working."
            else -> "The player could not play this video."
        }
        return PlayerError(code, "$reason Opening it in YouTube instead.")
    }

    /**
     * What a top-level navigation inside the player may do. It stays on our
     * own page and the no-cookie embed; a YouTube video link (the player's
     * title, say) goes out; everything else is dropped.
     */
    fun navigation(url: String): PlayerNavigation {
        if (url == "about:blank") return PlayerNavigation.Allow
        if (url == EMBED_HOST || url.startsWith("$EMBED_HOST/")) return PlayerNavigation.Allow
        if (url == PAGE_ORIGIN || url.startsWith("$PAGE_ORIGIN/")) return PlayerNavigation.Allow
        return when (val cleaned = YouTubeLinks.clean(url)) {
            is CleanResult.Ok -> PlayerNavigation.OpenOut(cleaned.url)
            is CleanResult.Refused -> PlayerNavigation.Block
        }
    }
}

/** When a rider may press "It worked for me" on a tutorial (§29b, plan call 6). */
object TutorialWorkedGate {

    /**
     * Never on your own tutorial, and only for a rider who has landed a clip
     * of that trick, in any context: "from a rider who landed it after
     * watching", as far as the phone can check.
     */
    fun canMark(isOwn: Boolean, landedTrickIds: Collection<String>, trickId: String): Boolean =
        !isOwn && trickId.isNotEmpty() && trickId in landedTrickIds
}
