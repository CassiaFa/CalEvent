package fr.calevent.core.parse

import fr.calevent.core.Region
import fr.calevent.core.Slot
import fr.calevent.core.SlotStatus
import fr.calevent.core.image.ArgbImage
import fr.calevent.core.image.InkCells
import fr.calevent.core.image.PixelBox
import java.text.Normalizer
import java.time.DayOfWeek
import java.time.YearMonth
import java.util.SortedMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal const val REASON_INK_FAINT = "Écriture peu visible"
internal const val REASON_INK_COLOUR = "Couleur de l'encre incertaine"
internal const val REASON_INK_SHAPE = "Lettre peu distincte"

/** Distance (a, b) from its group's colour beyond which a cell's ink is doubtful. */
private const val OFF_COLOUR = 12.0

/** Fewest inked cells to try telling people apart by the shape of their letter. */
private const val MIN_SHAPE_CELLS = 6

/** Confidence of a clearly written letter of a clear colour. */
private const val INK_CONFIDENCE = 0.95

/** A row label is on its row when closer than this share of the row pitch. */
private const val ROW_TOLERANCE = 0.35

/** Fewest weekday labels agreeing with the dates for a month column to be trusted. */
private const val MIN_TRUSTED_LABELS = 4

/** Debug trace of the semester analysis (local evaluation only). */
internal var semesterTrace: ((String) -> Unit)? = null

/** Maps points of the parser's working frame (upright, deskewed) back to the coordinates of the OCR'd image. */
internal class Frame(val rotation: Int, val skew: Double, val srcW: Double, val srcH: Double) {
    private val w = if (rotation % 180 == 0) srcW else srcH
    private val h = if (rotation % 180 == 0) srcH else srcW
    private val deskewed = abs(skew) >= 0.3 // as in [deskew]
    private val c = cos(Math.toRadians(skew))
    private val s = sin(Math.toRadians(skew))

    fun toSource(x: Double, y: Double): Pair<Double, Double> {
        var px = x
        var py = y
        if (deskewed) {
            val dx = x - w / 2
            val dy = y - h / 2
            px = w / 2 + dx * c - dy * s
            py = h / 2 + dx * s + dy * c
        }
        return when (rotation) {
            90 -> py to (srcH - px)
            180 -> (srcW - px) to (srcH - py)
            270 -> (srcW - py) to px
            else -> px to py
        }
    }
}

/** One printed row label word: a weekday ("VEN", "J"; "M" is mardi or mercredi) or a day number ("1"). */
private class LabelWord(val token: Token, val weekday: Set<DayOfWeek>?, val day: Int?)

private val WEEKDAY_LETTERS: Map<Char, Set<DayOfWeek>> = mapOf(
    'L' to setOf(DayOfWeek.MONDAY), 'M' to setOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY), 'J' to setOf(DayOfWeek.THURSDAY),
    'V' to setOf(DayOfWeek.FRIDAY), 'S' to setOf(DayOfWeek.SATURDAY), 'D' to setOf(DayOfWeek.SUNDAY),
)

/**
 * Row labels among [words]: weekday words, day numbers, and weekday letters ("J 1", "M10"). A letter alone counts
 * only right before a day number: handwritten letters (L, M) elsewhere in the row are not labels.
 */
private fun rowLabels(words: List<Token>): List<LabelWord> {
    val sure = words.filter { it.confidence >= MIN_TOKEN_CONFIDENCE }
    val numbers = sure.filter { fixNumber(it.text)?.let { d -> d in 1..31 } == true }
    return sure.mapNotNull { t ->
        val text = t.text.trim().trimEnd('.', ',', ':')
        weekdayOf(text)?.let { return@mapNotNull LabelWord(t, setOf(it), null) }
        if (text.length == 2 && text[1].isDigit()) WEEKDAY_LETTERS[text[0].uppercaseChar()]?.let { return@mapNotNull LabelWord(t, it, null) }
        if (text.length == 3 && text[1].isDigit() && text[2].isDigit()) WEEKDAY_LETTERS[text[0].uppercaseChar()]?.let { return@mapNotNull LabelWord(t, it, null) }
        if (text.length == 1) WEEKDAY_LETTERS[text[0].uppercaseChar()]?.let { set ->
            val h = t.box.height
            val paired = numbers.any { n ->
                n.box.left - t.box.right in -0.2 * h..2.5 * h && abs(n.box.centerY - t.box.centerY) < 0.6 * h
            }
            return@mapNotNull if (paired) LabelWord(t, set, null) else null
        }
        fixNumber(text)?.takeIf { it in 1..31 }?.let { LabelWord(t, null, it) }
    }
}

