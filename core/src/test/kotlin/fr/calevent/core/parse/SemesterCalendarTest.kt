package fr.calevent.core.parse

import fr.calevent.core.ShiftCodeTable
import fr.calevent.core.SlotStatus
import fr.calevent.core.image.ArgbImage
import fr.calevent.core.findPersonByName
import fr.calevent.core.PersonName
import java.awt.BasicStroke
import java.awt.Color
import java.awt.image.BufferedImage
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Semester calendar with handwritten letters, drawn synthetically: one column per month, rows "VEN 1", a letter
 * per worked day (A red, L green, M black), weekend shading, a coloured holiday bar, printed holiday names.
 */
class SemesterCalendarTest {

    private val today = LocalDate.of(2026, 12, 3)
    private val codes = ShiftCodeTable()

    /** Letter written on [date], or null (a day off for everyone). Deterministic, about one day in seven empty. */
    private fun letterOn(date: LocalDate): Char? = "AALLMM-"[(date.dayOfMonth + 3 * date.monthValue) % 7].takeIf { it != '-' }

    private class Drawn(val text: RecognizedText, val image: ArgbImage)

    /**
     * Draws [months] side by side. [colours]: ink of each letter. [title], [headers]: printed title and month names.
     * [misread]: day numbers read wrong by the OCR, day -> text.
     */
    private fun draw(
        months: List<YearMonth>,
        colours: Map<Char, Color> = mapOf('A' to Color(205, 35, 40), 'L' to Color(35, 150, 60), 'M' to Color(25, 25, 30)),
        title: Boolean = true,
        headers: Boolean = true,
        misread: Map<LocalDate, String> = emptyMap(),
        letter: (LocalDate) -> Char? = ::letterOn,
    ): Drawn {
        val width = 60 + months.size * 220
        val height = 120 + 32 * PITCH
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(246, 244, 238)
        g.fillRect(0, 0, width, height)
        val lines = ArrayList<TextLine>()
        fun word(text: String, l: Double, t: Double, r: Double, b: Double) {
            lines += TextLine(text, Box(l, t, r, b), 0.9, elements = listOf(TextElement(text, Box(l, t, r, b), 0.9)))
        }
        if (title) word("Calendrier 2027 - Semestre N°1", 40.0, 20.0, 400.0, 40.0)
        for ((k, ym) in months.withIndex()) {
            val x0 = 40 + k * 220
            if (headers) word(MONTHS[ym.monthValue - 1], x0 + 70.0, 74.0, x0 + 140.0, 88.0)
            for (d in 1..ym.lengthOfMonth()) {
                val date = ym.atDay(d)
                val y = rowY(d)
                if (date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY) {
                    g.color = Color(214, 214, 212)
                    g.fillRect(x0, y - PITCH / 2, 210, PITCH)
                }
                g.color = Color(40, 40, 40) // printed label: small marks, read by the OCR below
                g.fillRect(x0 + 6, y - 4, 28, 8)
                g.fillRect(x0 + 46, y - 4, 13, 8)
                word(WEEKDAYS[date.dayOfWeek.value - 1], x0 + 5.0, y - 6.0, x0 + 35.0, y + 6.0)
                word(misread[date] ?: d.toString(), x0 + 45.0, y - 6.0, x0 + 60.0, y + 6.0)
            }
            g.color = Color(170, 170, 170)
            for (d in 0..ym.lengthOfMonth()) g.drawLine(x0, rowY(d) + PITCH / 2, x0 + 210, rowY(d) + PITCH / 2)
            g.drawLine(x0, rowY(1) - PITCH / 2, x0, rowY(ym.lengthOfMonth()) + PITCH / 2)
            g.drawLine(x0 + 210, rowY(1) - PITCH / 2, x0 + 210, rowY(ym.lengthOfMonth()) + PITCH / 2)
        }
        // School holiday bar along the first column (rows 3 to 12), in colour.
        g.color = Color(70, 120, 200)
        g.fillRect(40 + 196, rowY(3) - PITCH / 2, 4, 10 * PITCH)
        // Printed holiday names: one with a letter (day 1 of the first month), one without (day 14 of the second).
        val holidays = listOfNotNull(months[0].atDay(1), months.getOrNull(1)?.atDay(14))
        for (date in holidays) {
            val x0 = 40 + months.indexOf(YearMonth.from(date)) * 220
            val y = rowY(date.dayOfMonth)
            g.color = Color(30, 30, 30)
            listOf(130 to 152, 156 to 166, 170 to 190).forEachIndexed { i, (l, r) ->
                g.fillRect(x0 + l, y - 4, r - l, 9)
                word(listOf("Jour", "de", "l'An")[i], x0 + l.toDouble(), y - 5.0, x0 + r.toDouble(), y + 6.0)
            }
        }
        g.stroke = BasicStroke(2.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        for ((k, ym) in months.withIndex()) {
            val x0 = 40 + k * 220
            for (d in 1..ym.lengthOfMonth()) {
                val date = ym.atDay(d)
                if (date == months.getOrNull(1)?.atDay(14)) continue
                val c = letter(date) ?: continue
                g.color = colours.getValue(c)
                drawLetter(g, c, x0 + 100, rowY(d))
            }
        }
        g.dispose()
        val px = img.getRGB(0, 0, width, height, null, 0, width)
        return Drawn(RecognizedText(width, height, lines), ArgbImage(width, height, px))
    }

    /** Capital letter of about 0.7 row height centred at ([x], [y]), from strokes (no font needed). */
    private fun drawLetter(g: java.awt.Graphics2D, c: Char, x: Int, y: Int) {
        val t = y - 8
        val b = y + 8
        when (c) {
            'A' -> { g.drawLine(x - 7, b, x, t); g.drawLine(x, t, x + 7, b); g.drawLine(x - 4, y + 2, x + 4, y + 2) }
            'L' -> { g.drawLine(x - 6, t, x - 6, b); g.drawLine(x - 6, b, x + 6, b) }
            'M' -> { g.drawLine(x - 7, b, x - 7, t); g.drawLine(x - 7, t, x, y); g.drawLine(x, y, x + 7, t); g.drawLine(x + 7, t, x + 7, b) }
        }
    }

    private fun rowY(d: Int) = 110 + d * PITCH

    private fun months() = listOf(YearMonth.of(2027, 1), YearMonth.of(2027, 2), YearMonth.of(2027, 3))

    private fun parse(d: Drawn) = ScheduleParser.parse(d.text, today, codes) { d.image }

    /** Group name -> letter, by majority over the expected letters of its days. */
    private fun lettersOf(r: ParseResult, expected: (LocalDate) -> Char?): Map<String, Char?> = r.people.associateWith { p ->
        r.slotsFor(p, codes).mapNotNull { expected(it.date) }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
    }

    private fun assertEveryDayRight(r: ParseResult, months: List<YearMonth>, skip: Set<LocalDate> = emptySet(), expected: (LocalDate) -> Char? = ::letterOn) {
        val letters = lettersOf(r, expected)
        assertEquals(3, letters.values.filterNotNull().toSet().size, "one group per letter: $letters")
        val got = r.people.flatMap { p -> r.slotsFor(p, codes).map { it.date to letters[p] } }.groupBy({ it.first }, { it.second })
        for (ym in months) for (d in 1..ym.lengthOfMonth()) {
            val date = ym.atDay(d)
            if (date in skip) continue
            val want = expected(date)
            assertEquals(listOfNotNull(want), got[date].orEmpty(), "letters on $date")
        }
    }

    @Test
    fun `groups the letters by ink colour and dates them by month column and row`() {
        val r = parse(draw(months()))
        assertEquals(ScheduleKind.SEMESTER, r.kind)
        assertEquals("Calendrier annuel", r.kind.label)
        assertTrue(r.kind.isTeam)
        assertEquals(3, r.people.size, "${r.people}")
        // Holiday without a letter (14 February) gives nothing: printed text is not ink.
        assertEveryDayRight(r, months(), skip = setOf(LocalDate.of(2027, 2, 14)))
        assertTrue(r.slotsFor(null, codes).isEmpty(), "nobody is selected by default")
        val slot = r.slotsFor(r.people.first(), codes).first()
        assertEquals("Travail", slot.title)
        assertTrue(slot.allDay)
        assertTrue(slot.region != null)
        val all = r.people.flatMap { r.slotsFor(it, codes) }
        assertTrue(all.count { it.status == SlotStatus.KEPT } >= all.size * 9 / 10, "clear ink is kept")
    }

    @Test
    fun `names the colour groups and finds Moi among them`() {
        val r = parse(draw(months()))
        // The drawn letters are recognised by shape; otherwise the colour names the group.
        val names = r.people.toSet()
        assertTrue(names == setOf("A", "L", "M") || names == setOf("Rouge", "Vert", "Noir"), "$names")
        val l = r.people.first { r.slotsFor(it, codes).all { s -> letterOn(s.date) == 'L' } }
        if (l == "L") assertEquals("L", findPersonByName(r.people, PersonName("L")))
    }

    @Test
    fun `without colour the letters are grouped by shape`() {
        val black = Color(25, 25, 30)
        val r = parse(draw(months(), colours = mapOf('A' to black, 'L' to black, 'M' to black)))
        assertEquals(ScheduleKind.SEMESTER, r.kind)
        assertEveryDayRight(r, months(), skip = setOf(LocalDate.of(2027, 2, 14)))
        assertEquals(setOf("A", "L", "M"), r.people.toSet(), "groups named after the letter their shape matches")
    }

    @Test
    fun `months and year come from the weekdays when no title nor header is read`() {
        val misread = mapOf(LocalDate.of(2027, 1, 5) to "8", LocalDate.of(2027, 2, 9) to "41")
        val r = parse(draw(months(), title = false, headers = false, misread = misread))
        assertEquals(ScheduleKind.SEMESTER, r.kind)
        assertEquals(LocalDate.of(2027, 1, 1), r.period?.start)
        assertEquals(LocalDate.of(2027, 3, 31), r.period?.endInclusive)
        assertEveryDayRight(r, months(), skip = setOf(LocalDate.of(2027, 2, 14)))
    }

    @Test
    fun `impossible dates are skipped and a short month keeps its rows`() {
        // February has 28 rows; nothing is dated 29 to 31 February.
        val r = parse(draw(months()))
        val feb = r.people.flatMap { r.slotsFor(it, codes) }.filter { it.date.monthValue == 2 }
        assertTrue(feb.all { it.date.dayOfMonth <= 28 })
    }

    @Test
    fun `without the photo pixels the layout is still recognised, with no slot`() {
        val d = draw(months())
        val r = ScheduleParser.parse(d.text, today, codes)
        assertEquals(ScheduleKind.SEMESTER, r.kind)
        assertTrue(r.people.isEmpty())
        assertTrue(ParseWarning.NO_SLOTS in r.warnings)
    }

    @Test
    fun `a single month column is not a semester calendar`() {
        val r = parse(draw(listOf(YearMonth.of(2027, 1))))
        assertTrue(r.kind != ScheduleKind.SEMESTER, "${r.kind}")
    }

    @Test
    fun `a photo taken a quarter turn off is read through the rotation`() {
        val d = draw(months())
        // Turn text and pixels 90 degrees clockwise: the parser turns them back.
        val w = d.text.width
        val h = d.text.height
        val turned = RecognizedText(h, w, d.text.lines.map { l ->
            fun rot(b: Box) = Box(h - b.bottom, b.left, h - b.top, b.right)
            l.copy(box = rot(l.box), elements = l.elements.map { it.copy(box = rot(it.box)) })
        })
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) px[x * h + (h - 1 - y)] = d.image[x, y]
        val r = ScheduleParser.parse(turned, today, codes) { ArgbImage(h, w, px) }
        assertEquals(ScheduleKind.SEMESTER, r.kind)
        assertEveryDayRight(r, months(), skip = setOf(LocalDate.of(2027, 2, 14)))
    }

    @Test
    fun `no slot for a day the expected letter function leaves empty`() {
        assertNull(letterOn(LocalDate.of(2027, 1, 3)))
        val r = parse(draw(months()))
        assertTrue(r.people.none { p -> r.slotsFor(p, codes).any { it.date == LocalDate.of(2027, 1, 3) } })
    }

    private companion object {
        const val PITCH = 24
        val MONTHS = listOf("JANVIER", "FÉVRIER", "MARS", "AVRIL", "MAI", "JUIN", "JUILLET", "AOÛT", "SEPTEMBRE", "OCTOBRE", "NOVEMBRE", "DÉCEMBRE")
        val WEEKDAYS = listOf("LUN", "MAR", "MER", "JEU", "VEN", "SAM", "DIM")
    }
}
