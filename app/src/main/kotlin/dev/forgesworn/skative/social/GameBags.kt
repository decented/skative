package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.BagEntry
import dev.forgesworn.skative.core.BagSnapshot
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.db.GameBagEntity
import dev.forgesworn.skative.protocol.BagSnapshotTags
import dev.forgesworn.skative.protocol.BagVariant
import dev.forgesworn.skative.protocol.GameBag
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A bag snapshot's three shapes (decisions-v0.2 §19a): :core's [BagEntry],
 * the wire's [BagVariant], and the JSON a `game_bags` row stores.
 *
 * Every snapshot this device keeps -- its own, before sending, and a
 * friend's, as it arrived -- goes through the wire's [BagSnapshotTags.fit]
 * and parse first, so the row holds exactly the list the other phone reads.
 */
internal object GameBags {

    @Serializable
    private data class Stored(
        @SerialName("t") val trick: String,
        @SerialName("c") val context: String,
        @SerialName("b") val inTheBag: Boolean,
        @SerialName("m") val modifiers: List<String> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(Stored.serializer())

    fun toWire(entries: List<BagEntry>): List<BagVariant> =
        entries.map { BagVariant(it.variant.trickId, it.variant.contextId, it.inTheBag, it.variant.modifierIds) }

    /** What the other phone will read off [entries]: cut to the wire's bounds and parsed back. */
    fun asSent(entries: List<BagEntry>): List<BagVariant> =
        BagSnapshotTags.parse(BagSnapshotTags.toTags(toWire(entries)))

    fun encode(variants: List<BagVariant>): String =
        json.encodeToString(serializer, variants.map { Stored(it.trick, it.context, it.inTheBag, it.modifiers) })

    fun decode(variantsJson: String): List<BagVariant> =
        runCatching { json.decodeFromString(serializer, variantsJson) }.getOrDefault(emptyList())
            .map { BagVariant(it.trick, it.context, it.inTheBag, it.modifiers) }

    fun toCore(sport: Sport, variants: List<BagVariant>): List<BagEntry> =
        variants.map { BagEntry(TrickVariantKey.of(sport, it.trick, it.context, it.modifiers), it.inTheBag) }

    /** The PUBLISH_GAME_BAG job's payload. */
    fun jobPayload(gameId: String): String = buildJsonObject { put("gameId", gameId) }.toString()

    /** The game a PUBLISH_GAME_BAG job's payload names, or null. */
    fun jobGameId(payload: String): String? =
        runCatching { (json.parseToJsonElement(payload) as? JsonObject)?.get("gameId")?.jsonPrimitive?.content }
            .getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Whether [incoming], shared at [incomingAt] (rumor seconds) by [owner],
     * came before the copy already [kept] (review P2-2): the earlier rumor
     * time, and in the same second the lower rumor id. Both ids are rebuilt
     * from what is kept rather than read off the wire, so the answer is the
     * same whichever copy arrives first.
     */
    fun sharedEarlier(incoming: GameBag, incomingAt: Long, kept: GameBagEntity, owner: String): Boolean {
        if (incomingAt != kept.createdAt) return incomingAt < kept.createdAt
        val keptId = GameBag(kept.gameId, incoming.challengerPubkey, decode(kept.variantsJson))
            .toUnsigned(kept.createdAt).id(owner.lowercase())
        val incomingId = GameBag(incoming.gameId, incoming.challengerPubkey, decode(encode(incoming.variants)))
            .toUnsigned(incomingAt).id(owner.lowercase())
        return incomingId < keptId
    }

    /** A row as :core reads it, with whether it counts as shared before its owner's first move. */
    fun snapshot(row: GameBagEntity, sport: Sport, beforeFirstMove: Boolean = row.beforeFirstMove): BagSnapshot =
        BagSnapshot(row.ownerPubkey.lowercase(), toCore(sport, decode(row.variantsJson)), beforeFirstMove)
}
