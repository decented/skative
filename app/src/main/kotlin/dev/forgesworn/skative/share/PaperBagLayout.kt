package dev.forgesworn.skative.share

/** One trick on the paper bag: its name, difficulty, and the most distinct landed clips of any one variant (§25f). */
data class PaperRow(val name: String, val difficulty: Int, val bestLandedCount: Int)

/** A family of tricks under its own heading. */
data class PaperFamily(val name: String, val rows: List<PaperRow>)

/** Which boxes are ticked on a row: the Landed box, and how many of the "In the bag" boxes. */
data class PaperTicks(val landed: Boolean, val bag: Int)

/** Where each column sits on a page, in points. */
data class PaperColumns(
    val nameLeft: Float,
    val nameWidth: Float,
    val difficultyRight: Float,
    /** The boxes with a top of 0: a row adds its own top, plus [PaperBagLayoutMaths.BOX_TOP_OFFSET]. */
    val landedBox: ShareRect,
    val bagBoxes: List<ShareRect>,
    /** Column headings are centred on these x positions, at each page's [PaperPage.labelBaseline]. */
    val landedLabelX: Float,
    val bagLabelX: Float,
    val landedLabel: String,
    val bagLabel: String,
)

sealed interface PaperItem {
    /** A family heading; [y] is its top. */
    data class Heading(val text: String, val y: Float) : PaperItem

    /** A trick row; [y] is its top and [name] is already cut to fit. */
    data class Row(val name: String, val difficulty: Int, val ticks: PaperTicks, val y: Float) : PaperItem
}

data class PaperPage(
    val index: Int,
    val hasHeader: Boolean,
    /** Baseline of the column labels, repeated on every page. */
    val labelBaseline: Float,
    val items: List<PaperItem>,
)

/** The whole paper bag: its columns, its header lines (first page) and its pages. */
data class PaperBagLayout(
    val columns: PaperColumns,
    val title: PlacedText,
    val subtitle: PlacedText,
    val pages: List<PaperPage>,
)

/**
 * The paper bag (§25f): A5 portrait, 24 pt margins, grouped by family, one row per trick
 * with a Landed box and as many "In the bag" boxes as the rider's setting. Pure.
 */
object PaperBagLayoutMaths {

    const val PAGE_WIDTH = 420f
    const val PAGE_HEIGHT = 595f
    const val MARGIN = 24f
    const val TEXT_SIZE = 9f
    const val LABEL_SIZE = 7.5f
    const val HEADING_SIZE = 10.5f
    const val TITLE_SIZE = 16f
    const val SUBTITLE_SIZE = 9f
    const val FOOTER_SIZE = 8f
    const val BOX = 9f
    const val BOX_GAP = 4f
    const val ROW_PITCH = 14f
    const val HEADING_HEIGHT = 20f
    const val FAMILY_GAP = 8f

    /** Where the footer text sits. */
    const val FOOTER_BASELINE = PAGE_HEIGHT - MARGIN
    private const val BODY_BOTTOM = FOOTER_BASELINE - 14f
    /** A row's boxes sit this far below its top, and its text baseline this far. */
    const val BOX_TOP_OFFSET = 2.5f
    const val TEXT_BASELINE_OFFSET = 9.5f
    private const val LABEL_HEIGHT = 16f
    private const val COLUMN_GAP = 10f
    private const val DIFFICULTY_WIDTH = 12f

    const val LANDED_LABEL = "Landed"
    const val BAG_LABEL = "In the bag"

    fun ticksFor(bestLandedCount: Int, inTheBagCount: Int): PaperTicks =
        PaperTicks(landed = bestLandedCount >= 1, bag = bestLandedCount.coerceIn(0, inTheBagCount))

