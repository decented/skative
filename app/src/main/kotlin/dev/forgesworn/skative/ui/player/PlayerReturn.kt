package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.ui.home.BagReturn

/**
 * Where a player was left, for the screen it was opened from (navigation
 * overhaul §5's return to the clip): the origin, the row and the clip. The
 * screen scrolls that row to that clip on the way back.
 *
 * It travels through the opening screen's back stack entry
 * (`savedStateHandle`), under a key per origin ([handBack]), as a plain string.
 */
data class PlayerReturn(val origin: DeckKind, val shelfId: String, val clipId: String) {

    fun encode(): String = listOf(origin.routeValue, shelfId, clipId).joinToString(SEPARATOR)

    companion object {
        private const val SEPARATOR = "\n"

        /** The Bag's entry key; its value is a [BagReturn], which names the sport as well. */
        const val BAG_KEY: String = "bag_return"

        /** The Feed tab's entry key, for both of its feeds. */
        const val FEED_KEY: String = "feed_return"

        /** The Timeline's entry key; its value is a [PlayerReturn] naming the session row and the clip. */
        const val TIMELINE_KEY: String = "timeline_return"

        fun decode(value: String?): PlayerReturn? {
            val parts = value?.split(SEPARATOR) ?: return null
            if (parts.size != 3 || parts.any { it.isBlank() }) return null
            val origin = DeckKind.fromRoute(parts[0]) ?: return null
            return PlayerReturn(origin, parts[1], parts[2])
        }

        /**
         * What a player opened on [deck] hands back as the rider leaves it on
         * [clipId] in the row [shelfId]: the key to write it under on the
         * previous entry, and the value. Null for an origin whose screen does
         * not come back to the clip.
         */
        fun handBack(deck: PlayerDeck, shelfId: String, clipId: String): Pair<String, String>? = when {
            deck.kind == DeckKind.BAG -> BAG_KEY to BagReturn(deck.key, shelfId, clipId).encode()
            deck.isFeed -> FEED_KEY to PlayerReturn(DeckKind.FEED, shelfId, clipId).encode()
            deck.kind == DeckKind.TIMELINE -> TIMELINE_KEY to PlayerReturn(DeckKind.TIMELINE, shelfId, clipId).encode()
            deck.kind == DeckKind.EVERYONE -> FEED_KEY to PlayerReturn(DeckKind.EVERYONE, shelfId, clipId).encode()
            else -> null
        }
    }
}
