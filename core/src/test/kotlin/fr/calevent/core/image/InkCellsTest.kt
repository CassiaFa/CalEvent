package fr.calevent.core.image

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InkCellsTest {

    @Test
    fun `names ink colours in French`() {
        assertEquals("Rouge", InkCells.colorName(Lab.of(200, 40, 40)))
        assertEquals("Vert", InkCells.colorName(Lab.of(40, 140, 60)))
        assertEquals("Bleu", InkCells.colorName(Lab.of(40, 60, 190)))
        assertEquals("Noir", InkCells.colorName(Lab.of(30, 30, 32)))
    }

    @Test
    fun `groups colours, and one ink stays one group`() {
        val red = List(10) { Lab(50.0, 40.0 + it % 3, 20.0) }
        val green = List(10) { Lab(55.0, -30.0, 15.0 + it % 2) }
        val black = List(12) { Lab(30.0, 1.0, -1.0 + it % 2) }
        val c = InkCells.cluster(red + green + black)
        assertEquals(3, c.k)
        assertEquals(1, (c.labels.take(10)).toSet().size)
        // Same pen, tiny differences: not two people.
        assertEquals(1, InkCells.cluster(List(10) { Lab(30.0, 1.0, -2.0) } + List(10) { Lab(32.0, 3.0, 1.0) }).k)
    }

    @Test
    fun `an odd colour does not make a group of its own`() {
        val c = InkCells.cluster(List(15) { Lab(50.0, 40.0, 20.0) } + List(15) { Lab(30.0, 0.0, 0.0) } + Lab(60.0, -20.0, 40.0))
        assertEquals(2, c.k)
    }

    @Test
    fun `recognises drawn letters by shape and refuses noise`() {
        fun grid(s: String) = s.filter { it != ' ' }.map { if (it == '#') 1.0 else 0.0 }.toDoubleArray() + doubleArrayOf(0.8)
        assertEquals("L", InkCells.letterOf(grid("#.... #.... #.... #.... ####.")))
        assertEquals("A", InkCells.letterOf(grid("..#.. .#.#. .###. #...# #...#")))
        assertEquals("M", InkCells.letterOf(grid("##### #...# #...# #...# #...#")))
        assertNull(InkCells.letterOf(grid("##### ##### ##### ##### #####")))
    }

    @Test
    fun `finds the colour of printed marks beside the handwriting`() {
        fun cell(vararg marks: Lab) = InkCells.CellInk(0.2, 0.8, marks.first(), PixelBox(0, 0, 10, 10), null, marks.toList())
        val black = Lab(20.0, 2.0, -4.0)
        val orange = Lab(55.0, 18.0, 22.0)
        val cells = List(20) { cell(black) } + cell(black, orange) + cell(orange, black) + cell(black, orange)
        val printed = InkCells.printedColour(cells)
        assertTrue(printed != null && printed.a > 10, "$printed")
        assertNull(InkCells.printedColour(List(20) { cell(black) }))
    }
}
