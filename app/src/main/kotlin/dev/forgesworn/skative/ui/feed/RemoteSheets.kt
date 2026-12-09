@file:OptIn(ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.feed

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.outcome
import dev.forgesworn.skative.protocol.FilmerVouch
import dev.forgesworn.skative.protocol.Nip19
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.ui.common.ClipFlag
import dev.forgesworn.skative.ui.common.FlagGate
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.ui.brands.RidesForRow
import dev.forgesworn.skative.ui.brands.rememberSponsorships
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.support.SupporterBadge
import dev.forgesworn.skative.ui.support.rememberSupporters
import dev.forgesworn.skative.ui.vouch.VouchDialog

/**
 * Somebody else's clip, as the player's sheet (decisions-v0.2 §20b).
 *
 * §20b wants one composable for the rider's own clips, a friend's and the
 * feed's, and it has one: [dev.forgesworn.skative.ui.player.PlayerScreen] plays
 * all three. What could not be shared is what a rider can *do* about a clip, so
 * the sheet is where the three part company -- the old remote-clip and
 * feed-clip screens were their flows and nothing else, and this is those flows
 * with the video taken out from under them.
 *
 * A friend's clip: vouch for it, mute the author, report it, open their page.
 */
@Composable
fun RemoteClipSheet(
    address: String,
    onOpenAuthor: () -> Unit = {},
    onOpenClaim: (String) -> Unit = {},
    onOpenTrick: (String, String) -> Unit = { _, _ -> },
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: RemoteClipViewModel = viewModel(
        key = "remote-$address",
        factory = RemoteClipViewModel.factory(application, address),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val claim = state.claim

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // The report filter's word on this clip: the title and caption sit behind
        // the warning (with Show, except for a dependant on something hidden).
        FlaggedBlock(state.flag) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = claim?.title.orEmpty(),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = listOfNotNull(
                        state.authorName,
                        claim?.performed,
                        if (claim?.visibility == WireVisibility.FRIENDS) "Friends only" else null,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // §17, under the author's line: a brand's word about them, never their own.
                claim?.authorPubkey?.let { RidesForRow(rememberSponsorships(it)) }
                if (!claim?.caption.isNullOrBlank()) {
                    Text(claim.caption, style = MaterialTheme.typography.bodyMedium)
                }
                claim?.let { dev.forgesworn.skative.ui.part.PartChapterLinks(it.partChapters, onOpenClaim, onOpenTrick) }
            }
        }
        if (claim?.clipUrl == null) {
            Text(
                stringResource(R.string.remote_no_clip),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // A train has no coordinate to bind a vouch to (§15): the riders'
            // own claims, cut from it, are where a vouch belongs.
            if (claim?.isTrain != true && claim?.isPart != true) {
                SheetChip(Icons.Filled.Verified, stringResource(R.string.remote_vouch)) {
                    viewModel.openVouch(true)
                }
            }
            SheetChip(Icons.Filled.Person, stringResource(R.string.remote_open_author), onOpenAuthor)
            SheetChip(Icons.Filled.VisibilityOff, stringResource(R.string.remote_mute), viewModel::mute)
            claim?.let {
                ReportAction(ReportItems.target(it), state.authorName.ifBlank { shortIdentifier(it.authorPubkey) }) {
                    viewModel.say(application.getString(R.string.report_sent))
                }
            }
        }

        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        state.error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        if (state.vouches.isNotEmpty()) {
            Text(
                stringResource(R.string.remote_vouched_by),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 12.dp),
            )
            val supporters = rememberSupporters()
            state.vouches.forEach { vouch ->
                // §42: a claim cut from a whole train also honours the
                // filmer's vouch on it -- these are this claim's vouches only.
                val stale = claim != null && !vouch.claimContentHash.equals(claim.contentHash, true) &&
                    !vouch.claimContentHash.equals(claim.sourceContentHash, true)
                ListItem(
                    headlineContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(state.voucherNames[vouch.voucherPubkey.lowercase()] ?: shortIdentifier(vouch.voucherPubkey))
                            SupporterBadge(supporters[vouch.voucherPubkey.lowercase()])
                        }
                    },
                    supportingContent = {
                        Text(
                            buildString {
                                append(
                                    when {
                                        // §15, §3: the tag says *how* the
                                        // witness came to be there, which is
                                        // the one thing the method does not.
                                        // The clip sheet has read it since
                                        // trains landed; a friend's claim can
                                        // carry one now too.
                                        vouch.role == FilmerVouch.FILMER -> "Filmed this"
                                        vouch.method == "witnessed-in-person" -> "Saw it in person"
                                        else -> "Watched the clip"
                                    },
                                )
                                if (vouch.clean) append(" · clean")
                                if (stale) append(" · stale, the claim changed after this")
                            },
                        )
                    },
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (state.vouchOpen && claim != null) {
        VouchDialog(
            title = claim.title,
            // "Watched the clip" is only on offer once this device actually
            // has the clip: the fetch is a tap in the player above, and a
            // vouch for a video nobody watched would be a lie with a signature.
            canWatchVideo = state.hasClip,
            busy = state.vouchBusy,
            // §3: offered to the one rider the claim names as its filmer, and
            // to nobody else.
            canConfirmFilmed = canConfirmFilmed(state),
            onDismiss = { viewModel.openVouch(false) },
            onVouch = { method, clean -> viewModel.vouch(method, clean) },
            onFilmed = viewModel::confirmFilmed,
        )
    }

}

/**
 * A clip out of the Everyone feed, as the player's sheet (§14, §20b).
 *
 * The rider's whole moderation vocabulary and nothing else: mute, report, hand
 * the event to another Nostr client, and -- when the clip carries a Skative
 * claim address -- open the claim, where vouching works exactly as it always
 * has. There is deliberately no vouch button here: a NIP-71 video from a
 * stranger is not a claim, and there is nothing to bind a vouch to.
 */
@Composable
fun FeedClipSheet(
    eventId: String,
    onOpenAuthor: () -> Unit = {},
    onOpenClaim: (String) -> Unit = {},
    onOpenTrick: (String, String) -> Unit = { _, _ -> },
) {
    val application = LocalContext.current.applicationContext as Application
    val context = LocalContext.current
    val viewModel: FeedClipViewModel = viewModel(
        key = "feed-clip-$eventId",
        factory = FeedClipViewModel.factory(application, eventId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    if (state.muted) {
        Text("This rider is hidden.", modifier = Modifier.padding(16.dp))
        return
    }
    if (state.row == null) {
        Text("Loading clip…", modifier = Modifier.padding(16.dp))
        return
    }
    val supporters = rememberSupporters()
    val row = state.row
    val friendsFlow = remember(application) { SkativeContainer.get(application).friends.observeFriends() }
    val friends by friendsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val friend = friends.firstOrNull { it.pubkey.equals(row?.authorPubkey, ignoreCase = true) }
    val resolvedAuthor = authorName(row?.authorPubkey.orEmpty(), state.profile, friend)

    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlaggedBlock(state.flag) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = row?.title?.ifBlank { "Untitled clip" } ?: "",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = resolvedAuthor,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SupporterBadge(supporters[row?.authorPubkey.orEmpty()])
                    row?.let {
                        Text(
                            " · " + RelativeTime.of(it.createdAt),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                state.profile?.nip05?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row?.sports?.split(',')?.filter { it.isNotBlank() }?.forEach { sport ->
                        AssistChip(onClick = {}, label = { Text(sportLabel(sport)) })
                    }
                    // §20a: bail or fail, whichever the event's `t` tag said.
                    row?.takeIf { it.partChapters == null }?.let { OutcomeBadge(it.outcome()) }
                }
                row?.let { dev.forgesworn.skative.ui.part.PartChapterLinks(
                    dev.forgesworn.skative.protocol.SkativePart.decodeChapters(it.partChapters, it.authorPubkey), onOpenClaim, onOpenTrick) }
            }
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SheetChip(Icons.Filled.Person, stringResource(R.string.remote_open_author), onOpenAuthor)
            SheetChip(Icons.Filled.VisibilityOff, stringResource(R.string.remote_mute), viewModel::mute)
            row?.let {
                ReportAction(ReportItems.target(it), resolvedAuthor) {
                    viewModel.say(application.getString(R.string.report_sent))
                }
            }
            SheetChip(Icons.Filled.OpenInNew, stringResource(R.string.remote_hand_on)) {
                val uri = viewModel.nostrUri()
                if (uri == null) {
                    viewModel.say("There is nothing to hand over yet.")
                } else {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
                    } catch (_: ActivityNotFoundException) {
                        viewModel.say("No other Nostr client answered.")
                    }
                }
            }
        }

        row?.claimAddress?.takeIf { SkativeClaim.parseAddress(it)?.first == SkativeClaim.KIND }?.let { address ->
            Button(onClick = { onOpenClaim(address) }, modifier = Modifier.padding(top = 8.dp)) {
                Text(stringResource(R.string.remote_view_claim))
            }
            Text(
                "This clip is a Skative claim, so you can say you saw it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Text(
            stringResource(R.string.remote_open_feed_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
        Spacer(Modifier.height(24.dp))
    }

}

/**
 * A block of a sheet behind the report filter's warning, or just the block when nothing is flagged. A null [flag]
 * is "the verdict has not loaded yet" (a loaded one that flags nothing is a `Verdict.Show`), and then nothing is
 * drawn, so a Hide or Blur item's title and caption are never on screen before its warning.
 */
@Composable
private fun FlaggedBlock(flag: ClipFlag?, content: @Composable () -> Unit) {
    if (flag == null) return
    FlagGate(flag.itemKey, flag.verdict, contentWarningU18 = flag.contentWarningU18, content = content)
}

/** One of a sheet's actions: an icon over its word, so nothing is a mystery glyph. */
@Composable
private fun SheetChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    AssistChip(
        onClick = onClick,
        leadingIcon = { Icon(icon, contentDescription = null) },
        label = { Text(label) },
    )
}

/** The `nostr:` URI for handing this event to whatever else is installed. */
internal fun neventUri(eventId: String, authorPubkey: String, kind: Int, relays: List<String>): String? =
    runCatching {
        "nostr:" + Nip19.encodeNevent(
            eventIdHex = eventId,
            relays = relays,
            authorPubkeyHex = authorPubkey,
            kind = kind,
        )
    }.getOrNull()

/**
 * The `nostr:` URI for handing over a *replaceable* event, named by its
 * `<kind>:<pubkey>:<d>` address.
 *
 * A claim (30580) and a spot (30581) get a new event id every time their
 * author edits them, so an `nevent` hands the other client a version that the
 * next edit throws away. The address does not move, which is the whole point
 * of an addressable kind.
 */
internal fun naddrUri(address: String, relays: List<String>): String? =
    runCatching {
        val (kind, pubkey, dTag) = SkativeClaim.parseAddress(address) ?: return null
        "nostr:" + Nip19.encodeNaddr(
            kind = kind,
            authorPubkeyHex = pubkey,
            dTag = dTag,
            relays = relays,
        )
    }.getOrNull()
