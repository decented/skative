package dev.forgesworn.skative.share

import kotlin.math.max
import kotlin.math.min

/**
 * The maths behind everything Skative draws to share (§25b, §25f, §37a): the
 * bag as a picture, the paper bag, a title card.
 *
 * Plain Kotlin, no `android.graphics`, so the layout is unit-tested on the JVM
 * and the renderers only do what this says. Text width comes from a [TextMeasure]
 * injected by the caller: a `Paint` on a phone, a fake in tests.
 */
typealias TextMeasure = (text: String, sizePx: Float) -> Float

/** A rectangle in whatever unit the page uses (pixels for a Bitmap, points for the PDF). */
data class ShareRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centreX: Float get() = (left + right) / 2f
    val centreY: Float get() = (top + bottom) / 2f
}

/** Text that has been made to fit: what to draw, and at what size. */
data class FittedText(val text: String, val sizePx: Float)

/** A line of text with the point it is drawn from (left edge, or centre for a centred line) and its baseline. */
data class PlacedText(val text: String, val sizePx: Float, val x: Float, val baseline: Float)

object ShareText {

    const val ELLIPSIS = "…"

    /** [text], cut with an ellipsis if it is wider than [maxWidth] at [sizePx]. */
    fun ellipsize(text: String, maxWidth: Float, sizePx: Float, measure: TextMeasure): String {
        if (measure(text, sizePx) <= maxWidth) return text
        var end = text.length
        while (end > 0) {
            end--
            val candidate = text.substring(0, end).trimEnd() + ELLIPSIS
            if (measure(candidate, sizePx) <= maxWidth) return candidate
        }
        return ELLIPSIS
    }

    /**
     * One line that fits [maxWidth]: shrunk in steps from [startSize] towards
     * [minSize], then, if still too wide at the minimum, cut with an ellipsis.
     */
    fun fit(text: String, maxWidth: Float, startSize: Float, minSize: Float, measure: TextMeasure): FittedText {
        var size = startSize
        while (size > minSize && measure(text, size) > maxWidth) size = max(minSize, size * 0.92f)
        return FittedText(ellipsize(text, maxWidth, size, measure), size)
    }

    /**
     * [text] broken into at most [maxLines] lines no wider than [maxWidth], at
     * word boundaries. If it does not all fit, the last line ends in an ellipsis.
     */
    fun wrap(text: String, maxWidth: Float, sizePx: Float, maxLines: Int, measure: TextMeasure): List<String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || maxLines < 1) return emptyList()
        val lines = mutableListOf<String>()
        var current = ""
        for ((index, word) in words.withIndex()) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (current.isEmpty() || measure(candidate, sizePx) <= maxWidth) {
                current = candidate
            } else if (lines.size == maxLines - 1) {
                // Out of lines: everything left goes on the last one, and is cut.
                lines += (listOf(current) + words.drop(index)).joinToString(" ")
                return lines.map { ellipsize(it, maxWidth, sizePx, measure) }
            } else {
                lines += current
                current = word
            }
        }
        lines += current
        // A single word wider than a whole line is cut too.
        return lines.map { ellipsize(it, maxWidth, sizePx, measure) }
    }

    /** The power-of-two `inSampleSize` that decodes an image no smaller than [target] on its short side. */
    fun sampleSize(width: Int, height: Int, target: Int): Int {
        var sample = 1
        val short = min(width, height)
        while (short / (sample * 2) >= target) sample *= 2
        return sample
    }
}

/** A sticker tile's badge: [kind] picks the fill, [label] is the words (from strings.xml, so the renderer needs no Context). */
data class TileBadge(val kind: Kind, val label: String) {
    enum class Kind { IN_THE_BAG, LANDED }
}

/** A badge pill, laid out: the pill, and where its label is drawn. */
data class BadgeLayout(val pill: ShareRect, val cornerRadius: Float, val label: String, val textSize: Float, val textX: Float, val textBaseline: Float)

