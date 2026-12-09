@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.spots

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyHorizontalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import dev.forgesworn.skative.core.OpeningHours
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotAuthorTier
import dev.forgesworn.skative.core.CoachTrust
import dev.forgesworn.skative.core.SpotCoaches
import dev.forgesworn.skative.core.SpotSearch
import dev.forgesworn.skative.core.SpotSession
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.protocol.SponsorAttestation
import dev.forgesworn.skative.protocol.SpotFlagReason
import dev.forgesworn.skative.protocol.Supporters
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.FlagGate
import dev.forgesworn.skative.ui.common.toastNoAppCanOpen
import dev.forgesworn.skative.ui.events.openLink
import dev.forgesworn.skative.ui.events.spotEventRows
import dev.forgesworn.skative.ui.support.CheapskateLabel
import dev.forgesworn.skative.ui.support.SupporterBadge
import dev.forgesworn.skative.ui.support.rememberSupporters
import dev.forgesworn.skative.ui.common.ClipCard
import dev.forgesworn.skative.ui.common.ClipCardWidth
import dev.forgesworn.skative.ui.common.ClipPicture
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.player.PlayerDeck
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One spot: what it is, who has been there, and what needs fixing (decisions-v0.2 §12). */
@Composable
fun SpotDetailScreen(
    spotId: String,
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
    /**
     * The spot's own sports go with it: a rider tagging from a BMX track
     * should not be handed the skate tagging screen just because skate
     * happens to enable first (§35 review).
     */
    onAddClipHere: (spotId: String, sports: List<String>) -> Unit,
    /** §20b: a clip of the rider's at this spot opens the player on the spot's deck. */
    onOpenDeck: (PlayerDeck) -> Unit,
    onClaimSpot: (String) -> Unit,
    /** A park links to whoever built it, and a builder to every park it built (§13). */
    onOpenSpot: (String) -> Unit,
    onOpenEvent: (String) -> Unit,
    onAddEvent: (String) -> Unit,
    /** Value for value, from a claimed listing (§13a). */
    onSupport: () -> Unit,
) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val container = remember { SkativeContainer.get(application) }
    val viewModel: SpotDetailViewModel = viewModel(
        key = "spot-$spotId",
        factory = SpotDetailViewModel.factory(application, spotId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showFlagSheet by remember { mutableStateOf(false) }
    var confirmWithdraw by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? -> uri?.let(viewModel::addPhoto) }

    val flagAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<Unit>(container.loginGate, "spot:$spotId:flag", dev.forgesworn.skative.ui.nav.SkativeDestinations.spot(spotId)) { showFlagSheet = true }
    val photoAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<Unit>(container.loginGate, "spot:$spotId:photo", dev.forgesworn.skative.ui.nav.SkativeDestinations.spot(spotId)) {
        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
    val coachedAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<Pair<String, String>>(container.loginGate, "spot:$spotId:coached", dev.forgesworn.skative.ui.nav.SkativeDestinations.spot(spotId)) {
        (coach, place) -> viewModel.sayCoachedMe(coach, place)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.spot?.name ?: "Spot") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        val spot = state.spot
        if (spot == null) {
            Text(
                if (state.loading) "Loading…" else "That spot is not on this device.",
                modifier = Modifier.padding(padding).padding(24.dp),
            )
            return@Scaffold
        }

        val yourClipsTitle = androidx.compose.ui.res.stringResource(dev.forgesworn.skative.R.string.player_row_your_clips_here)
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 32.dp),
        ) {
            // §17: a brand's logo is its `image`, and it belongs beside the
            // name rather than in the photo strip a park uses -- a brand has
            // one mark, not a gallery.
            item { Header(spot, state.openNow, logoUrl = if (state.isBrand) state.photos.firstOrNull() else null) }

            if (state.owners.isNotEmpty()) {
                item {
                    val supporters = rememberSupporters()
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        state.owners.forEach { owner ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Verified owner: ${owner.name}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                SupporterBadge(supporters[owner.owner.pubkey.lowercase()], showAmount = true)
                            }
                            Text(
                                when (owner.owner.method) {
                                    "verifier" -> "Checked by a Skative verifier."
                                    else -> "Checked against ${owner.owner.domain.orEmpty()}."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        // §13: only on a business, only once it has claimed
                        // its listing, and never on a rider. The joke stays a
                        // joke by being that narrow.
                        CheapskateLabel(
                            state.isBusinessListing &&
                                Supporters.isCheapskate(state.owners.map { it.owner.pubkey }, supporters),
                        )
                        if (state.iAmOwner) {
                            TextButton(onClick = onSupport) { Text("Support Skative") }
                        }
                    }
                }
            }

            // §17: a shop's stock, as chips that go to the brand's page. Above
            // the photos, because "do they sell the deck I want" is the
            // question a rider opened a shop's page to answer.
            if (state.carries.isNotEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text("Stocks", style = MaterialTheme.typography.titleSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.carries.forEach { brand ->
                                AssistChip(
                                    onClick = { onOpenSpot(brand.id) },
                                    label = { Text(brand.name) },
                                )
                            }
                        }
                    }
                }
            }

            if (state.photos.isNotEmpty() && !state.isBrand) {
                item {
                    LazyRow(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                    ) {
                        items(state.photos) { url ->
                            AsyncImage(
                                model = url,
                                contentDescription = "Photo of ${spot.name}",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .height(140.dp)
                                    .width(200.dp)
                                    .clip(RoundedCornerShape(10.dp)),
                            )
                        }
                    }
                }
            }

            item {
                Actions(
                    spot = spot,
                    hasOwnRecord = state.hasOwnRecord,
                    onEdit = onEdit,
                    onAddClipHere = onAddClipHere,
                    onFlag = { flagAfterLogin(Unit) },
                    onWithdraw = { confirmWithdraw = true },
                    busy = state.busy,
                    onAddPhoto = { photoAfterLogin(Unit) },
                    onClaim = { onClaimSpot(spot.id) },
                    iAmOwner = state.iAmOwner,
                    isBusiness = state.isPlaceless,
                    onAddEvent = { onAddEvent(spot.id) },
                )
            }

            // §17: a brand's page shows what the brand itself has announced --
            // the events its verified owner published -- rather than "what is
            // on at this address", which a deck company does not have.
            if (state.isBrand) {
                item { SectionHeader("Events by this brand") }
                if (state.brandEvents.upcoming.isEmpty()) {
                    item {
                        Text(
                            if (state.owners.isEmpty()) {
                                "Nothing yet. A brand's events are the ones its verified owner posts, " +
                                    "and nobody has claimed this listing."
                            } else {
                                "Nothing announced by this brand yet."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                state.brandEvents.upcoming.forEach { day ->
                    spotEventRows(day.events, state.eventAttendance, onOpenEvent, contactAllowed = state.contactAllowed)
                }

                // The asks (§17), owner-only. There is nothing to hide here:
                // the repository refuses to store a request for a brand this
                // rider does not own, so a non-owner's list is empty rather
                // than concealed.
                val pending = dev.forgesworn.skative.data.Sponsorships.pendingRequests(
                    rows = state.requests,
                    iAmOwner = state.iAmOwner,
                )
                if (pending.isNotEmpty()) {
                    item { SectionHeader("Sponsorship requests") }
                    items(pending, key = { "request-${it.id}" }) { request ->
                        SponsorRequestRow(
                            riderKey = shortKey(request.riderPubkey),
                            note = request.note,
                            busy = state.busy,
                            onApprove = { level -> viewModel.approveRequest(request.id, level) },
                            onIgnore = { viewModel.ignoreRequest(request.id) },
                        )
                        HorizontalDivider()
                    }
                }

                // The team (§17). Read straight off the resolved rows, so a
                // rider cannot get onto it by saying they are on it.
                item { SectionHeader("Team") }
                if (state.team.isEmpty()) {
                    item {
                        Text(
                            "Nobody proved yet. A rider appears here when this brand says so — " +
                                "in an attestation it signs, or in its own /.well-known/skative.json. " +
                                "A rider's own word never puts them here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                items(state.team, key = { "team-${it.pubkey}" }) { rider ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(
                            listOfNotNull(rider.name, rider.level).joinToString(" · "),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            listOfNotNull(
                                if (rider.proof == "ATTESTATION") {
                                    "Signed by the brand"
                                } else {
                                    "Listed on the brand's own site"
                                },
                                rider.since?.let { "since $it" },
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider()
                }

                // Clips tagged with it (§17): the rider's own, their friends'
                // and the open feed's, in one list. Nothing is fetched to
                // fill it -- a brand page does not go asking relays for clips
                // the rider was never shown.
                item { SectionHeader("Clips tagged") }
                if (state.taggedClips.isEmpty()) {
                    item {
                        Text(
                            "No clip on this device names this brand yet. " +
                                "Tag it on the tag step and it appears here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                } else {
                    item {
                        LazyRow(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                        ) {
                            items(state.taggedClips, key = { it.key }) { clip ->
                                val thumb: @Composable () -> Unit = {
                                    // Only a clip the player can open is a button; a friend's train is not.
                                    val openClip = clip.open?.let { deck ->
                                        Modifier.clickable(role = Role.Button) { onOpenDeck(deck) }
                                    } ?: Modifier
                                    Column(Modifier.width(96.dp).then(openClip)) {
                                        val model = clip.localPath?.let { File(it) } ?: clip.imageUrl
                                        if (model != null) {
                                            AsyncImage(
                                                model = model,
                                                contentDescription = clip.title,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .aspectRatio(1f)
                                                    .clip(RoundedCornerShape(8.dp)),
                                            )
                                        }
                                        Text(clip.title, style = MaterialTheme.typography.labelSmall, maxLines = 2)
                                    }
                                }
                                val flag = clip.flag
                                if (flag == null) {
                                    thumb()
                                } else {
                                    // A Blur from the report filter covers the thumbnail and its title until Show.
                                    FlagGate(flag.itemKey, flag.verdict, contentWarningU18 = flag.contentWarningU18, compact = true, content = thumb)
                                }
                            }
                        }
                    }
                }

                // Riders pushing it (§17): the **open feed** only. Ranking
                // friends by how often they tag a brand would publish a
                // pattern in clips that were shared privately, on a page
                // anybody can open.
                if (state.ridersPushing.isNotEmpty()) {
                    item { SectionHeader("Riders pushing this brand") }
                    items(state.ridersPushing, key = { "pushing-${it.pubkey}" }) { rider ->
                        Text(
                            "${rider.name} · ${rider.clips} clip${if (rider.clips == 1) "" else "s"}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }

                // Who sells it. The brand's own word first, then the shops';
                // §17 keeps them apart because they are believed for
                // different reasons.
                item { SectionHeader("Stocked by") }
                items(state.verifiedStockists, key = { "verified-stockist-${it.id}" }) { shop ->
                    LinkedSpotRow(
                        name = shop.name,
                        subtitle = listOfNotNull(
                            "Named by the brand itself",
                            SpotSearch.town(shop),
                        ).joinToString(" · "),
                        onClick = { onOpenSpot(shop.id) },
                    )
                }
                items(state.stockedBy, key = { "stockist-${it.id}" }) { shop ->
                    LinkedSpotRow(
                        name = shop.name,
                        subtitle = listOfNotNull(
                            SpotVocabulary.label(shop.kind),
                            SpotSearch.town(shop),
                            if (shop.onlineOnly == true) "online only" else null,
                        ).joinToString(" · "),
                        onClick = { onOpenSpot(shop.id) },
                    )
                }
                if (state.stockedBy.isEmpty() && state.verifiedStockists.isEmpty()) {
                    item {
                        Text(
                            "No shop on this device says it stocks this brand yet. " +
                                "Tick it on a shop's edit screen and it appears here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            // What is on here (§13). Above the weekly timetable, because a
            // one-off jam on Saturday is what a rider came to find out about;
            // the timetable is what happens every week regardless.
            // A brand has no address, so nothing in this block -- which is
            // about what is on at *this spot* -- applies to one.
            if (!state.isBrand) {
                item { SectionHeader("What's on") }
                if (state.whatsOnEvents.isEmpty()) {
                    item {
                        Text(
                            "Nothing announced here yet. Anyone can put an event on — " +
                                "an event from the verified owner shows as Official.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                // Lessons are left out here: they are drawn once, under
                // "Coaching here" below, and state.whatsOnEvents already
                // subtracts them so the two sections share no address.
                state.whatsOnEvents.forEach { day ->
                    spotEventRows(day.events, state.eventAttendance, onOpenEvent, keyPrefix = "spot-event-", contactAllowed = state.contactAllowed)
                }
                if (state.events.past.isNotEmpty()) {
                    item {
                        Text(
                            "${state.events.past.size} already happened here.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            // How this coach teaches (§21a) -- the coach's own word about
            // themselves, and said as such. What a venue says about them is
            // §21d's "attested by the venue", which is a different list.
            if (state.isCoach) {
                item { SectionHeader("Coaching") }
                val coachSpot = spot
                val formatLine = SpotCoaches.formatLine(coachSpot)
                if (formatLine != null) {
                    item {
                        Text(
                            formatLine,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        )
                    }
                }
                if (coachSpot.ages.isNotEmpty()) {
                    item {
                        Text(
                            "Ages: ${coachSpot.ages.joinToString(", ")}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        )
                    }
                }
                // §21d, and the reason the three are drawn together: where
                // they coach (the venue's word), how many riders say so, and
                // what the verifier has seen. Each line is somebody else's
                // sentence, and each says whose.
                val attestedVenues = state.attestedVenues
                val qualification = CoachTrust.qualificationLine(state.qualification)
                val dbsChecked = CoachTrust.dbsLine(state.dbs)
                val coachedLine = CoachTrust.coachedLine(state.coachedRiderCount, here = false)
                if (attestedVenues.isNotEmpty() || qualification != null || dbsChecked != null || coachedLine != null) {
                    item { SectionHeader("Attested") }
                }
                items(attestedVenues, key = { "attested-${it.id}" }) { venue ->
                    LinkedSpotRow(
                        name = "Coaches at ${venue.name}",
                        subtitle = "attested by the venue",
                        onClick = { onOpenSpot(venue.id) },
                    )
                }
                listOfNotNull(coachedLine, qualification, dbsChecked).forEach { line ->
                    item {
                        Text(
                            line,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        )
                    }
                }
                if (qualification == null && dbsChecked == null) {
                    item {
                        // Said plainly, because the absence is the information:
                        // §21d shows a qualification only from the verifier, and
                        // a listing with nothing here is not a listing with
                        // something the app forgot to fetch.
                        Text(
                            "No qualification or DBS has been checked by a Skative verifier. " +
                                "Skative never shows one a coach has declared themselves.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                if (state.coachPubkey == null) {
                    item {
                        Text(
                            "Nobody has claimed this listing yet, so there is no key for a venue or a rider " +
                                "to vouch for.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }

                // §21c: the listing links out and that is all. No DM, no
                // in-app contact form, and nothing at all for a dependant
                // whose guardian's stage does not allow it.
                val contact = spot.website?.takeIf { it.isNotBlank() }
                if (contact != null) {
                    item {
                        if (state.contactAllowed) {
                            TextButton(
                                onClick = {
                                    if (!openLink(context, contact)) toastNoAppCanOpen(context)
                                },
                            ) { Text("Contact this coach") }
                        } else {
                            Text(
                                dev.forgesworn.skative.core.EventVocabulary.CONTACT_GATED_BY_SIGNET,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                // A verified owner's side of "coaches here" (§21d). Offered
                // only for the spots this rider has actually proved are
                // theirs, and only where they have not said it already --
                // which is also the only place the repository would let it
                // through.
                val coachKey = state.coachPubkey
                if (coachKey != null) {
                    val toAttest = state.myOwnedSpots.filterNot { it.id in state.venueAttestedSpotIds }
                    if (toAttest.isNotEmpty()) item { SectionHeader("Attest: coaches here") }
                    items(toAttest, key = { "attest-${it.id}" }) { mine ->
                        TextButton(
                            enabled = !state.busy,
                            onClick = { viewModel.attestCoachesHere(coachKey, mine.id) },
                        ) { Text("They coach at ${mine.name}") }
                    }

                    // The rider's side (§21d). Offered at the spots this coach
                    // is connected to -- the ones they cover and the ones a
                    // venue has attested -- because "they coached me" needs a
                    // where, and a free list of two thousand parks is not a
                    // question anybody answers.
                    val places = (state.coachCovers + attestedVenues)
                        .distinctBy { it.id }
                        .filterNot { it.id in state.saidCoachedMeAt }
                    if (places.isNotEmpty()) item { SectionHeader("They coached me") }
                    items(places, key = { "coached-${it.id}" }) { place ->
                        TextButton(
                            enabled = !state.busy,
                            onClick = {
                                coachedAfterLogin(coachKey to place.id)
                            },
                        ) { Text("They coached me at ${place.name}") }
                    }
                }

                item { SectionHeader("Spots covered") }
                if (state.coachCovers.isEmpty()) {
                    item {
                        Text(
                            "No particular spot listed. This coach travels; the website says where.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                items(state.coachCovers, key = { "covers-${it.id}" }) { covered ->
                    LinkedSpotRow(
                        name = covered.name,
                        subtitle = SpotSearch.town(covered).orEmpty(),
                        onClick = { onOpenSpot(covered.id) },
                    )
                }
            }

            // Coaching here (§21d, §21f). Three things a rider standing in a
            // car park wants in one place: who the venue says teaches here,
            // who says they do, and what is actually bookable. The first two
            // are drawn apart and worded differently, because "the venue says
            // so" and "they say so" are not the same claim and a screen that
            // levelled them would be the screen throwing away the whole point
            // of attesting anything.
            if (!state.isCoach && !state.isBrand) {
                val attested = state.attestedCoachesHere
                val selfDeclared = state.coachesHere.filterNot { self -> attested.any { it.id == self.id } }
                val lessons = state.lessonsHere
                if (attested.isNotEmpty() || selfDeclared.isNotEmpty() || lessons.isNotEmpty()) {
                    item { SectionHeader("Coaching here") }
                }
                items(attested, key = { "coach-attested-${it.id}" }) { coach ->
                    LinkedSpotRow(
                        name = coach.name,
                        subtitle = "attested by the venue",
                        onClick = { onOpenSpot(coach.id) },
                    )
                }
                items(selfDeclared, key = { "coach-says-${it.id}" }) { coach ->
                    LinkedSpotRow(
                        name = coach.name,
                        subtitle = listOfNotNull("says they coach here", SpotCoaches.formatLine(coach))
                            .joinToString(" · "),
                        onClick = { onOpenSpot(coach.id) },
                    )
                }
                if (lessons.isNotEmpty()) {
                    spotEventRows(lessons, state.eventAttendance, onOpenEvent, keyPrefix = "spot-lesson-", contactAllowed = state.contactAllowed)
                }
            }

            // Who built this park (§13). Above the timetable, because a rider
            // reading about a park wants to know whose concrete it is before
            // they want to know what is on next Tuesday.
            if (state.builtBy.isNotEmpty()) {
                item { SectionHeader("Built by") }
                items(state.builtBy, key = { "builder-${it.id}" }) { builder ->
                    LinkedSpotRow(
                        name = builder.name,
                        subtitle = listOfNotNull(
                            SpotVocabulary.label(builder.kind),
                            spot.builtYear?.toString(),
                        ).joinToString(" · "),
                        onClick = { onOpenSpot(builder.id) },
                    )
                }
            }

            // ...and the other direction, on a builder's own listing. Derived
            // from the parks, never stored here: see SpotBuilders.
            if (state.isBusiness) {
                item { SectionHeader("Parks built") }
                if (state.builtParks.isEmpty()) {
                    item {
                        Text(
                            "No park on this device credits this firm yet. " +
                                "Tag one on its edit screen and it appears here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                }
                items(state.builtParks, key = { "built-${it.id}" }) { park ->
                    LinkedSpotRow(
                        name = park.name,
                        subtitle = listOfNotNull(
                            SpotSearch.town(park),
                            park.builtYear?.toString(),
                        ).joinToString(" · "),
                        onClick = { onOpenSpot(park.id) },
                    )
                }
            }

            if (state.today.isNotEmpty()) {
                item { SectionHeader("On today") }
                // Keyed by position as well as content: a session is a
                // weekday, a time and a title with nothing unique in it, and
                // the spot editor's "Add session" happily writes two identical
                // rows -- two of those under one key is a crash rather than a
                // duplicate line.
                itemsIndexed(
                    state.today,
                    key = { index, session -> "today-$index-${session.weekday}-${session.start}" },
                ) { _, session ->
                    Text(
                        sessionLine(session),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
            }

            if (spot.sessions.isNotEmpty()) {
                item { SectionHeader("Weekly sessions") }
                itemsIndexed(
                    spot.sessions.sortedWith(compareBy({ it.weekday }, { it.start })),
                    key = { index, session -> "week-$index-${session.weekday}-${session.start}" },
                ) { _, session ->
                    Text(
                        "${weekdayName(session.weekday)} · ${sessionLine(session)}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
            }

            if (state.upcoming.isNotEmpty()) {
                item { SectionHeader("Upcoming sessions") }
                item {
                    Text(
                        "From this spot's own calendar feed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                // Position as well as content, for the weekly sessions' reason:
                // this list is somebody else's calendar file, and a feed that
                // lists the same evening twice is a feed, not an impossibility.
                itemsIndexed(
                    state.upcoming,
                    key = { index, event -> "ics-$index-${event.start}" },
                ) { _, event ->
                    Text(
                        "${formatWhen(event.start)} — ${event.summary}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
            }

            state.message?.let { message ->
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = viewModel::dismissMessage) { Text("OK") }
                    }
                }
            }

            if (state.flags.isNotEmpty()) {
                item { SectionHeader("Flags") }
                items(state.flags, key = { it.id }) { flag ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(
                            SpotVocabulary.label(flag.reason.tagValue) + if (flag.pending) " · not sent yet" else "",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (flag.note.isNotBlank()) {
                            Text(flag.note, style = MaterialTheme.typography.bodySmall)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${shortKey(flag.authorPubkey)} · ${formatDate(flag.createdAt)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            if (flag.authorPubkey.equals(state.me, ignoreCase = true)) {
                                TextButton(onClick = { viewModel.removeFlag(flag.id) }) { Text("Withdraw") }
                            }
                        }
                        state.flagReplies.filter { it.flagEventId == flag.id }.forEach { reply ->
                            Column(Modifier.padding(start = 16.dp, top = 4.dp)) {
                                Text(reply.note, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "Owner's reply · ${shortKey(reply.authorPubkey)}" +
                                        if (reply.pending) " · not sent yet" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        // Only an owner, and only on a flag that has actually
                        // been published: a reply points at an event id, and a
                        // flag still in somebody's outbox has none to point at.
                        if (state.iAmOwner && !flag.pending) {
                            var reply by remember(flag.id) { mutableStateOf("") }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = reply,
                                    onValueChange = { reply = it },
                                    label = { Text("Reply as the owner") },
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        viewModel.replyToFlag(flag.id, reply)
                                        reply = ""
                                    },
                                    enabled = reply.isNotBlank(),
                                ) { Text("Send") }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }

            // §25e: one line per trick, the earliest landed claim this device
            // knows of at this exact spot -- own or a friend's Public one.
            // Never "first ever": the app only knows what it has synced.
            if (state.firstOnSkative.isNotEmpty()) {
                item { SectionHeader("First landed here") }
                items(state.firstOnSkative, key = { "first-${it.sportId}-${it.trickId}" }) { entry ->
                    Text(
                        "First on Skative: ${entry.label} by ${entry.riderName}, ${entry.date}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
            }

            // The one row the player pages for this spot ([SpotShelves]): the
            // rider's clips here, every sport's, newest first.
            SpotShelves.yourClipsHere(state.myClaims, yourClipsTitle).firstOrNull()?.let { shelf ->
                val claimsById = state.myClaims.associateBy { it.claim.id }
                item { SectionHeader(shelf.title) }
                item {
                    LazyRow(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
                    ) {
                        items(shelf.items, key = { it }) { claimId ->
                            val detail = claimsById[claimId] ?: return@items
                            ClipCard(
                                title = detail.claim.label,
                                width = ClipCardWidth.COMPACT,
                                onClick = { onOpenDeck(PlayerDeck.spot(spotId, detail.claim.id)) },
                                badge = { OutcomeBadge(detail.claim.outcome) },
                            ) {
                                // The caption names it: described again, TalkBack said it twice.
                                ClipPicture(state.myStickerPaths[claimId]?.let { File(it) }, null)
                            }
                        }
                    }
                }
            }

            if (state.friendsNearby.isNotEmpty()) {
                item {
                    SectionHeader(if (state.friendsMatchedBySpotId) "Friends' clips at this spot" else "Friends' clips near here")
                }
                item {
                    Text(
                        if (state.friendsMatchedBySpotId) {
                            "These claims name this spot directly."
                        } else {
                            "A claim only ever carries a 5 km geohash by default, so these are near this spot rather than at it."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                items(state.friendsNearby, key = { it.address }) { remote ->
                    // A Blur from the report filter hides the row's words until Show.
                    FlagGate(
                        itemKey = ReportItems.key(remote),
                        verdict = state.friendVerdicts[remote.address] ?: Verdict.Show,
                        contentWarningU18 = remote.contentWarningU18,
                    ) {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                            Text(remote.title, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${shortKey(remote.authorPubkey)}${remote.performed?.let { " · $it" }.orEmpty()}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider()
                }
            }

            if (state.history.size > 1) {
                item { SectionHeader("Edit history") }
                items(state.history, key = { it.author }) { entry ->
                    Text(
                        "${entry.name} — ${tierLabel(entry.tier)} ${shortKey(entry.author)} · ${formatDate(entry.createdAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }

    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && showFlagSheet) {
        FlagSheet(
            onDismiss = { showFlagSheet = false },
            onFlag = { reason, note ->
                viewModel.flag(reason, note)
                showFlagSheet = false
            },
        )
    }

    // Withdrawing is not undoing a publish: on a seeded spot it puts the
    // shipped directory entry back over whatever the rider had typed, and
    // there is no copy of their version anywhere afterwards. That is worth a
    // question before it happens rather than a snackbar after.
    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && confirmWithdraw) {
        val seeded = state.spot?.isSeeded == true
        AlertDialog(
            onDismissRequest = { confirmWithdraw = false },
            title = { Text("Withdraw your record?") },
            text = {
                Text(
                    if (seeded) {
                        "The relays are asked to drop your record, and this spot goes back to the " +
                            "entry Skative ships: your own name, opening times and notes for it are " +
                            "replaced and cannot be got back. Anything you have already published " +
                            "about it may already be on somebody else's phone."
                    } else {
                        "The relays are asked to drop your record. Your own copy of the spot stays " +
                            "on this phone, but anything already published may be on somebody " +
                            "else's phone and cannot be recalled from there."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !state.busy,
                    onClick = {
                        confirmWithdraw = false
                        viewModel.withdrawRecord()
                    },
                ) { Text("Withdraw") }
            },
            dismissButton = {
                TextButton(onClick = { confirmWithdraw = false }) { Text("Keep it") }
            },
        )
    }
}

@Composable
private fun Header(spot: Spot, openNow: Boolean?, logoUrl: String? = null) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            logoUrl?.let { url ->
                AsyncImage(
                    model = url,
                    contentDescription = "${spot.name} logo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)),
                )
            }
            Text(spot.name, style = MaterialTheme.typography.headlineSmall)
        }
        SpotSearch.town(spot)?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 8.dp)) {
            SuggestionChip(onClick = {}, label = { Text(SpotVocabulary.label(spot.kind)) })
            spot.sports.forEach { SuggestionChip(onClick = {}, label = { Text("${sportIcon(it)} ${SpotVocabulary.label(it)}") }) }
            spot.features.forEach { SuggestionChip(onClick = {}, label = { Text(SpotVocabulary.label(it)) }) }
            spot.surface?.let { SuggestionChip(onClick = {}, label = { Text(SpotVocabulary.label(it)) }) }
            spot.access?.let { SuggestionChip(onClick = {}, label = { Text(SpotVocabulary.label(it)) }) }
            if (spot.indoor == true) SuggestionChip(onClick = {}, label = { Text("Indoor") })
            if (spot.lit == true) SuggestionChip(onClick = {}, label = { Text("Floodlit") })
            spot.areaM2?.let { SuggestionChip(onClick = {}, label = { Text("$it m²") }) }
            if (spot.status != "open") {
                SuggestionChip(onClick = {}, label = { Text(SpotVocabulary.label(spot.status)) })
            }
        }
        // The free-text half of what a shop stocks (§17). The brands with
        // listings are chips of their own below the header, because those go
        // somewhere and these do not.
        spot.brands?.takeIf { it.isNotBlank() }?.let {
            Text("Also stocks: $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        }
        Hours(spot.hours, openNow)
        spot.phone?.takeIf { it.isNotBlank() }?.let { number ->
            Text(
                number,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clickable {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${number.filter { c -> c.isDigit() || c == '+' }}")))
                        }.onFailure { toastNoAppCanOpen(context) }
                    },
            )
        }
        spot.website?.let { url ->
            Text(
                url,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable {
                    if (!openLink(context, url)) toastNoAppCanOpen(context)
                },
            )
        }
        if (spot.prices.isNotEmpty()) {
            Text("Prices", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp))
            spot.prices.forEach { price ->
                Text(
                    listOfNotNull(
                        "${price.label}: ${money(price.amount, price.currency)}",
                        price.note?.takeIf { it.isNotBlank() },
                    ).joinToString(" — "),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        spot.description?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        }
        Text(
            sourceLine(spot),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun Actions(
    spot: Spot,
    hasOwnRecord: Boolean,
    onEdit: (String) -> Unit,
    onAddClipHere: (spotId: String, sports: List<String>) -> Unit,
    onFlag: () -> Unit,
    onWithdraw: () -> Unit,
    busy: Boolean,
    onAddPhoto: () -> Unit,
    onClaim: () -> Unit,
    iAmOwner: Boolean,
    isBusiness: Boolean,
    onAddEvent: () -> Unit,
) {
    val context = LocalContext.current
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Nobody lands a trick at a ramp manufacturer's registered office, so
        // a business gets the actions that make sense for one and not the two
        // that do not.
        if (!isBusiness) {
            Button(onClick = { onAddClipHere(spot.id, spot.sports) }) {
                Icon(Icons.Filled.Videocam, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(" Add a clip here")
            }
        }
        spot.coordinates()?.let { (lat, lon) ->
            OutlinedButton(
                onClick = {
                    val label = Uri.encode(spot.name)
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lon?q=$lat,$lon($label)"))
                    runCatching { context.startActivity(intent) }.onFailure { toastNoAppCanOpen(context) }
                },
            ) {
                Icon(Icons.Filled.Map, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(" Open in maps")
            }
        }
        OutlinedButton(onClick = { onEdit(spot.id) }) {
            Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(if (iAmOwner) " Edit as the owner" else " Edit")
        }
        if (!iAmOwner) {
            OutlinedButton(onClick = onClaim) {
                Icon(Icons.Filled.Verified, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(if (isBusiness) " Claim this business" else " Claim this park or shop")
            }
        }
        // Available to anyone, not only to a verified owner (§13): a rider who
        // runs the Saturday session should not have to wait for the park to
        // claim its listing. "Official" is what an owner's event gets instead.
        OutlinedButton(onClick = onAddEvent) {
            Icon(Icons.Filled.Event, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(if (iAmOwner) " Add an official event" else " Add an event")
        }
        OutlinedButton(onClick = onAddPhoto) {
            Icon(Icons.Filled.AddAPhoto, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(" Add photo")
        }
        OutlinedButton(onClick = onFlag) {
            Icon(Icons.Filled.Flag, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(" Flag this spot")
        }
        if (hasOwnRecord) {
            // A rider who published an edit by mistake needs a way back, the
            // same way a shared claim does. Guarded by [busy] because the
            // second tap of a double tap would run the whole withdraw again
            // over a record that is already going.
            OutlinedButton(onClick = onWithdraw, enabled = !busy) {
                Icon(Icons.Filled.Undo, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(" Withdraw my record")
            }
        }
    }
}

/**
 * A row that goes to another spot: a park's builder, or a builder's park (§13).
 *
 * Its own composable rather than a `SpotRow`, because neither side has a
 * distance to the rider or a flag count -- what a reader wants is the name and
 * one line saying why it is on this screen.
 */
/**
 * One rider asking to ride for the brand (decisions-v0.2 §17).
 *
 * Approve publishes the brand's own attestation, with a level, because the
 * level is the brand's word and not the asker's. Ignore publishes nothing at
 * all: the ask was private, so a refusal is private too, and a rider who is
 * told nothing has not been told no in public.
 */
@Composable
private fun SponsorRequestRow(
    riderKey: String,
    note: String,
    busy: Boolean,
    onApprove: (String?) -> Unit,
    onIgnore: () -> Unit,
) {
    var level by remember { mutableStateOf(SponsorAttestation.LEVELS.first()) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(riderKey, style = MaterialTheme.typography.titleSmall)
        if (note.isNotBlank()) {
            Text(note, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SponsorAttestation.LEVELS.forEach { option ->
                FilterChip(
                    selected = level == option,
                    onClick = { level = option },
                    label = { Text(SpotVocabulary.label(option)) },
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onApprove(level) }, enabled = !busy) { Text("Approve") }
            TextButton(onClick = onIgnore) { Text("Ignore") }
        }
    }
}

@Composable
private fun LinkedSpotRow(name: String, subtitle: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        if (subtitle.isNotBlank()) {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    HorizontalDivider()
}

/**
 * The five reasons of §12 and a note.
 *
 * Deliberately a flag rather than an edit: "this is closed" from a stranger
 * should not silently rewrite a park's record, and somebody who is standing
 * there can pick it up.
 */
@Composable
fun FlagSheet(onDismiss: () -> Unit, onFlag: (SpotFlagReason, String) -> Unit) {
    val sheetState = rememberModalBottomSheetState()
    var reason by remember { mutableStateOf(SpotFlagReason.OUTDATED) }
    // rememberSaveable (small opportunities, review round 6): the note is
    // the one field here worth typing more than a word into.
    var note by rememberSaveable { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
            Text("What is wrong with this spot?", style = MaterialTheme.typography.titleMedium)
            Text(
                "A flag never changes the record — it marks it for whoever fixes it next.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 12.dp),
            ) {
                SpotFlagReason.entries.forEach { candidate ->
                    androidx.compose.material3.FilterChip(
                        selected = reason == candidate,
                        onClick = { reason = candidate },
                        label = { Text(SpotVocabulary.label(candidate.tagValue)) },
                    )
                }
            }
            OutlinedTextField(
                value = note,
                onValueChange = { note = it },
                label = { Text("Note (optional)") },
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { onFlag(reason, note) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            ) { Text("Send flag") }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

private fun sourceLine(spot: Spot): String = when (spot.source) {
    SpotVocabulary.SOURCE_OSM -> "From OpenStreetMap, ODbL. ${spot.sourceRef.orEmpty()}"
    SpotVocabulary.SOURCE_CLASSIC -> "A classic, hand-curated."
    // §13: written by us from the firm's own website, never copied from it.
    SpotVocabulary.SOURCE_CURATED -> "Hand-curated from the business's own website."
    else -> "Added by a rider."
}

private fun tierLabel(tier: SpotAuthorTier): String = when (tier) {
    SpotAuthorTier.OWNER -> "the verified owner"
    SpotAuthorTier.SELF -> "you"
    SpotAuthorTier.FRIEND -> "a friend"
    SpotAuthorTier.ANYONE -> "someone"
}

internal fun shortKey(pubkey: String): String =
    if (pubkey.length <= 12) pubkey else pubkey.take(6) + "…" + pubkey.takeLast(4)

/**
 * The hours, read if they can be read and shown raw if they cannot (§12).
 *
 * "Open now" is only claimed when [OpeningHours] actually understood the
 * string. An unparsed timetable prints itself and says nothing about now,
 * because a wrong "Open" sends somebody to a padlocked gate.
 */
@Composable
private fun Hours(raw: String?, openNow: Boolean?) {
    val hours = raw?.takeIf { it.isNotBlank() }?.let { OpeningHours.parse(it) } ?: return
    Column(Modifier.padding(top = 8.dp)) {
        when (openNow) {
            true -> Text("Open now", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            false -> Text("Closed now", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
            null -> Unit
        }
        hours.describe().forEach {
            Text(it, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** "18:00–20:00 Scooter night 🛴", with whichever of those the session has. */
private fun sessionLine(session: SpotSession): String = listOfNotNull(
    "${session.start}–${session.end}",
    session.title.takeIf { it.isNotBlank() },
    session.sports.takeIf { it.isNotEmpty() }?.joinToString(" ") { sportIcon(it) },
    session.price?.takeIf { it.isNotBlank() },
).joinToString(" · ")

private val WEEKDAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")

internal fun weekdayName(weekday: Int): String = WEEKDAYS.getOrElse(weekday - 1) { "?" }

/** "12.00" and "GBP" as "£12.00": the three currencies a GB directory sees. */
internal fun money(amount: String, currency: String): String = when (currency.uppercase()) {
    "GBP" -> "£$amount"
    "EUR" -> "€$amount"
    "USD" -> "$$amount"
    else -> "$amount $currency"
}

private fun formatWhen(instant: java.time.Instant): String =
    SimpleDateFormat("EEE d MMM, HH:mm", Locale.UK).format(Date(instant.toEpochMilli()))

internal fun formatDate(epochSeconds: Long): String =
    if (epochSeconds <= 0) "" else SimpleDateFormat("d MMM yyyy", Locale.UK).format(Date(epochSeconds * 1000))