/** Straight line x = a + b·y. */
private class XLine(val a: Double, val b: Double) {
    fun at(y: Double) = a + b * y
}

/** A month column of the calendar once its rows are placed. */
private class MonthRows(
    val month: YearMonth,
    /** Row centre of each day, index 0 = day 1. */
    val rowY: List<Double>,
    val pitch: Double,
    /** Left and right edge of the handwriting area at height y. */
    val left: XLine,
    val width: Double,
    /** Weekday labels agreeing with the dates, and disagreeing. */
    val agreeing: Int,
    val disagreeing: Int,
    /** Day numbers on their row. */
    val numbers: Int,
) {
    val trusted: Boolean get() = agreeing >= MIN_TRUSTED_LABELS && agreeing > 2 * disagreeing
    val top: Double get() = rowY.first() - pitch / 2
    val bottom: Double get() = rowY.last() + pitch / 2

    /** Top and bottom of the band of [day] (1-based): halfway to the neighbouring rows. */
    fun band(day: Int): Pair<Double, Double> {
        val i = day - 1
        val y = rowY[i]
        val up = if (i > 0) (rowY[i - 1] + y) / 2 else y - pitch / 2
        val down = if (i < rowY.lastIndex) (y + rowY[i + 1]) / 2 else y + pitch / 2
        return up to down
    }
}

private val COMBINING_MARKS = Regex("\\p{M}+")

private fun letters(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFD).replace(COMBINING_MARKS, "").lowercase().filter { it.isLetter() }

private val SHORT_WEEKDAYS = WEEKDAY_WORDS.filterKeys { it.length == 3 }

/** Weekday of a row label, allowing one OCR slip in the three-letter forms ("DM" -> dim) when unambiguous. */
private fun weekdayOf(text: String): DayOfWeek? {
    val w = letters(text)
    if (w.length !in 2..8 || text.any { it.isDigit() }) return null
    WEEKDAY_WORDS[w]?.let { return it }
    if (w.length > 4) return null
    val near = SHORT_WEEKDAYS.filterKeys { editDistance(it, w) <= 1 }.values.toSet()
    return near.singleOrNull()
}

private fun editDistance(a: String, b: String): Int {
    val d = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in 0..a.length) d[i][0] = i
    for (j in 0..b.length) d[0][j] = j
    for (i in 1..a.length) for (j in 1..b.length) {
        d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
    }
    return d[a.length][b.length]
}

/** Month of a column header ("JANVIER", "Févr."), or null. "mar" alone is a weekday, not March. */
private fun monthOf(text: String): Int? = MONTH_WORDS[letters(text)]

/** Theil–Sen line through (x, y) points: median of the pairwise slopes, then median intercept. */
private fun robustLine(points: List<Pair<Double, Double>>, fallbackSlope: Double = 0.0): XLine {
    if (points.isEmpty()) return XLine(0.0, fallbackSlope)
    val slopes = ArrayList<Double>()
    for (i in points.indices) for (j in i + 1 until points.size) {
        val dx = points[j].first - points[i].first
        if (abs(dx) > 1e-6) slopes += (points[j].second - points[i].second) / dx
    }
    val b = if (slopes.size >= 3) slopes.median() else fallbackSlope
    return XLine(points.map { it.second - b * it.first }.median(), b)
}

/**
 * Semester or year calendar: one column per month ("JANVIER", "FÉVRIER"… in a header row), one row per day
 * labelled "VEN 1", "SAM 2"…; each day a team member writes a letter in their own ink colour. The dates come from
 * the printed text (year in the title, month headers, row labels checked against the weekday); who works which
 * day comes from the ink colour of each cell ([InkCells]), as handwriting is not read reliably. Each colour group
 * becomes a person of a team schedule: [Analysis.people] and one all-day "Travail" slot per inked day.
 */