/** One sticker tile, laid out (§25b: the Bag's card, drawn). */
data class TileLayout(
    val image: ShareRect,
    val cornerRadius: Float,
    val title: PlacedText,
    val subtitle: PlacedText?,
    val badge: BadgeLayout?,
    val outerCorner: Float,
)

/** The bag as a picture, laid out. */
data class BagImageLayout(
    val width: Int,
    val height: Int,
    val title: PlacedText,
    val subtitle: PlacedText,
    val tiles: List<ShareRect>,
    val overflow: PlacedText?,
)

/** A title card: Ink, with the label centred under a short Accent rule. */
data class TitleCardLayout(val rule: ShareRect, val lines: List<PlacedText>)

object ShareLayout {

    // ---- the tile ------------------------------------------------------

    /** A tile is drawn at this width and everything in it scales from it. */
    private const val TILE_REFERENCE_WIDTH = 312f
    private const val TILE_TEXT_BLOCK = 92f

    /** The height of a tile [tileWidth] wide: the square sticker, then two lines of text. */
    fun tileHeight(tileWidth: Float): Float = tileWidth + TILE_TEXT_BLOCK * tileWidth / TILE_REFERENCE_WIDTH

    /** The tile inside [rect]: a square sticker on top, then the title and the context line, with the badge top-right. */
    fun tile(rect: ShareRect, title: String, subtitle: String?, badgeLabel: String?, measure: TextMeasure): TileLayout {
        val s = rect.width / TILE_REFERENCE_WIDTH
        val pad = 14f * s
        val image = ShareRect(rect.left, rect.top, rect.right, rect.top + rect.width)
        val textWidth = rect.width - 2 * pad

        val titleFit = ShareText.fit(title, textWidth, 28f * s, 20f * s, measure)
        val titleBaseline = image.bottom + pad + titleFit.sizePx * 0.85f
        val titleLine = PlacedText(titleFit.text, titleFit.sizePx, rect.left + pad, titleBaseline)

        val subtitleLine = subtitle?.takeIf { it.isNotBlank() }?.let {
            val fit = ShareText.fit(it, textWidth, 22f * s, 16f * s, measure)
            PlacedText(fit.text, fit.sizePx, rect.left + pad, titleBaseline + 8f * s + fit.sizePx * 0.9f)
        }

        val badge = badgeLabel?.let { label ->
            val textSize = 20f * s
            val padH = 12f * s
            val padV = 6f * s
            val inset = 10f * s
            val width = measure(label, textSize) + 2 * padH
            val height = textSize + 2 * padV
            val pill = ShareRect(image.right - inset - width, image.top + inset, image.right - inset, image.top + inset + height)
            BadgeLayout(pill, height / 2f, label, textSize, pill.left + padH, pill.top + padV + textSize * 0.82f)
        }
        return TileLayout(image, cornerRadius = 20f * s, title = titleLine, subtitle = subtitleLine, badge = badge, outerCorner = 20f * s)
    }

    // ---- the bag as a picture -----------------------------------------

    const val IMAGE_WIDTH = 1080
    const val IMAGE_COLUMNS = 3
    const val IMAGE_MAX_TILES = 24
    private const val IMAGE_MARGIN = 48f
    private const val IMAGE_GUTTER = 24f

    /** How many tiles fit the picture, and how many are left over for "+ k more in the app". */
    data class TileSelection<T>(val shown: List<T>, val more: Int)

    /** In the bag first, then landed, each as given (newest first), at most [max]. */
    fun <T> selectTiles(inTheBag: List<T>, landed: List<T>, max: Int = IMAGE_MAX_TILES): TileSelection<T> {
        val all = inTheBag + landed
        return TileSelection(all.take(max), (all.size - max).coerceAtLeast(0))
    }

