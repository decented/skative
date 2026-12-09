package dev.forgesworn.skative.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The three sports the launch catalogue covers equally (decisions-v0.2 §9). A
 * rider enables one or more of these in onboarding; the home screen shows one
 * tab per enabled sport.
 */
@Serializable
enum class Sport(val id: String, val displayName: String, val emoji: String) {
    @SerialName("skate") SKATE(id = "skate", displayName = "Skate", emoji = "🛹"),
    @SerialName("scooter") SCOOTER(id = "scooter", displayName = "Scooter", emoji = "🛴"),
    @SerialName("bmx") BMX(id = "bmx", displayName = "BMX", emoji = "🚲"),
    ;

    companion object {
        /**
         * The sport with this id, or null.
         *
         * Sport ids arrive from strangers -- a clip offer names one, and a
         * relay will carry `sport=unicycle` as happily as `sport=skate` --
         * and [fromId]'s exception was being thrown deep inside a repository
         * where the only thing left to do with it was show the rider a
         * snackbar. Anything reading a sport off the wire asks this instead.
         */
        fun fromIdOrNull(id: String?): Sport? = entries.firstOrNull { it.id == id }

        /** The sport with this id. For ids this app itself wrote; see [fromIdOrNull]. */
        fun fromId(id: String): Sport = entries.first { it.id == id }

        /**
         * Picks the sport to tag a clip into, when the entry point names a
         * set of sports the clip could belong to (a spot's own `sports`) but
         * the rider might not have all of them enabled.
         *
         * (decisions-v0.2 §35 review) Several entry points used to guess the
         * same sport -- the first of [entries] the rider had enabled --
         * regardless of where the rider actually was, which was wrong for
         * any rider with more than one sport on. This keeps that guess as
         * the last resort, but prefers a sport the context actually names.
         *
         * @param contextSportIds sport ids the context names; empty when
         *   there is genuinely no such context (e.g. a roll with nothing
         *   tying it to one sport).
         * @param enabledSports the sports this rider has turned on.
         */
        fun pickTaggingSport(contextSportIds: Collection<String>, enabledSports: Set<Sport>): Sport {
            val fromContext = entries.firstOrNull { it.id in contextSportIds && it in enabledSports }
            return fromContext ?: entries.firstOrNull { it in enabledSports } ?: entries.first()
        }
    }
}