internal fun analyzeSemesterCalendar(ctx: Context): Analysis? {
    val words = ctx.words
    val lh = ctx.lineHeight
    val labels = rowLabels(words)
    val weekdayWords = labels.filter { it.weekday != null }
    if (weekdayWords.size < 2 * MIN_COLUMN_WEEKDAYS) return null
    // Columns of weekday labels, far apart horizontally. One block of months side by side (a semester).
    val segments = splitByGap(weekdayWords, 4 * lh) { it.token.box.centerX }.filter { it.size >= MIN_COLUMN_WEEKDAYS }
    if (segments.size < 2) return null
    val columns = placeBlock(segments, labels, words, ctx)?.filter { it.agreeing >= MIN_COLUMN_AGREEING } ?: return null
    columns.forEach { c -> semesterTrace?.invoke("rows ${c.month}: " + c.rowY.joinToString(" ") { "%.0f".format(it) }) }
    semesterTrace?.invoke("block: " + columns.joinToString { "${it.month} ok=${it.agreeing}+${it.numbers} bad=${it.disagreeing} pitch=${"%.1f".format(it.pitch)}" })
    if (columns.size < 2) return null
    val agreeing = columns.sumOf { it.agreeing }
    val disagreeing = columns.sumOf { it.disagreeing }
    if (agreeing < 2 * MIN_TRUSTED_LABELS || agreeing < 2 * disagreeing) return null
    val score = 0.55 + 0.45 * min(1.0, columns.size / 3.0) * agreeing / (agreeing + disagreeing).toDouble()

    val image = ctx.pixels() ?: return Analysis(ScheduleKind.SEMESTER, score)
    return readInk(columns, image, ctx, score)
}

/** Fewest weekday labels read in a column of the calendar. */
private const val MIN_COLUMN_WEEKDAYS = 6

/** Day numbers on their rows needed for a column to anchor the others. */
private const val MIN_ANCHOR_NUMBERS = 5

/** Fewest weekday labels agreeing with the dates for a month column to be used at all. */
private const val MIN_COLUMN_AGREEING = 3

/** Splits [items] sorted by [key] wherever two neighbours are more than [gap] apart. */
private fun <T> splitByGap(items: List<T>, gap: Double, key: (T) -> Double): List<List<T>> {
    val result = ArrayList<MutableList<T>>()
    var last = Double.NEGATIVE_INFINITY
    for (item in items.sortedBy(key)) {
        val k = key(item)
        if (result.isEmpty() || k - last > gap) result += mutableListOf(item) else result.last() += item
        last = k
    }
    return result
}

private val SEMESTER_NUMBER = Regex("""semestre\s*(?:n\s*[°o]?\s*)?([12])\b""")

/**
 * Places the day rows of one block of month columns ([segments]: the weekday labels of each column, left to right).
 * Months come from the headers when read ("JANVIER"), otherwise from the weekdays: the run of consecutive months
 * (and the year, the title's when written) whose dates best match the printed weekdays.
 */
