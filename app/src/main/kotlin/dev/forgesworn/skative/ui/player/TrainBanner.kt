package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.protocol.TrainChapter

/**
 * One rider's part of a train, as the player draws it (decisions-v0.2 §42).
 *
 * [mine] is the viewer's own segment: it is highlighted on the chapter bar and
 * named "You" in the banner.
 */
data class ChapterUi(
    val startMs: Long,
    val endMs: Long,
    val name: String,
    val mine: Boolean,
)

/**
 * Who is on screen, and when (decisions-v0.2 §42).
 *
 * In a fast train the riders are a second or two apart; the banner names
 * whoever's segment is playing, and both when two overlap. Pure, so the rule
 * about "You" and overlaps is testable without a player.
 */
object TrainBanner {

    /** What the banner calls the viewer's own segment. */
    const val YOU: String = "You"

    /**
     * The chapters as the player shows them. The viewer's own is the one
     * whose span is exactly [ownStartMs]..[ownEndMs] -- the `segment` their
     * offer named -- when the viewer has one in this train at all.
     */
    fun chapters(chapters: List<TrainChapter>, ownStartMs: Long? = null, ownEndMs: Long? = null): List<ChapterUi> =
        chapters.map { chapter ->
            ChapterUi(
                startMs = chapter.startMs,
                endMs = chapter.endMs,
                name = chapter.name,
                mine = ownStartMs != null && chapter.startMs == ownStartMs && chapter.endMs == ownEndMs,
            )
        }

    /**
     * The names the banner shows at [positionMs]: every chapter playing then,
     * in the order they started, "You" for the viewer's own, each name once.
     * Empty between riders -- the lead-in, a gap -- when nobody's part is on.
     */
    fun namesAt(positionMs: Long, chapters: List<ChapterUi>): List<String> = chapters
        .filter { positionMs >= it.startMs && positionMs < it.endMs }
        .sortedWith(compareBy({ it.startMs }, { it.endMs }))
        .map { if (it.mine) YOU else it.name }
        .distinct()

    /** The banner's one line, or null when nobody is on: "Ada & You". */
    fun label(positionMs: Long, chapters: List<ChapterUi>): String? =
        namesAt(positionMs, chapters).takeIf { it.isNotEmpty() }?.joinToString(" & ")

    /**
     * How long the bar is: the video's own duration once the player knows it,
     * else as far as the chapters go.
     */
    fun barLengthMs(playerDurationMs: Long?, chapters: List<ChapterUi>): Long =
        playerDurationMs?.takeIf { it > 0 } ?: (chapters.maxOfOrNull { it.endMs } ?: 0L)
}
