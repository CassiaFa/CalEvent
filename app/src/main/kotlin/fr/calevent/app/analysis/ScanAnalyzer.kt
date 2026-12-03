package fr.calevent.app.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.core.graphics.scale
import fr.calevent.app.capture.CapturedPhotoStore
import fr.calevent.app.ocr.OcrDebugDump
import fr.calevent.app.ocr.createOcrEngine
import fr.calevent.core.Region
import fr.calevent.core.ShiftCodeTable
import fr.calevent.core.image.ArgbImage
import fr.calevent.core.image.GridDetector
import fr.calevent.core.image.OcrPreprocess
import fr.calevent.core.image.PhotoZones
import fr.calevent.core.parse.ParseResult
import fr.calevent.core.parse.ParseWarning
import fr.calevent.core.parse.RecognizedText
import fr.calevent.core.parse.ScheduleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * What the pipeline produced. [bitmap] is the image the text was read on: slot regions are fractions
 * of it, so it is the one to display (it may be the photo turned by a multiple of 90 degrees). [cells] are the cells
 * of the ruled table found on it (fractions of it too), used to highlight whole cells; empty without a grid.
 */
class AnalysisOutput(val result: ParseResult, val bitmap: Bitmap, val lineCount: Int, val cells: List<Region> = emptyList())

/** Pipeline steps reported to the UI. */
object AnalysisStep {
    const val DETECT = 0
    const val READ = 1
    const val STRUCTURE = 2
}

/**
 * Photo -> text -> slots, fully on the device. Detection (load the photo), Reading (ML Kit),
 * Structuring (the pure `:core` parser).
 *
 * Orientation: the text is first read upright (0 degrees). When the result looks wrong (the parser
 * reports a rotation, the text is scarce, or nothing was found) the image is turned by 90, 180 and
 * 270 degrees and read again; the attempt with the most slots (then the best layout score) wins.
 * Ties keep the earlier attempt, so an upright photo is never turned for nothing.
 */
class ScanAnalyzer {

    suspend fun analyze(
        context: Context,
        codes: ShiftCodeTable,
        today: LocalDate = LocalDate.now(),
        onStep: (Int) -> Unit,
    ): AnalysisOutput = withContext(Dispatchers.Default) {
        onStep(AnalysisStep.DETECT)
        val original = minimumStep { CapturedPhotoStore.loadBitmap(context) }

        onStep(AnalysisStep.READ)
        createOcrEngine(context).use { engine ->
            val started = System.currentTimeMillis()
            var best = Attempt(0, original, engine.recognize(original), null)
            best = best.copy(result = ScheduleParser.parse(best.text, today, codes) { colourPixels(original) })
            if (needsOtherOrientations(best)) {
                for (degrees in intArrayOf(90, 180, 270)) {
                    currentCoroutineContext().ensureActive()
                    val turned = rotated(original, degrees)
                    val text = engine.recognize(turned)
                    val attempt = Attempt(degrees, turned, text, ScheduleParser.parse(text, today, codes) { colourPixels(turned) })
                    if (attempt.score > best.score) {
                        if (best.bitmap !== original) best.bitmap.recycle()
                        best = attempt
                    } else turned.recycle()
                }
            }
            if (best.bitmap !== original) original.recycle()
            padTo(started)

            onStep(AnalysisStep.STRUCTURE)
            val structStart = System.currentTimeMillis()
            val result = best.result!!
            OcrDebugDump.write(context, best.text)
            val cells = tableCells(best.bitmap)
            padTo(structStart)
            AnalysisOutput(result, best.bitmap, best.text.lines.size, cells)
        }
    }

    private class Attempt(val degrees: Int, val bitmap: Bitmap, val text: RecognizedText, val result: ParseResult?) {
        /** Slots found, plus the layout score (< 1) as a tie-breaker. */
        val score: Double get() = result?.let { (it.slots.size + (it.team?.cells?.size ?: 0)) + it.kindScore } ?: -1.0

        fun copy(result: ParseResult?) = Attempt(degrees, bitmap, text, result)
    }

    private fun needsOtherOrientations(a: Attempt): Boolean {
        val r = a.result ?: return true
        return r.rotationDegrees != 0 ||
            ParseWarning.ROTATED_QUARTER_TURN in r.warnings || ParseWarning.UPSIDE_DOWN in r.warnings ||
            ParseWarning.NO_SLOTS in r.warnings || a.text.lines.size < MIN_LINES
    }

    /** Cells of the ruled table of [bitmap] ([GridDetector] on a reduced gray copy), as fractions; empty on failure. */
    private fun tableCells(bitmap: Bitmap): List<Region> = try {
        val factor = minOf(1.0, GRID_SIDE.toDouble() / max(bitmap.width, bitmap.height))
        val w = max(1, (bitmap.width * factor).roundToInt())
        val h = max(1, (bitmap.height * factor).roundToInt())
        val small = if (factor < 1.0) bitmap.scale(w, h) else bitmap
        val argb = IntArray(w * h)
        try {
            small.getPixels(argb, 0, w, 0, 0, w, h)
        } finally {
            if (small !== bitmap) small.recycle()
        }
        val gray = IntArray(argb.size) { i ->
            val p = argb[i]
            (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }
        OcrPreprocess.prepare(gray, w, h).grid?.let { PhotoZones.cellsOf(it, w, h) }.orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Colour pixels of [bitmap] reduced to [INK_SIDE] on the long side, for the layouts read by ink colour (semester
     * calendar with handwritten letters). Only called by the parser when it needs them; null on failure.
     */
    private fun colourPixels(bitmap: Bitmap): ArgbImage? = try {
        val factor = minOf(1.0, INK_SIDE.toDouble() / max(bitmap.width, bitmap.height))
        val w = max(1, (bitmap.width * factor).roundToInt())
        val h = max(1, (bitmap.height * factor).roundToInt())
        val small = if (factor < 1.0) bitmap.scale(w, h) else bitmap
        try {
            IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }.let { ArgbImage(w, h, it) }
        } finally {
            if (small !== bitmap) small.recycle()
        }
    } catch (_: Exception) {
        null
    }

    private fun rotated(src: Bitmap, degrees: Int): Bitmap =
        Bitmap.createBitmap(src, 0, 0, src.width, src.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)

    /** Runs [block], keeping the step on screen at least [MIN_STEP_MILLIS] so it does not flash. */
    private suspend fun <T> minimumStep(block: suspend () -> T): T {
        val start = System.currentTimeMillis()
        val value = block()
        padTo(start)
        return value
    }

    private suspend fun padTo(start: Long) {
        val left = MIN_STEP_MILLIS - (System.currentTimeMillis() - start)
        if (left > 0) delay(left)
    }

    private companion object {
        const val MIN_STEP_MILLIS = 600L
        const val MIN_LINES = 6

        /** Long side of the copy the table grid is searched on for the highlighted cells. */
        const val GRID_SIDE = 1600

        /** Long side of the colour copy the handwritten letters are told apart on. */
        const val INK_SIDE = 1600
    }
}