    /**
     * The columns for [inTheBagCount] "In the bag" boxes. [landedLabel] and [bagLabel] are the column
     * headings (so a translation can widen their columns).
     */
    fun columns(
        inTheBagCount: Int,
        landedLabel: String,
        bagLabel: String,
        measure: TextMeasure,
    ): PaperColumns {
        val right = PAGE_WIDTH - MARGIN
        val blockWidth = inTheBagCount * BOX + (inTheBagCount - 1).coerceAtLeast(0) * BOX_GAP
        val bagColumnWidth = maxOf(blockWidth, measure(bagLabel, LABEL_SIZE))
        val bagColumnLeft = right - bagColumnWidth
        val firstBox = bagColumnLeft + (bagColumnWidth - blockWidth) / 2f
        val boxTop = 0f // rows add their own top
        val bagBoxes = (0 until inTheBagCount).map { i ->
            val left = firstBox + i * (BOX + BOX_GAP)
            ShareRect(left, boxTop, left + BOX, boxTop + BOX)
        }

        val landedColumnWidth = maxOf(BOX, measure(landedLabel, LABEL_SIZE))
        val landedColumnRight = bagColumnLeft - COLUMN_GAP
        val landedColumnLeft = landedColumnRight - landedColumnWidth
        val landedBox = ShareRect(landedColumnLeft + (landedColumnWidth - BOX) / 2f, boxTop, landedColumnLeft + (landedColumnWidth + BOX) / 2f, boxTop + BOX)

        val difficultyRight = landedColumnLeft - COLUMN_GAP
        val nameRight = difficultyRight - DIFFICULTY_WIDTH - 6f
        return PaperColumns(
            nameLeft = MARGIN,
            nameWidth = nameRight - MARGIN,
            difficultyRight = difficultyRight,
            landedBox = landedBox,
            bagBoxes = bagBoxes,
            landedLabelX = landedBox.centreX,
            bagLabelX = bagColumnLeft + bagColumnWidth / 2f,
            landedLabel = landedLabel,
            bagLabel = bagLabel,
        )
    }

    /**
     * Lay [families] out on as many pages as it takes.
     *
     * A family heading never sits alone at the foot of a page: it moves to the next page with its
     * first row. A family that runs over a page repeats its heading, with [continued] after it.
     */
    fun layout(
        families: List<PaperFamily>,
        inTheBagCount: Int,
        title: String,
        subtitle: String,
        landedLabel: String,
        bagLabel: String,
        continued: String,
        measure: TextMeasure,
    ): PaperBagLayout {
        val contentWidth = PAGE_WIDTH - 2 * MARGIN
        val titleFit = ShareText.fit(title, contentWidth, TITLE_SIZE, 11f, measure)
        val titleLine = PlacedText(titleFit.text, titleFit.sizePx, MARGIN, MARGIN + titleFit.sizePx)
        val subtitleText = ShareText.ellipsize(subtitle, contentWidth, SUBTITLE_SIZE, measure)
        val subtitleLine = PlacedText(subtitleText, SUBTITLE_SIZE, MARGIN, titleLine.baseline + 4f + SUBTITLE_SIZE)

        val firstBodyTop = subtitleLine.baseline + 14f
        val laterBodyTop = MARGIN

        fun labelBaselineFor(bodyTop: Float) = bodyTop + LABEL_SIZE
        val columns = columns(inTheBagCount, landedLabel, bagLabel, measure)

        val pages = mutableListOf<PaperPage>()
        var items = mutableListOf<PaperItem>()
        var bodyTop = firstBodyTop
        var y = bodyTop + LABEL_HEIGHT
        var pageIndex = 0

        fun closePage() {
            pages += PaperPage(pageIndex, hasHeader = pageIndex == 0, labelBaseline = labelBaselineFor(bodyTop), items = items)
            pageIndex++
            items = mutableListOf()
            bodyTop = laterBodyTop
            y = bodyTop + LABEL_HEIGHT
        }

        fun atTop() = items.isEmpty()

        families.filter { it.rows.isNotEmpty() }.forEach { family ->
            fun headingNeeds() = (if (atTop()) 0f else FAMILY_GAP) + HEADING_HEIGHT + ROW_PITCH
            fun placeHeading(text: String) {
                if (!atTop()) y += FAMILY_GAP
                items += PaperItem.Heading(text, y)
                y += HEADING_HEIGHT
            }

            if (y + headingNeeds() > BODY_BOTTOM) closePage()
            placeHeading(headingText(family.name, measure, contentWidth))

            family.rows.forEach { row ->
                if (y + ROW_PITCH > BODY_BOTTOM) {
                    closePage()
                    placeHeading(headingText("${family.name} ($continued)", measure, contentWidth))
                }
                items += PaperItem.Row(
                    name = ShareText.ellipsize(row.name, columns.nameWidth, TEXT_SIZE, measure),
                    difficulty = row.difficulty,
                    ticks = ticksFor(row.bestLandedCount, inTheBagCount),
                    y = y,
                )
                y += ROW_PITCH
            }
        }
        // The last page, even if there were no tricks: a blank paper bag is still a page.
        pages += PaperPage(pageIndex, hasHeader = pageIndex == 0, labelBaseline = labelBaselineFor(bodyTop), items = items)
        return PaperBagLayout(columns, titleLine, subtitleLine, pages)
    }

    private fun headingText(text: String, measure: TextMeasure, width: Float) =
        ShareText.ellipsize(text, width, HEADING_SIZE, measure)
}
