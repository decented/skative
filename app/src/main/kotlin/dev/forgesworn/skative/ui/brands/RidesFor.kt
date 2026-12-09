@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.brands

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.SponsorshipView

/** One brand a rider rides for, with whatever this device can put to the id. */
data class RidesForUi(
    val brandId: String,
    val name: String,
    val logoUrl: String?,
    val level: String?,
)

/**
 * Every sponsorship this device holds, for a screen that names several riders.
 *
 * A composable read of one shared flow rather than a field on each of the six
 * view models that want it -- the badge next door is built the same way and
 * for the same reason: "rides for" is a fact about a pubkey, not about any one
 * screen, and threading it through six state classes would be six places for
 * it to go stale.
 *
 * The brand's name and logo are resolved against the directory here, so a
 * brand this device has never heard of shows its id rather than nothing: the
 * sponsorship is proved either way, and hiding it because the listing has not
 * landed would be the app doubting a brand's own signature.
 */
@Composable
fun rememberSponsorships(): Map<String, List<RidesForUi>> {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    val sponsorships by container.sponsorships.observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val brands by container.spots.observeBrands()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val byId = remember(brands) { brands.associateBy { it.id.lowercase() } }
    return remember(sponsorships, byId) {
        sponsorships.mapValues { (_, list) -> list.map { it.toUi(byId) } }
    }
}

/** The same, for one rider: the Identity screen and a friend's detail. */
@Composable
fun rememberSponsorships(pubkey: String): List<RidesForUi> =
    rememberSponsorships()[pubkey.lowercase()].orEmpty()

/**
 * The rider's own, for the screens that show their own clip and never say
 * whose it is because the answer is always the same.
 */
@Composable
fun rememberMySponsorships(): List<RidesForUi> {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context.applicationContext) }
    val me by container.signers.activePubkey.collectAsStateWithLifecycle()
    return rememberSponsorships(me.orEmpty())
}

private fun SponsorshipView.toUi(byId: Map<String, Spot>): RidesForUi {
    val listing = byId[brandId.lowercase()]
    return RidesForUi(
        brandId = brandId,
        name = listing?.name ?: brandId.removePrefix("brand:"),
        logoUrl = listing?.photos?.firstOrNull(),
        level = level,
    )
}

/**
 * "Rides for X", wherever a rider is named (decisions-v0.2 §17).
 *
 * Deliberately unlike the "Tagged brands" chips on a clip. A tag is the
 * rider's own word about whose board is in the shot and needs nobody's
 * corroboration; this is a brand's word about a rider, and §17 keeps the two
 * visually distinct so that reading one as the other is not possible. This is
 * the one with the logo, the primary colour and the words "Rides for".
 *
 * It renders nothing at all when there is nothing proved -- which is the
 * normal case, and is what "a rider's own statement is never displayed as
 * sponsorship" looks like on a screen: a rider who has said they ride for
 * somebody, and whom nobody has confirmed, looks exactly like a rider who has
 * said nothing.
 */
@Composable
fun RidesForRow(
    sponsorships: List<RidesForUi>,
    modifier: Modifier = Modifier,
    onOpenBrand: ((String) -> Unit)? = null,
    compact: Boolean = false,
) {
    if (sponsorships.isEmpty()) return
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        sponsorships.forEach { brand ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = if (onOpenBrand == null) {
                    Modifier
                } else {
                    Modifier.clickable { onOpenBrand(brand.brandId) }
                },
            ) {
                brand.logoUrl?.let { url ->
                    AsyncImage(
                        model = url,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(if (compact) 14.dp else 18.dp).clip(RoundedCornerShape(3.dp)),
                    )
                }
                Text(
                    text = brand.level
                        ?.let { stringResource(R.string.rides_for_level, brand.name, it) }
                        ?: stringResource(R.string.rides_for, brand.name),
                    style = if (compact) {
                        MaterialTheme.typography.labelSmall
                    } else {
                        MaterialTheme.typography.labelMedium
                    },
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
