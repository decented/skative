package dev.forgesworn.skative.share

import android.app.Application
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.GoalFact
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickListFilter
import dev.forgesworn.skative.core.TrickListGrouping
import dev.forgesworn.skative.core.TrickStatuses
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.home.StickerCardUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Makes the files a rider shares from their bag (§25b, §25f), into [SharedOut]. Everything runs on
 * `Dispatchers.Default`; the caller hands the returned file to `sendFile`.
 */
class BagSharer(private val application: Application) {

    private val container = SkativeContainer.get(application)

    private fun riderName(): String? = ShareNames.riderName(
        container.identity.profile.value.displayName,
        container.identity.signetConnection.value?.personaName,
    )

    private fun bagTitle(sport: Sport): String {
        val name = riderName()
        return if (name == null) {
            application.getString(R.string.share_bag_title_mine, sport.displayName)
        } else {
            application.getString(R.string.share_bag_title_named, name, sport.displayName)
        }
    }

    /** The paper bag for [sport]: every trick in the catalogue, ticked from the rider's claims (§25f). */
    suspend fun paperBag(sport: Sport, today: LocalDate = LocalDate.now()): File = withContext(Dispatchers.Default) {
        val catalogue = container.catalogue.catalogue(sport)
        val claims = container.scrapbook.observeClaims(sport).first()
        val goals = container.scrapbook.observeGoals(sport).first()
        val settings = container.progressionPreferences.settings.first()
        val rows = TrickStatuses.forSport(
            catalogue,
            claims.map { it.toFact() },
            goals.map { GoalFact(it.trickId, it.contextId, it.createdAt) },
            settings,
        )
        val counts = BagShareContent.paperCounts(rows)
        val families = BagShareContent.paperFamilies(TrickListGrouping.group(rows, TrickListFilter.ALL))
        val printed = today.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault()))

        val layout = PaperBagLayoutMaths.layout(
            families = families,
            inTheBagCount = settings.inTheBagCount,
            title = bagTitle(sport),
            subtitle = application.getString(
                R.string.ux_share_paper_counts,
                printed,
                application.resources.getQuantityString(R.plurals.ux_tricks_in_the_bag, counts.inTheBag, counts.inTheBag),
                application.resources.getQuantityString(R.plurals.ux_tricks_landed, counts.landed, counts.landed),
            ),
            landedLabel = application.getString(R.string.share_paper_landed),
            bagLabel = application.getString(R.string.share_paper_in_the_bag),
            continued = application.getString(R.string.share_paper_continued),
            measure = PaperBagPdfWriter.measure,
        )
        val file = SharedOut.fileFor(application, ShareNames.bagFile(sport.id, today, "pdf"))
        PaperBagPdfWriter.write(layout, file, application.getString(R.string.share_paper_footer)) { page, pages ->
            application.getString(R.string.share_paper_page, page, pages)
        }
        file
    }

    /** The bag as a picture (§25b), from the Bag's own in-the-bag and landed cards. */
    suspend fun bagPicture(
        sport: Sport,
        inTheBag: List<StickerCardUi>,
        landed: List<StickerCardUi>,
        today: LocalDate = LocalDate.now(),
    ): File = withContext(Dispatchers.Default) {
        val selection = ShareLayout.selectTiles(inTheBag, landed)
        val content = BagImageContent(
            title = bagTitle(sport),
            subtitle = application.getString(
                R.string.ux_share_picture_counts,
                application.resources.getQuantityString(R.plurals.ux_variants_in_the_bag, inTheBag.size, inTheBag.size),
                application.resources.getQuantityString(R.plurals.ux_variants_landed, landed.size, landed.size),
            ),
            tiles = BagShareContent.pictureTiles(
                selection.shown,
                application.getString(R.string.share_badge_in_the_bag),
                application.getString(R.string.share_badge_landed),
            ),
            moreLine = selection.more.takeIf { it > 0 }?.let { application.getString(R.string.share_more, it) },
        )
        val bitmap = BagImageRenderer.render(content)
        try {
            val file = SharedOut.fileFor(application, ShareNames.bagFile(sport.id, today, "png"))
            BagImageRenderer.writePng(bitmap, file)
            file
        } finally {
            bitmap.recycle()
        }
    }
}
