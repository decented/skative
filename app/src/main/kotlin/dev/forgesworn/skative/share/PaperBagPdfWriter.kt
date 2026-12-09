package dev.forgesworn.skative.share

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.pdf.PdfDocument
import java.io.File

/**
 * The paper bag (§25f) onto a [PdfDocument]: A5 portrait pages from a [PaperBagLayout].
 *
 * On white paper: Ink text, Slate for the quiet parts, ticks in Ink so a black-and-white printer
 * keeps them. No logo, just the word "Skative" small in the footer. Call off the main thread.
 */
object PaperBagPdfWriter {

    /**
     * The layout's text measure. Headings are drawn in the bold face and names in the plain one;
     * the bold is the widest, so measuring with it never lets either overrun.
     */
    val measure: TextMeasure = paintMeasure(ShareTypefaces.bold)

    /**
     * Writes [layout] to [file] and returns the number of pages.
     * [footerWord] is "Skative"; [pageLabel] makes "Page 2 of 5".
     */
    fun write(layout: PaperBagLayout, file: File, footerWord: String, pageLabel: (page: Int, pages: Int) -> String): Int {
        val document = PdfDocument()
        try {
            val total = layout.pages.size
            layout.pages.forEach { page ->
                val info = PdfDocument.PageInfo.Builder(
                    PaperBagLayoutMaths.PAGE_WIDTH.toInt(), PaperBagLayoutMaths.PAGE_HEIGHT.toInt(), page.index + 1,
                ).create()
                val pdfPage = document.startPage(info)
                try {
                    drawPage(pdfPage.canvas, layout, page, footerWord, pageLabel(page.index + 1, total))
                } finally {
                    document.finishPage(pdfPage)
                }
            }
            file.outputStream().use { document.writeTo(it) }
            return total
        } finally {
            document.close()
        }
    }

    /** One page onto any canvas of the page size; internal so the samples test can draw it onto a Bitmap, which Robolectric can rasterise and PdfDocument it cannot. */
    internal fun drawPage(canvas: Canvas, layout: PaperBagLayout, page: PaperPage, footerWord: String, pageText: String) {
        val m = PaperBagLayoutMaths
        val columns = layout.columns
        val ink = ShareColours.ink
        val slate = ShareColours.slate

        if (page.hasHeader) {
            canvas.drawText(layout.title.text, layout.title.x, layout.title.baseline, textPaint(ink, ShareTypefaces.title).apply { textSize = layout.title.sizePx })
            canvas.drawText(layout.subtitle.text, layout.subtitle.x, layout.subtitle.baseline, textPaint(slate, ShareTypefaces.body).apply { textSize = layout.subtitle.sizePx })
        }

        // Column labels, on every page.
        val label = textPaint(slate, ShareTypefaces.body, Paint.Align.CENTER).apply { textSize = m.LABEL_SIZE }
        canvas.drawText(columns.landedLabel, columns.landedLabelX, page.labelBaseline, label)
        canvas.drawText(columns.bagLabel, columns.bagLabelX, page.labelBaseline, label)

        val name = textPaint(ink, ShareTypefaces.body).apply { textSize = m.TEXT_SIZE }
        val difficulty = textPaint(slate, ShareTypefaces.body, Paint.Align.RIGHT).apply { textSize = m.LABEL_SIZE }
        val heading = textPaint(ink, ShareTypefaces.bold).apply { textSize = m.HEADING_SIZE }
        val rule = strokePaint(slate, 0.5f)
        val box = strokePaint(slate, 0.8f)
        val tick = strokePaint(ink, 1.3f).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

        page.items.forEach { item ->
            when (item) {
                is PaperItem.Heading -> {
                    val baseline = item.y + 12f
                    canvas.drawText(item.text, m.MARGIN, baseline, heading)
                    canvas.drawLine(m.MARGIN, baseline + 4f, m.PAGE_WIDTH - m.MARGIN, baseline + 4f, rule)
                }
                is PaperItem.Row -> {
                    canvas.drawText(item.name, columns.nameLeft, item.y + m.TEXT_BASELINE_OFFSET, name)
                    canvas.drawText(item.difficulty.toString(), columns.difficultyRight, item.y + m.TEXT_BASELINE_OFFSET, difficulty)
                    drawBox(canvas, columns.landedBox, item.y, item.ticks.landed, box, tick)
                    columns.bagBoxes.forEachIndexed { i, rect -> drawBox(canvas, rect, item.y, i < item.ticks.bag, box, tick) }
                }
            }
        }

        // Footer: the word Skative, small, and the page.
        val footer = textPaint(slate, ShareTypefaces.body).apply { textSize = m.FOOTER_SIZE }
        canvas.drawText(footerWord, m.MARGIN, m.FOOTER_BASELINE, footer)
        footer.textAlign = Paint.Align.RIGHT
        canvas.drawText(pageText, m.PAGE_WIDTH - m.MARGIN, m.FOOTER_BASELINE, footer)
    }

    private fun drawBox(canvas: Canvas, rect: ShareRect, rowTop: Float, ticked: Boolean, box: Paint, tick: Paint) {
        val top = rowTop + PaperBagLayoutMaths.BOX_TOP_OFFSET
        val left = rect.left
        val size = rect.width
        canvas.drawRect(left, top, left + size, top + size, box)
        if (ticked) {
            val path = Path().apply {
                moveTo(left + size * 0.2f, top + size * 0.55f)
                lineTo(left + size * 0.42f, top + size * 0.78f)
                lineTo(left + size * 0.82f, top + size * 0.2f)
            }
            canvas.drawPath(path, tick)
        }
    }
}
