package fr.calevent.core.parse

import fr.calevent.core.SlotStatus
import fr.calevent.core.image.ArgbImage
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.awt.BasicStroke
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.time.LocalDate
import javax.imageio.ImageIO

/**
 * Local-only: the semester calendar with handwritten letters of `data/anual_calendar.jpg` (private, never committed).
 * Text: desktop Tesseract dumps in `data/ocr-eval/annual/anual_calendar_r<deg>_psm<N>.json` (the photo turned
 * clockwise by deg, see `tools/ocr-eval/tesseract_to_json.py`). Truth: `data/ocr-eval/truth/anual_calendar.tsv`
 * (date, letter). Prints found / correct per letter and draws the cells on `data/issues/out/annual/`.
 * Skipped when the files are absent.
 */
class SemesterCalendarEval {
    private val photo = File("../data/anual_calendar.jpg")
    private val dumps = File("../data/ocr-eval/annual")
    private val truthFile = File("../data/ocr-eval/truth/anual_calendar.tsv")

    @Test
    fun annualCalendar() {
        assumeTrue(photo.isFile && dumps.isDirectory && truthFile.isFile)
        evaluate("anual_calendar", truthFile) { deg -> rotateCw(ImageIO.read(photo), deg) }
    }

    /**
     * Second layout, every letter in black (`data/annual_cal_02.jpeg`): dumps `annual_cal_02_r0_psm<N>.json` read on
     * `annual_cal_02_gray2000.png`, pixels from `annual_cal_02_upright.png` (both made with `convert -auto-orient`).
     */
    @Test
    fun blackInkCalendar() {
        val upright = File(dumps, "annual_cal_02_upright.png")
        val truth = File("../data/ocr-eval/truth/annual_cal_02.tsv")
        assumeTrue(upright.isFile && truth.isFile)
        evaluate("annual_cal_02", truth) { ImageIO.read(upright) }
    }

    private fun evaluate(prefix: String, truthFile: File, image: (Int) -> BufferedImage) {
        try {
            run(prefix, truthFile, image)
        } finally {
            semesterTrace = null
            fr.calevent.core.image.InkCells.debugTrace = null
            fr.calevent.core.image.InkCells.debugSink = null
        }
    }

    private fun run(prefix: String, truthFile: File, image: (Int) -> BufferedImage) {
        // Truth: "date<TAB>letter"; a date with "-" (or absent from a month that has truth) is empty.
        val lines = truthFile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('\t') }
        val truth = lines.filter { it[1] != "-" }.associate { LocalDate.parse(it[0]) to it[1] }
        val empty = lines.filter { it[1] == "-" }.map { LocalDate.parse(it[0]) }.toSet()
        val out = File("../data/issues/out/annual").apply { mkdirs() }
        semesterTrace = { println("   . $it") }
        fr.calevent.core.image.InkCells.debugTrace = { println("   . $it") }
        for (json in dumps.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".json") }!!.sortedBy { it.name }) {
            val deg = Regex("_r(\\d+)_").find(json.name)!!.groupValues[1].toInt()
            val img = image(deg)
            val text = RecognizedTextJson.read(json.readText())
            var colIndex = 0
            fr.calevent.core.image.InkCells.debugSink = { col, ink ->
                val im = BufferedImage(col.width * 2, col.height, BufferedImage.TYPE_INT_RGB)
                for (y in 0 until col.height) for (x in 0 until col.width) {
                    im.setRGB(x, y, col[x, y])
                    im.setRGB(col.width + x, y, if (ink[y * col.width + x]) col[x, y] else 0xFFFFFF)
                }
                ImageIO.write(im, "png", File(out, "${json.nameWithoutExtension}_col${colIndex++}.png"))
            }
            val started = System.nanoTime()
            val r = ScheduleParser.parse(text, LocalDate.of(2026, 12, 3), pixels = { argb(img) })
            val ms = (System.nanoTime() - started) / 1_000_000
            val slots = r.people.flatMap { r.slotsFor(it, fr.calevent.core.ShiftCodeTable()) }
            println("== ${json.name}: $r in $ms ms, people=${r.people} counts=${r.people.associateWith { p -> slots.count { it.person == p } }}")
            // Which group is which letter: the majority of its days in the truth.
            val letterOf = r.people.associateWith { p ->
                slots.filter { it.person == p }.mapNotNull { truth[it.date] }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            }
            println("   groups -> letters: $letterOf")
            val byDate = slots.groupBy { it.date }
            val wrong = ArrayList<String>()
            for (letter in truth.values.distinct().sorted()) {
                val days = truth.filterValues { it == letter }.keys
                val found = days.count { d -> byDate[d]?.isNotEmpty() == true }
                val correct = days.count { d -> byDate[d]?.singleOrNull()?.let { letterOf[it.person] } == letter }
                println("   $letter: ${days.size} days, found $found, correct $correct")
            }
            for ((d, l) in truth.toSortedMap()) {
                val got = byDate[d].orEmpty().map { "${letterOf[it.person]}(${it.person}${if (it.status != SlotStatus.KEPT) ",${it.reviewReason}" else ""})" }
                if (got.size != 1 || !got[0].startsWith("$l(")) wrong += "$d want $l got $got"
            }
            val extra = byDate.keys.filter { it !in truth }
            println("   empty days with a slot: ${extra.count { it in empty }} of ${empty.size}; outside truth: ${extra.count { it !in empty }}")
            extra.forEach { wrong += "$it not in truth: ${byDate[it]!!.map { s -> s.person }}" }
            val review = slots.filter { it.status != SlotStatus.KEPT }
            println("   to review: ${review.size} ${review.groupingBy { it.reviewReason }.eachCount()}")
            wrong.take(70).forEach { println("   x $it") }

            val drawn = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
            val g = drawn.createGraphics()
            g.drawImage(img, 0, 0, null)
            g.stroke = BasicStroke(2f)
            val palette = listOf(Color.MAGENTA, Color.CYAN, Color.ORANGE, Color.BLUE)
            for (s in slots) {
                val reg = s.region ?: continue
                g.color = palette[r.people.indexOf(s.person).coerceIn(0, 3)]
                if (s.status != SlotStatus.KEPT) g.color = Color.YELLOW
                g.drawRect((reg.left * img.width).toInt(), (reg.top * img.height).toInt(),
                    ((reg.right - reg.left) * img.width).toInt(), ((reg.bottom - reg.top) * img.height).toInt())
            }
            g.dispose()
            ImageIO.write(drawn, "png", File(out, json.nameWithoutExtension + "_cells.png"))
        }
    }

    private fun argb(img: BufferedImage) = ArgbImage(img.width, img.height, img.getRGB(0, 0, img.width, img.height, null, 0, img.width))

    private fun rotateCw(src: BufferedImage, deg: Int): BufferedImage {
        if (deg % 360 == 0) return src
        val quarter = deg % 180 != 0
        val dst = BufferedImage(if (quarter) src.height else src.width, if (quarter) src.width else src.height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until src.height) for (x in 0 until src.width) {
            val p = src.getRGB(x, y)
            when (deg) {
                90 -> dst.setRGB(src.height - 1 - y, x, p)
                180 -> dst.setRGB(src.width - 1 - x, src.height - 1 - y, p)
                else -> dst.setRGB(y, src.width - 1 - x, p)
            }
        }
        return dst
    }
}