private fun placeBlock(segments: List<List<LabelWord>>, labels: List<LabelWord>, words: List<Token>, ctx: Context): List<MonthRows>? {
    val lh = ctx.lineHeight
    val axes = segments.map { seg ->
        val pts = seg.map { it.token.box.centerY to it.token.box.centerX }
        val line = robustLine(pts)
        val near = pts.filter { abs(it.second - line.at(it.first)) < 1.5 * lh }
        if (near.size >= 3) robustLine(near) else line
    }
    val top = segments.minOf { g -> g.minOf { it.token.box.centerY } }
    val bottom = segments.maxOf { g -> g.maxOf { it.token.box.centerY } }
    val midY = (top + bottom) / 2
    val gaps = axes.zipWithNext { a, b -> b.at(midY) - a.at(midY) }
    val spacing = gaps.filter { it > 0 }.minOrNull()?.let { low -> gaps.filter { it < 1.5 * low }.median() } ?: return null
    if (spacing < 8 * lh) return null
    // Column index of each label column: a column whose labels were not read leaves a double gap.
    val index = arrayListOf(0)
    for (g in gaps) index += index.last() + max(1, (g / spacing).roundToInt())

    val margin = 4 * lh
    val perColumn = axes.map { axis ->
        labels.filter { l ->
            val y = l.token.box.centerY
            y > top - margin && y < bottom + margin && (l.token.box.centerX - axis.at(y)).let { it > -1.5 * lh && it < 6 * lh }
        }
    }
    // Row pitch: from pairs of day numbers in a column (Theil–Sen), else from the spacing of weekday labels.
    val slopes = ArrayList<Double>()
    for (ls in perColumn) {
        val nums = ls.filter { it.day != null && it.weekday == null }
        for (i in nums.indices) for (j in i + 1 until nums.size) {
            val dd = nums[j].day!! - nums[i].day!!
            if (dd != 0) slopes += (nums[j].token.box.centerY - nums[i].token.box.centerY) / dd
        }
    }
    val pitch = slopes.filter { it > 0.8 * lh }.median().takeIf { it > 0.8 * lh } ?: run {
        val ys = segments.flatMap { seg -> seg.map { it.token.box.centerY }.sorted().zipWithNext { a, b -> b - a }.filter { it > 0.8 * lh } }.sorted()
        if (ys.isEmpty()) return null
        val low = ys[ys.size / 4]
        ys.filter { it <= 1.5 * low }.median()
    }

    // Month headers read above the columns, and the title above everything.
    val headerRead = HashMap<Int, Int>()
    for (t in words) {
        val m = monthOf(t.text)?.takeIf { t.confidence >= MIN_TOKEN_CONFIDENCE } ?: continue
        val y = t.box.centerY
        if (y >= top || y < top - 6 * pitch) continue
        val k = axes.indices.firstOrNull { k -> t.box.centerX - axes[k].at(top) in -1.5 * lh..(spacing - 1.5 * lh) } ?: continue
        headerRead[index[k]] = m
    }
    val title = words.filter { it.box.centerY < top - 2 * lh }.sortedBy { it.box.centerY }.joinToString(" ") { it.text }
    val titleYears = parseTitle(listOf(title)).years
    val semester = SEMESTER_NUMBER.find(normWord(title))?.groupValues?.get(1)?.toInt()
    val years = titleYears.ifEmpty { listOf(ctx.today.year - 1, ctx.today.year, ctx.today.year + 1) }.distinct()

    // Right edge of a column: the next column's labels, less half a weekday label and the gap between columns.
    val halfLabel = segments.flatten().map { it.token.box.width }.median() / 2
    val rightOffset = spacing - halfLabel - 1.4 * lh
    // Right edge of the day numbers from the axis, for a column whose numbers were not read.
    val numberRight = perColumn.indices.flatMap { k ->
        perColumn[k].filter { it.day != null && it.weekday == null }.map { it.token.box.right - axes[k].at(it.token.box.centerY) }
            .filter { it > 0.5 * lh && it < 7 * lh }
    }.median().takeIf { it > 0 } ?: (2.6 * lh)
    var best: List<MonthRows>? = null
    var bestScore = Double.NEGATIVE_INFINITY
    for (year in years) for (startMonth in 1..12) {
        val start = YearMonth.of(year, startMonth)
        var s = 0.0
        val months = axes.indices.map { k -> start.plusMonths(index[k].toLong()) }
        for (k in axes.indices) headerRead[index[k]]?.let { m -> s += if (m == months[k].monthValue) 20.0 else -20.0 }
        val first = axes.indices.map { k -> placeColumn(months[k], perColumn[k], axes[k], pitch, lh, rightOffset, numberRight, null) }
        // Day 1 is on the same row in every month: a column placed by its weekdays alone (they repeat every
        // seven rows) is aligned on the columns whose day numbers were read.
        val day1 = first.filterNotNull().filter { it.numbers >= MIN_ANCHOR_NUMBERS }.map { it.rowY.first() }.median()
            .takeIf { first.any { c -> c != null && c.numbers >= MIN_ANCHOR_NUMBERS } }
        val placed = axes.indices.mapNotNull { k ->
            val c = first[k]
            if (day1 == null || (c != null && c.numbers >= MIN_ANCHOR_NUMBERS)) c
            else placeColumn(months[k], perColumn[k], axes[k], pitch, lh, rightOffset, numberRight, day1)
        }
        s += placed.sumOf { it.agreeing + it.numbers - 2.0 * it.disagreeing }
        if (semester != null && startMonth == if (semester == 1) 1 else 7) s += 3.0
        if (titleYears.isEmpty()) s -= abs(year - ctx.today.year) * 0.5
        if (s > bestScore) { bestScore = s; best = placed }
    }
    return best
}