    /**
     * The picture: header, three columns of tiles, and a last line if tiles
     * were left out. 1080 px wide, as tall as it needs to be.
     */
    fun bagImage(title: String, subtitle: String, tileCount: Int, overflowLine: String?, measure: TextMeasure): BagImageLayout {
        val width = IMAGE_WIDTH.toFloat()
        val contentWidth = width - 2 * IMAGE_MARGIN
        val titleFit = ShareText.fit(title, contentWidth, 64f, 36f, measure)
        val titleLine = PlacedText(titleFit.text, titleFit.sizePx, IMAGE_MARGIN, 72f + titleFit.sizePx)
        val subFit = ShareText.fit(subtitle, contentWidth, 36f, 24f, measure)
        val subtitleLine = PlacedText(subFit.text, subFit.sizePx, IMAGE_MARGIN, titleLine.baseline + 20f + subFit.sizePx)

        val tileWidth = (contentWidth - (IMAGE_COLUMNS - 1) * IMAGE_GUTTER) / IMAGE_COLUMNS
        val tileHeight = tileHeight(tileWidth)
        val gridTop = subtitleLine.baseline + 56f
        val tiles = (0 until tileCount).map { index ->
            val column = index % IMAGE_COLUMNS
            val row = index / IMAGE_COLUMNS
            val left = IMAGE_MARGIN + column * (tileWidth + IMAGE_GUTTER)
            val top = gridTop + row * (tileHeight + IMAGE_GUTTER)
            ShareRect(left, top, left + tileWidth, top + tileHeight)
        }
        val rows = (tileCount + IMAGE_COLUMNS - 1) / IMAGE_COLUMNS
        var bottom = if (rows == 0) gridTop else gridTop + rows * tileHeight + (rows - 1) * IMAGE_GUTTER

        val overflow = overflowLine?.let {
            val fit = ShareText.fit(it, contentWidth, 34f, 24f, measure)
            val baseline = bottom + 56f + fit.sizePx
            bottom = baseline
            PlacedText(fit.text, fit.sizePx, IMAGE_MARGIN, baseline)
        }
        val height = kotlin.math.ceil(bottom + IMAGE_MARGIN + 16f).toInt()
        return BagImageLayout(IMAGE_WIDTH, height, titleLine, subtitleLine, tiles, overflow)
    }

    // ---- a title card ----------------------------------------------------

    /**
     * A card [width] by [height] px: [title] (and a smaller [subtitle]) centred,
     * over a short rule. The title wraps to three lines and shrinks before it is cut.
     */
    fun titleCard(width: Int, height: Int, title: String, subtitle: String?, measure: TextMeasure): TitleCardLayout {
        val w = width.toFloat()
        val h = height.toFloat()
        val short = min(w, h)
        val maxWidth = w * 0.84f
        val titleSize = short * 0.085f
        val maxLines = 3

        var size = titleSize
        var lines = ShareText.wrap(title, maxWidth, size, maxLines, measure)
        // Prefer a smaller title to a cut one, down to 70%.
        while (size > titleSize * 0.7f && lines.isNotEmpty() && lines.last().endsWith(ShareText.ELLIPSIS)) {
            size *= 0.92f
            lines = ShareText.wrap(title, maxWidth, size, maxLines, measure)
        }
        val subSize = size * 0.55f
        val subtitleFit = subtitle?.takeIf { it.isNotBlank() }?.let { ShareText.fit(it, maxWidth, subSize, subSize * 0.7f, measure) }

        val ruleHeight = max(2f, short * 0.006f)
        val gap = size * 0.7f
        val titleBlock = lines.size * size * 1.2f
        val subBlock = subtitleFit?.let { size * 0.4f + it.sizePx * 1.2f } ?: 0f
        val total = ruleHeight + gap + titleBlock + subBlock
        val top = (h - total) / 2f
        val ruleWidth = w * 0.12f
        val rule = ShareRect(w / 2f - ruleWidth / 2f, top, w / 2f + ruleWidth / 2f, top + ruleHeight)

        val placed = mutableListOf<PlacedText>()
        var y = top + ruleHeight + gap
        lines.forEach { line ->
            placed += PlacedText(line, size, w / 2f, y + size * 0.95f)
            y += size * 1.2f
        }
        if (subtitleFit != null) {
            y += size * 0.4f
            placed += PlacedText(subtitleFit.text, subtitleFit.sizePx, w / 2f, y + subtitleFit.sizePx * 0.95f)
        }
        return TitleCardLayout(rule, placed)
    }
}
