package dev.forgesworn.skative.ui.clip

import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.social.ReportInbox

/**
 * One line on the rider's own clip page: "Reported as <type> · by <who>"
 * (decision 10). [names] are the Kin and Kith who reported it, named;
 * [strangers] is how many people the rider doesn't know did, only counted.
 */
data class ReportedLine(val type: ReportType, val names: List<String>, val strangers: Int)

/** Turns the live reports about the rider's own clip into its lines, pure so it can be tested. */
object ReportedLines {
    /**
     * One line per report type, in the order the types were first reported
     * (newest report first). [friendName] says who is in Kin or Kith: a name
     * for them, null for anybody else. A reporter counts once per type, and a
     * withdrawn report is not listed.
     */
    fun of(rows: List<ReportSeenEntity>, friendName: (String) -> String?): List<ReportedLine> =
        rows.filter { !it.withdrawn }
            .sortedByDescending { it.createdAt }
            .groupBy { ReportInbox.typeOf(it) }
            .map { (type, group) ->
                val reporters = group.map { it.reporterPubkey.lowercase() }.distinct()
                val named = reporters.mapNotNull { friendName(it) }
                ReportedLine(type, named, reporters.size - named.size)
            }
}