/** Rows of one month column from its labels (weekday centre line [axis]), or null when they cannot be placed. */
private fun placeColumn(
    ym: YearMonth, labels: List<LabelWord>, axis: XLine, pitch0: Double, lh: Double, rightOffset: Double,
    defaultNumberRight: Double, day1: Double?,
): MonthRows? {
    val len = ym.lengthOfMonth()
    val onAxis = labels.filter { it.weekday != null && abs(it.token.box.centerX - axis.at(it.token.box.centerY)) < 1.5 * lh }
    if (onAxis.isEmpty()) return null
    val numbers = labels.filter { l ->
        l.day != null && l.weekday == null && (l.token.box.centerX - axis.at(l.token.box.centerY)).let { it > 0.5 * lh && it < 6 * lh }
    }.let { ns ->
        val off = ns.map { it.token.box.centerX - axis.at(it.token.box.centerY) }.median()
        ns.filter { abs(it.token.box.centerX - axis.at(it.token.box.centerY) - off) < 1.2 * lh }
    }
    val dayObs = numbers.map { it.day!! to it.token.box.centerY }
    val wdObs = onAxis.map { it.weekday!! to it.token.box.centerY }

    fun agreement(a: Double, b: Double): Triple<Double, Int, Int> {
        var s = 0.0
        var ok = 0
        var bad = 0
        for ((d, y) in dayObs) if (abs(y - a - b * d) < ROW_TOLERANCE * b) s += 2.0
        for ((wd, y) in wdObs) {
            val d = ((y - a) / b).roundToInt()
            if (d !in 1..len || abs(y - a - b * d) >= ROW_TOLERANCE * b) continue
            if (ym.atDay(d).dayOfWeek in wd) { s += 1.5; ok++ } else { s -= 1.0; bad++ }
        }
        return Triple(s, ok, bad)
    }
    val all = dayObs.map { (d, y) -> y - pitch0 * d } +
        wdObs.flatMap { (wd, y) -> (1..len).filter { ym.atDay(it).dayOfWeek in wd }.map { y - pitch0 * it } }
    val candidates = if (day1 == null) all else all.filter { abs(it + pitch0 - day1) < 2 * pitch0 }.ifEmpty { all }
    if (candidates.isEmpty()) return null
    var a = candidates.maxBy { agreement(it, pitch0).first }
    var b = pitch0
    // Refit on the labels that agree, then bend the rows through them (perspective, paper curl).
    fun inliers(a: Double, b: Double): List<Pair<Int, Double>> {
        val pts = ArrayList<Pair<Int, Double>>()
        for ((d, y) in dayObs) if (d in 1..len && abs(y - a - b * d) < ROW_TOLERANCE * b) pts += d to y
        for ((wd, y) in wdObs) {
            val d = ((y - a) / b).roundToInt()
            if (d in 1..len && abs(y - a - b * d) < ROW_TOLERANCE * b && ym.atDay(d).dayOfWeek in wd) pts += d to y
        }
        return pts
    }
    var pts = inliers(a, b)
    if (pts.isEmpty()) return null
    val span = pts.maxOf { it.first } - pts.minOf { it.first }
    if (pts.size >= 4 && span >= 8) {
        val fit = robustLine(pts.map { it.first.toDouble() to it.second }, b)
        if (fit.b > 0.8 * pitch0 && fit.b < 1.25 * pitch0) { a = fit.a; b = fit.b; pts = inliers(a, b) }
    } else {
        a = pts.map { it.second - b * it.first }.median()
    }
    val (_, ok, bad) = agreement(a, b)
    val residuals = pts.groupBy { it.first }.mapValues { (d, ys) -> ys.map { it.second }.median() - (a + b * d) }.toSortedMap()
    val rowY = (1..len).map { d -> a + b * d + interpolate(residuals, d) }

    // Handwriting area: from just right of the day numbers to the column's right edge, following the slant.
    val numberRight = numbers.filter { n -> pts.any { it.first == n.day } }
        .map { it.token.box.right - axis.at(it.token.box.centerY) }.takeIf { it.size >= 3 }?.median() ?: defaultNumberRight
    val leftOffset = numberRight + 0.2 * lh
    if (rightOffset - leftOffset < 2 * lh) return null
    val left = XLine(axis.a + leftOffset, axis.b)
    val numbersOk = dayObs.count { (d, y) -> d in 1..len && abs(y - a - b * d) < ROW_TOLERANCE * b }
    return MonthRows(ym, rowY, b, left, rightOffset - leftOffset, ok, bad, numbersOk)
}

/** Residual at [d] interpolated between the known days (constant beyond them). */
private fun interpolate(known: SortedMap<Int, Double>, d: Int): Double {
    if (known.isEmpty()) return 0.0
    known[d]?.let { return it }
    val below = known.headMap(d).let { if (it.isEmpty()) null else it.lastKey() }
    val above = known.tailMap(d).let { if (it.isEmpty()) null else it.firstKey() }
    return when {
        below == null -> known.getValue(above!!)
        above == null -> known.getValue(below)
        else -> {
            val t = (d - below).toDouble() / (above - below)
            known.getValue(below) * (1 - t) + known.getValue(above) * t
        }
    }
}

