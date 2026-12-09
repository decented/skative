package dev.forgesworn.skative.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The per-sport trick catalogue, matching the shape defined by
 * `catalogue/schema.json` at the repo root. IDs are permanent once published
 * (decisions-v0.2 §3); everything here is a plain data holder — progression
 * and in-the-bag rules live elsewhere.
 */
@Serializable
data class Catalogue(
    val schemaVersion: Int,
    val sport: CatalogueSport,
    val contexts: List<Context>,
    val modifiers: List<Modifier>,
    val tricks: List<Trick>,
    val progressions: List<Progression>,
) {
    fun trick(id: String): Trick? = tricks.firstOrNull { it.id == id }

    fun context(id: String): Context? = contexts.firstOrNull { it.id == id }

    fun modifier(id: String): Modifier? = modifiers.firstOrNull { it.id == id }
}

@Serializable
data class CatalogueSport(
    val id: String,
    val name: String,
    val catalogueVersion: Int,
    val emoji: String,
)

@Serializable
data class Context(
    val id: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val category: ContextCategory,
    /**
     * How hard the obstacle is to ride, 0-6 (flat 0, kerb 1, ledge 2, rail 3,
     * stairs and gap 4). Nullable so inline test catalogues compile; read
     * it as `step ?: 0`.
     */
    val step: Int? = null,
)

@Serializable
enum class ContextCategory {
    @SerialName("flat") FLAT,
    @SerialName("street") STREET,
    @SerialName("transition") TRANSITION,
    ;
}

@Serializable
data class Modifier(
    val id: String,
    val name: String,
    val group: ModifierGroup,
    val difficultyDelta: Int,
    val description: String,
)

@Serializable
enum class ModifierGroup {
    @SerialName("stance") STANCE,
    @SerialName("rotation") ROTATION,
    @SerialName("count") COUNT,
    @SerialName("grab") GRAB,
    @SerialName("hand") HAND,
    @SerialName("landing") LANDING,
    ;
}

@Serializable
data class Trick(
    val id: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val family: String,
    val difficulty: Int,
    val description: String,
    val prerequisites: List<String> = emptyList(),
    val related: List<String> = emptyList(),
    val contexts: List<String>,
)

@Serializable
data class Progression(
    val from: String,
    val to: String,
    val hint: String,
)

/** Parses a catalogue JSON document. Throws [kotlinx.serialization.SerializationException] on malformed input. */
object CatalogueLoader {

    private val json = Json {
        ignoreUnknownKeys = true
    }

    fun parse(json: String): Catalogue = this.json.decodeFromString(Catalogue.serializer(), json)
}
