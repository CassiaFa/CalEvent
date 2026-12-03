package fr.calevent.core.image

import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Colour photo as packed ARGB pixels, row by row (the order of Android's `Bitmap.getPixels`). */
class ArgbImage(val width: Int, val height: Int, val pixels: IntArray) {
    init {
        require(width > 0 && height > 0 && pixels.size == width * height) { "pixels must hold width x height values" }
    }

    operator fun get(x: Int, y: Int): Int = pixels[y * width + x]
}

/** CIELAB colour (D65 white): [l] 0..100, [a] green (-) to red (+), [b] blue (-) to yellow (+). */
data class Lab(val l: Double, val a: Double, val b: Double) {
    val chroma: Double get() = hypot(a, b)

    /** Hue angle in degrees, 0..360 (red ~40, yellow ~100, green ~135, blue ~300). */
    val hue: Double get() = (Math.toDegrees(atan2(b, a)) + 360.0) % 360.0

    fun distance(o: Lab): Double = sqrt((l - o.l).pow(2) + (a - o.a).pow(2) + (b - o.b).pow(2))

    companion object {
        /** Converts an sRGB colour (0..255 channels). */
        fun of(r: Int, g: Int, b: Int): Lab = of(r / 255.0, g / 255.0, b / 255.0)

        fun of(r: Double, g: Double, b: Double): Lab = ofLinear(linear(r), linear(g), linear(b))

        /** sRGB channel (0..1, clamped) to linear light. */
        fun linear(c: Double): Double {
            val v = c.coerceIn(0.0, 1.0)
            return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }

        /** Converts linear-light RGB (0..1). */
        fun ofLinear(rl: Double, gl: Double, bl: Double): Lab {
            val x = (0.4124 * rl + 0.3576 * gl + 0.1805 * bl) / 0.95047
            val y = 0.2126 * rl + 0.7152 * gl + 0.0722 * bl
            val z = (0.0193 * rl + 0.1192 * gl + 0.9505 * bl) / 1.08883
            fun f(t: Double) = if (t > 0.008856) cbrt(t) else 7.787 * t + 16.0 / 116.0
            val fx = f(x); val fy = f(y); val fz = f(z)
            return Lab(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
        }
    }
}

/** Rectangle of pixels, [left, right) x [top, bottom). */
data class PixelBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    infix fun union(o: PixelBox) = PixelBox(min(left, o.left), min(top, o.top), max(right, o.right), max(bottom, o.bottom))
}

/**
 * Handwriting in the cells of a printed table, told apart by ink colour (a team rota where each person writes
 * a letter in their own colour). Works on an upright copy of one table column: [measure] finds the ink of each
 * row band, [cluster] groups the inked cells by colour, [colorName] names a group in French. Pure, no Android.
 *
 * Ink is what is clearly darker (or differently coloured) than the cell's own background, so grey weekend
 * shading and pale holiday fills are not ink. Printed rules and the coloured bars drawn along a column (school
 * holiday zones) are long straight runs and are removed; small marks (printed small text, dust) are dropped.
 */
object InkCells {
    /** A pixel is ink when this much darker (L) than its cell's background ... */
    const val INK_DARKER = 14.0

    /** ... or at least [INK_DARKER_COLOURED] darker and this far in colour (a, b) from it. */
    const val INK_COLOUR = 18.0
    const val INK_DARKER_COLOURED = 5.0

    /** Straight runs longer than this many row heights are rules or bars, not handwriting. */
    const val LONG_RUN_ROWS = 1.6

    /** Horizontal runs longer than this many row heights are rules (a letter is not that wide). */
    const val LONG_RUN_ROWS_FLAT = 1.2

    /** A mark lower than this share of the row height is not a handwritten letter. */
    const val MIN_MARK_HEIGHT = 0.35

    /** A mark wider than this many times its height is a piece of a rule. */
    const val MAX_MARK_FLATNESS = 3.0

    /** A cell holds writing when its ink covers this share of a row-height square ... */
    const val MIN_INK_AMOUNT = 0.05

    /** ... and its tallest mark is at least this share of the row height. */
    const val MIN_TALLEST = 0.4

    /** Receives each measured column and its ink mask after rule removal (local evaluation only). */
    internal var debugSink: ((ArgbImage, BooleanArray) -> Unit)? = null
    internal var debugTrace: ((String) -> Unit)? = null

    /** Marks at least this share of the tallest one give the colour of a cell. */
    private const val TALL_SHARE = 0.75

    /** Ink found in one row band. [amount]: ink pixels / row height squared; [box]: where it is; null box = none. */
    class CellInk(
        val amount: Double,
        val tallest: Double,
        val color: Lab?,
        val box: PixelBox?,
        /** Shape of the letter ([SHAPE_GRID] x [SHAPE_GRID] ink densities, then its aspect), null without ink. */
        val shape: DoubleArray? = null,
        /** Colour of each tall mark of the cell. */
        val markColours: List<Lab> = emptyList(),
    ) {
        val inked: Boolean get() = color != null && amount >= MIN_INK_AMOUNT && tallest >= MIN_TALLEST
    }

    /**
     * Measures the ink of each band of [column] (an upright crop of one table column, the printed labels left
     * out). [bands] are the row ranges of the cells, top to bottom, [rowHeight] the row pitch in pixels.
     * [excluded] areas (printed words) are never ink. [white] is the paper colour used to correct the colour
     * cast of the photo; by default the brightest quarter of [column].
     */
    fun measure(
        column: ArgbImage,
        bands: List<IntRange>,
        rowHeight: Double,
        excluded: List<PixelBox> = emptyList(),
        white: IntArray? = null,
        /** Areas never ink, whatever their colour (printed numbers in colour). */
        blank: List<PixelBox> = emptyList(),
        /** Keeps only the marks of a colour it accepts (drops a printed colour, see [printedColour]). */
        keepMark: ((Lab) -> Boolean)? = null,
    ): List<CellInk> {
        val w = column.width
        val h = column.height
        val paper = white ?: paperWhite(column)
        // Linear light of each channel value once balanced on the paper: a table per channel instead of pow() per pixel.
        val lut = Array(3) { c -> DoubleArray(256) { v -> Lab.linear(v / paper[c].toDouble()) } }
        val lab = Array(w * h) { i ->
            val p = column.pixels[i]
            Lab.ofLinear(lut[0][(p shr 16) and 0xFF], lut[1][(p shr 8) and 0xFF], lut[2][p and 0xFF])
        }
        val blocked = BooleanArray(w * h)
        for (e in excluded) for (y in max(0, e.top) until min(h, e.bottom)) for (x in max(0, e.left) until min(w, e.right)) blocked[y * w + x] = true

        val ink = BooleanArray(w * h)
        // Ink inside an excluded area (a printed word) is kept only when coloured: a handwritten letter in colour
        // that the OCR read as part of the word.
        val keepBlocked = BooleanArray(w * h)
        val bandBg = arrayOfNulls<Lab>(bands.size)
        for ((k, band) in bands.withIndex()) {
            val y0 = max(0, band.first)
            val y1 = min(h - 1, band.last)
            if (y1 < y0) continue
            val ls = ArrayList<Double>(); val `as` = ArrayList<Double>(); val bs = ArrayList<Double>()
            for (y in y0..y1) for (x in 0 until w) {
                val i = y * w + x
                if (blocked[i]) continue
                ls += lab[i].l; `as` += lab[i].a; bs += lab[i].b
            }
            if (ls.isEmpty()) continue
            val bg = Lab(ls.median(), `as`.median(), bs.median())
            bandBg[k] = bg
            // Excluded areas are still marked here, so that a rule crossing a printed word stays one long run.
            for (y in y0..y1) for (x in 0 until w) {
                val i = y * w + x
                val c = lab[i]
                val darker = bg.l - c.l
                val colour = hypot(c.a - bg.a, c.b - bg.b)
                if (darker >= INK_DARKER || (darker >= INK_DARKER_COLOURED && colour >= INK_COLOUR)) {
                    ink[i] = true
                    if (blocked[i] && colour >= EXCLUDED_KEEP_COLOUR) keepBlocked[i] = true
                }
            }
        }
        removeLongRuns(ink, w, h, (LONG_RUN_ROWS * rowHeight).toInt().coerceAtLeast(3), (LONG_RUN_ROWS_FLAT * rowHeight).toInt().coerceAtLeast(3))
        removeBrokenBars(ink, w, h, bands)

        for (i in ink.indices) if (blocked[i] && !keepBlocked[i]) ink[i] = false
        for (e in blank) for (y in max(0, e.top) until min(h, e.bottom)) for (x in max(0, e.left) until min(w, e.right)) ink[y * w + x] = false
        debugSink?.invoke(column, ink)
        val marks = components(ink, w, h)
        val minHeight = MIN_MARK_HEIGHT * rowHeight
        val perBand = bands.map { ArrayList<Mark>() }
        for (m in marks) {
            if (m.box.height < minHeight || m.pixels.size < 0.02 * rowHeight * rowHeight) continue
            // Long flat marks are pieces of rules, not letters.
            if (m.box.width > MAX_MARK_FLATNESS * m.box.height) continue
            val cy = (m.box.top + m.box.bottom) / 2
            val k = bands.indexOfFirst { cy in it }
            if (k >= 0) perBand[k] += m
        }
        val area = rowHeight * rowHeight
        return perBand.mapIndexed { k, all ->
            // Colour of marks: from the stroke cores (the darker half, less mixed with the paper), minus the tint of
            // the band's background: thin strokes on tinted paper keep some of its colour (photo compression blurs
            // colour more than light).
            val bg = bandBg[k] ?: Lab(100.0, 0.0, 0.0)
            fun colourOf(marks: List<Mark>): Lab {
                val px = marks.flatMap { it.pixels.asList() }.map { lab[it] }.sortedBy { it.l }
                val core = px.take(max(1, px.size / 2))
                return Lab(core.map { it.l }.median(), core.map { it.a }.median() - bg.a, core.map { it.b }.median() - bg.b)
            }
            val ms = if (keepMark == null) all else all.filter { keepMark(colourOf(listOf(it))) }
            if (ms.isEmpty()) return@mapIndexed CellInk(0.0, 0.0, null, null)
            val tallest = ms.maxOf { it.box.height }
            // The cell's colour comes from its tall marks only: the handwritten letter, not printed words beside it.
            val color = colourOf(ms.filter { it.box.height >= TALL_SHARE * tallest })
            val markColours = ms.filter { it.box.height >= 0.6 * tallest }.map { colourOf(listOf(it)) }
            CellInk(
                ms.sumOf { it.pixels.size } / area, tallest / rowHeight, color, ms.map { it.box }.reduce(PixelBox::union),
                shapeOf(ms, w, rowHeight), markColours,
            )
        }
    }

    /**
     * The colour of printed marks mixed with the handwriting (week numbers in colour), or null. Found from cells
     * holding two tall marks of clearly different colours: one is printed, the one whose colour fewer cells share.
     * At least two such cells must agree. Measure again with a filter dropping marks of that colour.
     */
    fun printedColour(cells: List<CellInk>): Lab? {
        val inked = cells.filter { it.inked }
        fun ab(p: Lab, q: Lab) = hypot(p.a - q.a, p.b - q.b)
        fun support(c: Lab) = inked.count { ab(it.color!!, c) < SAME_COLOUR }
        val printed = inked.mapNotNull { cell ->
            val cs = cell.markColours
            var pair: Pair<Lab, Lab>? = null
            var far = DIFFERENT_COLOUR
            for (i in cs.indices) for (j in i + 1 until cs.size) if (ab(cs[i], cs[j]) >= far) { far = ab(cs[i], cs[j]); pair = cs[i] to cs[j] }
            pair?.let { (p, q) -> if (support(p) < support(q)) p else q }
        }
        if (printed.size < 2) return null
        val centre = Lab(printed.map { it.l }.median(), printed.map { it.a }.median(), printed.map { it.b }.median())
        // Printed marks are a minority of the cells: a person's colour is never taken for print.
        return centre.takeIf { printed.count { ab(it, centre) < SAME_COLOUR } >= 0.75 * printed.size && support(centre) <= 0.25 * inked.size }
    }

    /** Colours closer than this (a, b) are the same ink; farther than [DIFFERENT_COLOUR], different inks. */
    const val SAME_COLOUR = 10.0
    const val DIFFERENT_COLOUR = 20.0

    /** Side of the grid describing a letter's shape. */
    const val SHAPE_GRID = 5

    /**
     * Shape of the letter among [marks]: the tallest mark and the marks beside it (a stroke drawn apart), as ink
     * densities on a grid over their box (mean 1), then the box's width / height.
     */
    private fun shapeOf(marks: List<Mark>, w: Int, rowHeight: Double): DoubleArray {
        val main = marks.maxBy { it.box.height }
        val reach = 0.3 * rowHeight
        val parts = marks.filter { m ->
            m === main || (m.box.height >= 0.2 * main.box.height &&
                m.box.right >= main.box.left - reach && m.box.left <= main.box.right + reach)
        }
        val box = parts.map { it.box }.reduce(PixelBox::union)
        val g = SHAPE_GRID
        val grid = DoubleArray(g * g)
        var total = 0.0
        for (m in parts) for (i in m.pixels) {
            val x = i % w
            val y = i / w
            val gx = ((x - box.left) * g / box.width.coerceAtLeast(1)).coerceIn(0, g - 1)
            val gy = ((y - box.top) * g / box.height.coerceAtLeast(1)).coerceIn(0, g - 1)
            grid[gy * g + gx] += 1.0
            total += 1.0
        }
        if (total > 0) for (k in grid.indices) grid[k] *= grid.size / total
        return grid + doubleArrayOf(box.width.toDouble() / box.height.coerceAtLeast(1))
    }

    /** Mean colour of the brightest quarter of [image] (the paper), per channel, at least 1. */
    fun paperWhite(image: ArgbImage): IntArray {
        val lum = IntArray(image.pixels.size) { i -> val p = image.pixels[i]; (((p shr 16) and 0xFF) * 3 + ((p shr 8) and 0xFF) * 6 + (p and 0xFF)) / 10 }
        val hist = IntArray(256)
        lum.forEach { hist[it]++ }
        var acc = 0
        var cut = 255
        while (cut > 0 && acc + hist[cut] < image.pixels.size / 4) { acc += hist[cut]; cut-- }
        var r = 0L; var g = 0L; var b = 0L; var n = 0L
        for (i in lum.indices) if (lum[i] >= cut) {
            val p = image.pixels[i]
            r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; n++
        }
        if (n == 0L) return intArrayOf(255, 255, 255)
        return intArrayOf(max(1L, r / n).toInt(), max(1L, g / n).toInt(), max(1L, b / n).toInt())
    }

    /**
     * Clears the coloured bars drawn along a column that the run test misses: on a tinted row the bar can look like
     * the background, which cuts it into one-row pieces. A column x is a bar in a band when the band is inked over
     * almost its whole height at x, and so is a band one or two rows away; the band between two such is cleared too.
     */
    private fun removeBrokenBars(ink: BooleanArray, w: Int, h: Int, bands: List<IntRange>) {
        val full = Array(bands.size) { k ->
            val y0 = max(0, bands[k].first)
            val y1 = min(h - 1, bands[k].last)
            BooleanArray(w) { x ->
                val n = y1 - y0 + 1
                fun inked(y: Int) = (max(0, x - 1)..min(w - 1, x + 1)).any { ink[y * w + it] }
                // A bar crosses the band from edge to edge; a handwritten stroke seldom touches both edges.
                n > 2 && inked(y0) && inked(y1) && (y0..y1).count { inked(it) } >= BAR_COVER * n
            }
        }
        fun at(k: Int, x: Int) = k in bands.indices && full[k][x]
        val clear = Array(bands.size) { BooleanArray(w) }
        for (k in bands.indices) for (x in 0 until w) {
            val bar = at(k, x) && (at(k - 1, x) || at(k + 1, x) || at(k - 2, x) || at(k + 2, x))
            val between = !at(k, x) && at(k - 1, x) && at(k + 1, x)
            if (bar || between) for (dx in -2..2) if (x + dx in 0 until w) clear[k][x + dx] = true
        }
        for (k in bands.indices) for (y in max(0, bands[k].first)..min(h - 1, bands[k].last)) for (x in 0 until w) {
            if (clear[k][x]) ink[y * w + x] = false
        }
    }

    /** Share of a band's height inked at one x for a bar. */
    private const val BAR_COVER = 0.9

    /** Colour distance (a, b) from the background above which ink in an excluded area is kept. */
    private const val EXCLUDED_KEEP_COLOUR = 15.0

    /** Clears vertical runs of [ink] of at least [vertical] pixels and horizontal runs of at least [horizontal]. */
    private fun removeLongRuns(ink: BooleanArray, w: Int, h: Int, vertical: Int, horizontal: Int) {
        // Both directions on the same mask, before clearing: clearing the rules first would cut a bar into pieces.
        // A slightly slanted rule steps from one pixel row to the next: runs are measured over three rows.
        val rows = BooleanArray(ink.size)
        fun near(x: Int, y: Int) = (max(0, y - 1)..min(h - 1, y + 1)).any { ink[it * w + x] }
        for (y in 0 until h) {
            var x = 0
            while (x < w) {
                if (!near(x, y)) { x++; continue }
                var e = x
                while (e < w && near(e, y)) e++
                if (e - x >= horizontal) for (k in x until e) if (ink[y * w + k]) rows[y * w + k] = true
                x = e
            }
        }
        val cols = BooleanArray(ink.size)
        for (x in 0 until w) {
            var y = 0
            while (y < h) {
                if (!ink[y * w + x]) { y++; continue }
                var e = y
                while (e < h && ink[e * w + x]) e++
                if (e - y >= vertical) for (k in y until e) cols[k * w + x] = true
                y = e
            }
        }
        clearWithFringe(ink, rows, w, h)
        clearWithFringe(ink, cols, w, h)
    }

    /** Clears [clear] pixels of [ink] and their neighbours: a rule is two or three pixels thick, with a lighter fringe. */
    private fun clearWithFringe(ink: BooleanArray, clear: BooleanArray, w: Int, h: Int) {
        for (i in clear.indices) if (clear[i]) {
            val x = i % w
            val y = i / w
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx; val ny = y + dy
                if (nx in 0 until w && ny in 0 until h) ink[ny * w + nx] = false
            }
        }
    }

    private class Mark(val pixels: IntArray, val box: PixelBox)

    /** 8-connected groups of [ink] pixels. */
    private fun components(ink: BooleanArray, w: Int, h: Int): List<Mark> {
        val seen = BooleanArray(ink.size)
        val result = ArrayList<Mark>()
        val stack = IntArray(ink.size)
        for (start in ink.indices) {
            if (!ink[start] || seen[start]) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            val px = ArrayList<Int>()
            var l = w; var t = h; var r = 0; var b = 0
            while (sp > 0) {
                val i = stack[--sp]
                px += i
                val x = i % w; val y = i / w
                l = min(l, x); t = min(t, y); r = max(r, x + 1); b = max(b, y + 1)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx; val ny = y + dy
                    if (nx !in 0 until w || ny !in 0 until h) continue
                    val j = ny * w + nx
                    if (ink[j] && !seen[j]) { seen[j] = true; stack[sp++] = j }
                }
            }
            result += Mark(px.toIntArray(), PixelBox(l, t, r, b))
        }
        return result
    }

    /** Groups of colours: [labels] (index into [centers]) per input colour, [margins] how clearly each belongs. */
    class Clusters(val centers: List<Lab>, val labels: IntArray, val margins: DoubleArray) {
        val k: Int get() = centers.size
    }

    /** Below this margin a cell's colour sits between two groups. */
    const val CLEAR_MARGIN = 0.35

    /** Fewest members of a group, as a share of the inked cells (an odd cell is not a person). */
    private const val MIN_GROUP_SHARE = 0.08

    /** Average silhouette needed to split the cells into several groups at all. */
    private const val MIN_SILHOUETTE = 0.45

    /**
     * Groups [colors] by hue and chroma (a, b), trying 1 to [maxK] groups and keeping the clearest split
     * (silhouette). Deterministic. [margins]: 1 = right on its group, 0 = halfway to the next group.
     */
    fun cluster(colors: List<Lab>, maxK: Int = 4): Clusters {
        // Inks closer than SAME_COLOUR are one ink, however tight each group (one pen, strokes of different widths).
        val groups = clusterPoints(colors.map { doubleArrayOf(it.a, it.b) }, maxK, COLOUR_SEED_RADIUS, minGap = SAME_COLOUR)
        val centers = (0 until groups.k).map { c ->
            val m = colors.filterIndexed { i, _ -> groups.labels[i] == c }
            Lab(m.map { it.l }.average(), m.map { it.a }.average(), m.map { it.b }.average())
        }
        return Clusters(centers, groups.labels, groups.margins)
    }

    /** Groups of letter shapes ([CellInk.shape]): [ShapeClusters.centers] are the mean shapes. */
    class ShapeClusters(val centers: List<DoubleArray>, val labels: IntArray, val margins: DoubleArray) {
        val k: Int get() = centers.size
    }

    /**
     * Groups letters by shape, for writing all in one colour: same method as [cluster], on the shape grid. Less
     * sure than colour; [margins] tell the letters between two groups.
     */
    fun clusterShapes(shapes: List<DoubleArray>, maxK: Int = 4): ShapeClusters {
        // Blurred grid (a stroke one cell off is nearly the same letter) and the weighted aspect.
        val pts = shapes.map { f -> blur(f.copyOf(SHAPE_GRID * SHAPE_GRID)) + doubleArrayOf(ASPECT_WEIGHT * f.last()) }
        val nearest = pts.map { p -> pts.filter { it !== p }.minOfOrNull { dist(p, it) } ?: 0.0 }
        // Shapes split less cleanly than colours (silhouette): the number of groups is chosen by the spread.
        val groups = clusterPoints(pts, maxK, 1.5 * nearest.median().coerceAtLeast(1e-6), SHAPE_MIN_SILHOUETTE, elbow = true)
        return ShapeClusters(groups.centers.map { c -> DoubleArray(c.size) { i -> if (i == c.lastIndex) c[i] / ASPECT_WEIGHT else c[i] } }, groups.labels, groups.margins)
    }

    /** Silhouette needed to split letters by shape. */
    private const val SHAPE_MIN_SILHOUETTE = 0.25

    /** A further shape group must leave at most this share of the spread (sum of squared distances to the centres). */
    private const val ELBOW_RATIO = 0.8

    /** Smallest distance between two group centres (every group non-empty). */
    private fun centreGap(pts: List<DoubleArray>, labels: IntArray, k: Int): Double {
        val centres = (0 until k).map { c ->
            val m = pts.filterIndexed { i, _ -> labels[i] == c }
            DoubleArray(pts[0].size) { d -> m.sumOf { it[d] } / m.size }
        }
        return centres.indices.minOf { i -> centres.indices.filter { it != i }.minOf { dist(centres[i], centres[it]) } }
    }

    private fun spread(pts: List<DoubleArray>, labels: IntArray): Double {
        var total = 0.0
        for (c in 0..(labels.maxOrNull() ?: 0)) {
            val m = pts.filterIndexed { i, _ -> labels[i] == c }
            if (m.isEmpty()) continue
            val centre = DoubleArray(m[0].size) { d -> m.sumOf { it[d] } / m.size }
            total += m.sumOf { dist(it, centre).pow(2) }
        }
        return total
    }

    /** 3 x 3 blur of a shape grid (centre weight 4, edges repeated). */
    private fun blur(grid: DoubleArray): DoubleArray {
        val g = SHAPE_GRID
        fun at(x: Int, y: Int) = grid[y.coerceIn(0, g - 1) * g + x.coerceIn(0, g - 1)]
        return DoubleArray(g * g) { i ->
            val x = i % g
            val y = i / g
            var s = 0.0
            for (dy in -1..1) for (dx in -1..1) s += at(x + dx, y + dy) * if (dx == 0 && dy == 0) 4 else 1
            s / 12
        }
    }

    /** Weight of the aspect ratio against one grid density in the shape distance. */
    private const val ASPECT_WEIGHT = 2.0

    private class Points(val centers: List<DoubleArray>, val labels: IntArray, val margins: DoubleArray) {
        val k: Int get() = centers.size
    }

    /**
     * k-means for k = 2..[maxK] (groups of at least [MIN_GROUP_SHARE]). Colours ([elbow] false): the split of best
     * silhouette, at least [minSilhouette]. Shapes ([elbow] true): one more group as long as it removes a good part
     * of the remaining spread ([ELBOW_RATIO]) and the split stays clear ([minSilhouette]). One group when no split is.
     */
    private fun clusterPoints(
        pts: List<DoubleArray>, maxK: Int, seedRadius: Double, minSilhouette: Double = MIN_SILHOUETTE, elbow: Boolean = false,
        minGap: Double = 0.0,
    ): Points {
        if (pts.isEmpty()) return Points(emptyList(), IntArray(0), DoubleArray(0))
        val minSize = max(3, (MIN_GROUP_SHARE * pts.size).toInt())
        var best: Pair<IntArray, Double>? = null
        var spread = spread(pts, IntArray(pts.size))
        for (k in 2..min(maxK, pts.size)) {
            val labels = kMeans(pts, k, seedRadius)
            val sizes = IntArray(k).also { s -> labels.forEach { s[it]++ } }
            val ratio = spread(pts, labels) / spread.coerceAtLeast(1e-9)
            val sil = if (sizes.any { it < minSize } || centreGap(pts, labels, k) < minGap) -1.0 else silhouette(pts, labels, k)
            debugTrace?.invoke("split k=$k sil=${"%.2f".format(sil)} spread=${"%.2f".format(ratio)}")
            if (elbow) {
                if (sil < minSilhouette || ratio > ELBOW_RATIO) break
                best = labels to sil
                spread *= ratio
            } else if (sil >= minSilhouette && (best == null || sil > best.second)) best = labels to sil
        }
        val labels = best?.first ?: IntArray(pts.size)
        val k = (labels.maxOrNull() ?: 0) + 1
        val dim = pts[0].size
        val centers = (0 until k).map { c ->
            val m = pts.filterIndexed { i, _ -> labels[i] == c }
            DoubleArray(dim) { d -> m.sumOf { it[d] } / m.size }
        }
        val margins = DoubleArray(pts.size) { i ->
            if (k == 1) 1.0 else {
                val d = centers.map { dist(it, pts[i]) }
                val own = d[labels[i]]
                val other = d.filterIndexed { c, _ -> c != labels[i] }.min()
                if (other <= 0.0) 0.0 else ((other - own) / other).coerceIn(-1.0, 1.0)
            }
        }
        return Points(centers, labels, margins)
    }

    /** Neighbourhood (a, b units) used to tell a colour shared by several cells from an odd one. */
    private const val COLOUR_SEED_RADIUS = 6.0

    private fun dist(p: DoubleArray, q: DoubleArray): Double {
        var s = 0.0
        for (i in p.indices) { val d = p[i] - q[i]; s += d * d }
        return sqrt(s)
    }

    /**
     * k-means seeded with the least coloured point, then each time the point farthest from the seeds, among the
     * points with a few close neighbours (an odd cell, ink mixed with a printed bar, does not seed a group).
     */
    private fun kMeans(pts: List<DoubleArray>, k: Int, seedRadius: Double): IntArray {
        val minNeighbours = max(2, (0.03 * pts.size).toInt())
        val dense = pts.filter { p -> pts.count { dist(p, it) <= seedRadius } > minNeighbours }.ifEmpty { pts }
        val seeds = ArrayList<DoubleArray>()
        seeds += dense.minBy { p -> sqrt(p.sumOf { it * it }) }
        while (seeds.size < k) seeds += dense.maxBy { p -> seeds.minOf { dist(p, it) } }
        val centers = seeds.map { it.copyOf() }.toMutableList()
        val labels = IntArray(pts.size)
        repeat(50) {
            var changed = false
            for (i in pts.indices) {
                val c = centers.indices.minBy { dist(pts[i], centers[it]) }
                if (c != labels[i]) { labels[i] = c; changed = true }
            }
            for (c in centers.indices) {
                val m = pts.filterIndexed { i, _ -> labels[i] == c }
                if (m.isNotEmpty()) centers[c] = DoubleArray(m[0].size) { d -> m.sumOf { it[d] } / m.size }
            }
            if (!changed && it > 0) return labels
        }
        return labels
    }

    private fun silhouette(pts: List<DoubleArray>, labels: IntArray, k: Int): Double {
        var total = 0.0
        for (i in pts.indices) {
            val sums = DoubleArray(k)
            val counts = IntArray(k)
            for (j in pts.indices) if (j != i) { sums[labels[j]] += dist(pts[i], pts[j]); counts[labels[j]]++ }
            val own = labels[i]
            if (counts[own] == 0) continue
            val a = sums[own] / counts[own]
            val b = (0 until k).filter { it != own && counts[it] > 0 }.minOfOrNull { sums[it] / counts[it] } ?: continue
            total += (b - a) / max(a, b).coerceAtLeast(1e-9)
        }
        return total / pts.size
    }

    /** Below this chroma an ink is black (or grey for a light one). */
    const val NEUTRAL_CHROMA = 7.0

    /**
     * Rough letter drawings on the [SHAPE_GRID] grid ("#" = stroke): the handwritten capitals of a rota. "Π" is an M
     * drawn as a gate.
     */
    private val LETTERS: List<Pair<String, String>> = listOf(
        "A" to "..#.. .#.#. .###. #...# #...#",
        "L" to "#.... #.... #.... #.... #####",
        "M" to "#...# ##.## #.#.# #...# #...#",
        "M" to "##### #...# #...# #...# #...#",
        "J" to "....# ....# ....# #...# .###.",
        "N" to "#...# ##..# #.#.# #..## #...#",
    )

    /** Correlation needed between a group's mean shape and a letter drawing to name the group after it. */
    private const val MIN_LETTER_MATCH = 0.6

    /**
     * The capital letter whose drawing best matches the mean [shape] of a group, or null when none clearly does.
     */
    fun letterOf(shape: DoubleArray): String? {
        val g = SHAPE_GRID * SHAPE_GRID
        val v = shape.copyOf(g)
        val scores = LETTERS.map { (letter, drawing) ->
            val t = drawing.filter { it != ' ' }.map { if (it == '#') 1.0 else 0.0 }.toDoubleArray()
            letter to correlation(v, t)
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.max() }.entries.sortedByDescending { it.value }
        val best = scores.first()
        val second = scores.getOrNull(1)?.value ?: 0.0
        return best.key.takeIf { best.value >= MIN_LETTER_MATCH && best.value - second >= 0.1 }
    }

    private fun correlation(x: DoubleArray, y: DoubleArray): Double {
        val mx = x.average()
        val my = y.average()
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for (i in x.indices) { sxy += (x[i] - mx) * (y[i] - my); sxx += (x[i] - mx).pow(2); syy += (y[i] - my).pow(2) }
        return if (sxx <= 0 || syy <= 0) 0.0 else sxy / sqrt(sxx * syy)
    }

    /** French name of an ink colour: "Noir", "Rouge", "Vert", "Bleu"… */
    fun colorName(c: Lab): String {
        if (c.chroma < NEUTRAL_CHROMA) return if (c.l < 60.0) "Noir" else "Gris"
        val h = c.hue
        return when {
            h < 50.0 || h >= 350.0 -> "Rouge"
            h < 80.0 -> "Orange"
            h < 115.0 -> "Jaune"
            h < 185.0 -> "Vert"
            h < 315.0 -> "Bleu"
            h < 335.0 -> "Violet"
            else -> "Rose"
        }
    }

    private fun List<Double>.median(): Double {
        if (isEmpty()) return 0.0
        val s = sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }
}