/** One inked day: where, how much ink, which colour. */
private class InkedDay(val column: MonthRows, val day: Int, val ink: InkCells.CellInk, val region: Region?, val reads: List<String>)

private fun readInk(columns: List<MonthRows>, image: ArgbImage, ctx: Context, score: Double): Analysis {
    val frame = ctx.frame
    val scale = image.width / frame.srcW
    val words = ctx.words
    // One paper white for the whole calendar: a column of weekend shading alone would look grey otherwise.
    val white = InkCells.paperWhite(sampleArea(image, frame, scale, columns))
    class Prepared(val col: MonthRows, val raster: ArgbImage, val bands: List<IntRange>, val printed: List<PixelBox>,
                   val numbers: List<PixelBox>, val reads: List<Pair<Token, PixelBox>>)
    val prepared = columns.map { col ->
        val w = max(4, (col.width * scale).roundToInt())
        val h = max(4, ((col.bottom - col.top) * scale).roundToInt())
        val px = IntArray(w * h)
        for (j in 0 until h) {
            val y = col.top + (j + 0.5) / scale
            val x0 = col.left.at(y)
            for (i in 0 until w) px[j * w + i] = pixelAt(image, frame, scale, x0 + (i + 0.5) / scale, y)
        }
        fun rasterY(y: Double) = ((y - col.top) * scale)
        val bands = (1..col.rowY.size).map { d ->
            val (up, down) = col.band(d)
            floor(rasterY(up)).toInt().coerceAtLeast(0) until ceil(rasterY(down)).toInt().coerceAtMost(h)
        }
        val inArea = words.filter { t ->
            val cy = t.box.centerY
            cy > col.top && cy < col.bottom && t.box.centerX > col.left.at(cy) && t.box.centerX < col.left.at(cy) + col.width
        }
        // Labels ending just inside the area (a wide day number) are not handwriting.
        val labelEnds = words.filter { t ->
            val cy = t.box.centerY
            cy > col.top && cy < col.bottom && t.box.centerX <= col.left.at(cy) && t.box.right > col.left.at(cy)
        }
        fun toRaster(t: Token): PixelBox {
            val pad = 0.15 * ctx.lineHeight
            val x0 = col.left.at(t.box.centerY)
            return PixelBox(
                floor((t.box.left - pad - x0) * scale).toInt(), floor(rasterY(t.box.top - pad)).toInt(),
                ceil((t.box.right + pad - x0) * scale).toInt(), ceil(rasterY(t.box.bottom + pad)).toInt(),
            )
        }
        // Printed words (holiday and saint names) are not handwriting; one or two characters may be the handwritten
        // letter. A box taller than a row is an OCR artefact (text read across rows), not a printed word.
        // A short word right before a printed word is printed too ("S." of "S. Basile").
        val prefixes = inArea.filter { t ->
            t.text.count { it.isLetterOrDigit() } == 2 && inArea.any { n ->
                n !== t && n.text.count { it.isLetter() } >= 3 && n.box.left - t.box.right in -0.2 * t.box.height..1.2 * t.box.height &&
                    abs(n.box.centerY - t.box.centerY) < 0.5 * t.box.height
            }
        }
        val printed = (inArea.filter { t -> t.text.count { it.isLetterOrDigit() } >= 3 } + prefixes + labelEnds)
            .filter { it.box.height < 1.2 * col.pitch }
        // Numbers are printed (week numbers, often in colour), never a handwritten letter.
        val numbers = inArea.filter { t ->
            t.confidence >= MIN_TOKEN_CONFIDENCE && t.text.any { it.isDigit() } && t.text.none { it.isLetter() } &&
                t.box.height < 1.3 * col.pitch && t.box.width < 1.3 * col.pitch
        }
        val reads = inArea.filter { it.confidence >= MIN_TOKEN_CONFIDENCE && it.text.count { c -> c.isLetter() } in 1..2 && it.text.none { c -> c.isDigit() } }
        Prepared(col, ArgbImage(w, h, px), bands, printed.map(::toRaster), numbers.map(::toRaster), reads.map { it to toRaster(it) })
    }
    fun measureAll(keep: ((fr.calevent.core.image.Lab) -> Boolean)?) = prepared.map { p ->
        InkCells.measure(p.raster, p.bands, p.col.pitch * scale, p.printed, white, p.numbers, keep)
    }
    var inks = measureAll(null)
    InkCells.printedColour(inks.flatten())?.let { printed ->
        semesterTrace?.invoke("printed colour $printed")
        inks = measureAll { c -> hypot(c.a - printed.a, c.b - printed.b) >= InkCells.SAME_COLOUR }
    }
    val inked = ArrayList<InkedDay>()
    for ((p, cells) in prepared.zip(inks)) {
        val col = p.col
        for ((i, ink) in cells.withIndex()) {
            semesterTrace?.invoke("cell ${col.month.atDay(i + 1)} amount=${"%.3f".format(ink.amount)} tall=${"%.2f".format(ink.tallest)} ${ink.color?.let { "L%.0f a%.0f b%.0f".format(it.l, it.a, it.b) }} marks=${ink.markColours.joinToString(" ") { "a%.0f/b%.0f".format(it.a, it.b) }} shape=${ink.shape?.joinToString(",") { "%.1f".format(it) }}")
            if (!ink.inked) continue
            val day = i + 1
            val (up, down) = col.band(day)
            if (!insideImage(col, up, down, frame)) continue
            // What the OCR read on the handwriting itself (not the "S." of a saint's name beside it).
            val box = ink.box!!
            val reads = p.reads.filter { (_, r) -> r.left < box.right && r.right > box.left && r.top < box.bottom && r.bottom > box.top }.map { it.first.text }
            inked += InkedDay(col, day, ink, cellRegion(col, up, down, frame), reads)
        }
    }

    // People by ink colour; when everyone wrote in the same colour, by the shape of their letter.
    val colours = InkCells.cluster(inked.map { it.ink.color!! })
    val shapes = if (colours.k == 1 && inked.size >= MIN_SHAPE_CELLS) InkCells.clusterShapes(inked.map { it.ink.shape!! }) else null
    val byShape = shapes != null && shapes.k > 1
    val labels = if (byShape) shapes.labels else colours.labels
    val margins = if (byShape) shapes.margins else colours.margins
    val k = if (byShape) shapes.k else colours.k
    val names = groupNames(k, labels, inked) { g ->
        if (byShape) "Écriture ${g + 1}" else InkCells.colorName(colours.centers[g])
    }
    semesterTrace?.invoke("groups colour k=${colours.k} shape k=${shapes?.k} names=$names")
    // A colour far from its group's (a bar, a printed mark taken for writing) is doubtful even in a single group.
    val offColour = BooleanArray(inked.size) { i ->
        val c = inked[i].ink.color!!
        val centre = colours.centers[colours.labels[i]]
        val spread = inked.indices.filter { colours.labels[it] == colours.labels[i] }
            .map { j -> inked[j].ink.color!!.let { hypot(it.a - centre.a, it.b - centre.b) } }.median()
        hypot(c.a - centre.a, c.b - centre.b) > max(OFF_COLOUR, 3 * spread)
    }
    // Faint: little ink for this calendar (pens and row sizes differ), or barely above the threshold.
    val faint = max(1.2 * InkCells.MIN_INK_AMOUNT, 0.5 * inked.map { it.ink.amount }.median())
    val slots = inked.mapIndexed { i, cell ->
        val person = names[labels[i]]
        val ev = Evidence(INK_CONFIDENCE)
        if (cell.ink.amount < faint) ev.penalize(0.8, REASON_INK_FAINT)
        if (offColour[i]) ev.penalize(0.75, REASON_INK_COLOUR)
        if (margins[i] < InkCells.CLEAR_MARGIN) ev.penalize(0.75, if (byShape) REASON_INK_SHAPE else REASON_INK_COLOUR)
        val date = cell.column.month.atDay(cell.day)
        val uncertain = !cell.column.trusted
        val dateReason = REASON_DATE_GUESSED.takeIf { uncertain }
        Slot(
            id = "sem|$date|${person}", title = DEFAULT_WORK_TITLE, date = date, allDay = true, person = person,
            sourceText = cell.reads.joinToString(" ").ifEmpty { person }, confidence = ev.confidence,
            dateUncertain = uncertain, reviewReason = ev.reason(dateReason).takeIf { uncertain || ev.confidence < SlotStatus.KEPT_THRESHOLD },
            region = cell.region,
        )
    }.sortedWith(compareBy({ it.date }, { it.person }))
    return Analysis(ScheduleKind.SEMESTER, score, slots, people = names.sorted().filter { n -> slots.any { it.person == n } })
}

/**
 * Name of each group of cells: the letter the OCR reads in most of its cells when that is clear ("A"), else the
 * letter its mean shape looks like, else [fallback] (the colour, "Rouge"). Names are unique.
 */
private fun groupNames(k: Int, labels: IntArray, cells: List<InkedDay>, fallback: (Int) -> String): List<String> {
    val read = (0 until k).map { g ->
        val members = cells.filterIndexed { i, _ -> labels[i] == g }
        val reads = members.flatMap { m -> m.reads.map { letters(it).uppercase() }.filter { it.length == 1 } }
        val top = reads.groupingBy { it }.eachCount().maxByOrNull { it.value }
        top?.takeIf { it.value >= 3 && it.value >= 0.6 * reads.size && it.value >= 0.2 * members.size }?.key
    }
    val drawn = (0 until k).map { g ->
        val members = cells.filterIndexed { i, _ -> labels[i] == g }.mapNotNull { it.ink.shape }
        if (members.isEmpty()) null
        else InkCells.letterOf(DoubleArray(members[0].size) { d -> members.sumOf { it[d] } / members.size })
    }
    semesterTrace?.invoke("names read=$read drawn=$drawn")
    // A letter names a group only when no other group claims it.
    fun unique(xs: List<String?>) = xs.map { x -> x?.takeIf { v -> xs.count { it == v } == 1 } }
    val r = unique(read)
    val d = unique(drawn)
    val names = ArrayList<String>()
    for (g in 0 until k) {
        var name = r[g]?.takeIf { it !in names } ?: d[g]?.takeIf { it !in names && it !in r } ?: fallback(g)
        if (name in names) {
            var n = 2
            while ("$name $n" in names) n++
            name = "$name $n"
        }
        names += name
    }
    return names
}

/** True when the handwriting area of the band [up]..[down] of [col] lies inside the photo. */
private fun insideImage(col: MonthRows, up: Double, down: Double, frame: Frame): Boolean =
    listOf(up, down).all { y ->
        listOf(col.left.at(y), col.left.at(y) + col.width).all { x ->
            val (sx, sy) = frame.toSource(x, y)
            sx >= 0 && sy >= 0 && sx <= frame.srcW && sy <= frame.srcH
        }
    }

/** Box (fractions of the OCR'd image) around the handwriting area of one row band. */
private fun cellRegion(col: MonthRows, up: Double, down: Double, frame: Frame): Region? {
    val pts = listOf(up, down).flatMap { y -> listOf(col.left.at(y), col.left.at(y) + col.width).map { x -> frame.toSource(x, y) } }
    if (frame.srcW <= 0 || frame.srcH <= 0) return null
    return Region(
        (pts.minOf { it.first } / frame.srcW).coerceIn(0.0, 1.0), (pts.minOf { it.second } / frame.srcH).coerceIn(0.0, 1.0),
        (pts.maxOf { it.first } / frame.srcW).coerceIn(0.0, 1.0), (pts.maxOf { it.second } / frame.srcH).coerceIn(0.0, 1.0),
    )
}

/** Pixel at a working-frame point; white outside the photo. */
private fun pixelAt(image: ArgbImage, frame: Frame, scale: Double, x: Double, y: Double): Int {
    val (sx, sy) = frame.toSource(x, y)
    val ix = floor(sx * scale).toInt()
    val iy = floor(sy * scale).toInt()
    return if (ix in 0 until image.width && iy in 0 until image.height) image[ix, iy] else WHITE
}

private const val WHITE = 0xFFFFFFFF.toInt()

/** A coarse sample (up to ~40 000 pixels) of the handwriting areas of [columns], to find the paper colour. */
private fun sampleArea(image: ArgbImage, frame: Frame, scale: Double, columns: List<MonthRows>): ArgbImage {
    val out = ArrayList<Int>()
    for (col in columns) {
        val step = max(1.0 / scale, (col.width * (col.bottom - col.top) / (40_000.0 / columns.size)).let { sqrt(it) })
        var y = col.top
        while (y < col.bottom) {
            var x = 0.0
            while (x < col.width) { out += pixelAt(image, frame, scale, col.left.at(y) + x, y); x += step }
            y += step
        }
    }
    if (out.isEmpty()) out += WHITE
    return ArgbImage(out.size, 1, out.toIntArray())
}
