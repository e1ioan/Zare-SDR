package dev.carpathian.sdr.textpaint

import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.room.Room
import dev.carpathian.sdr.*
import dev.carpathian.sdr.channels.ChannelDatabase
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.*
import dev.carpathian.sdr.core.spectrogram.FileSpectrogram
import dev.carpathian.sdr.core.textpaint.*
import dev.carpathian.sdr.library.LibraryRepository
import java.io.File
import java.nio.file.Files
import kotlin.math.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaintAndroidTest {
    @Test
    fun realFontsRetainCoverageAndRejectInvisibleInput() {
        for (style in TextStyle.entries) {
            val spec = PaintTarget.WAV.preset(style == TextStyle.SCRIPT)
            for (input in listOf("Fj.gyp", "CQ de Zare", "W".repeat(200), "i", ".")) {
                val b = TextRasterizer.render(input, style, spec)
                assertEquals(spec.rows, b.rows)
                assertFalse(b.columnIsBlank(0))
                assertFalse(b.columnIsBlank(b.columns - 1))
                if (input == "Fj.gyp") {
                    assertTrue(
                        (0 until b.rows).any { r ->
                            (0 until b.columns).any { b[r, it] in 0.06f..0.95f }
                        }
                    )
                    assertTrue((b.rows - 3 until b.rows).any { !b.rowIsBlank(it) })
                }
            }
            for (invalid in listOf(" ", "\u200B", 0xffff.toChar().toString(), "A".repeat(201))) {
                assertTrue(runCatching { TextRasterizer.render(invalid, style, spec) }.isFailure)
            }
        }
    }

    @Test
    fun blockLettersKeepBothCountersInTheWrittenSignal() {
        // WAV runs on every host. The JNI integration run also reads the two IQ formats.
        val targets =
            if (System.getenv("ZARE_PAINT_RECORDINGS") != null) PaintTarget.entries.toList()
            else listOf(PaintTarget.WAV)
        for (t in targets) for (glyph in listOf("B", "8")) {
            val spec = t.preset(false)
            val b = TextRasterizer.render(glyph, TextStyle.BLOCK, spec)
            assertEquals(if (t == PaintTarget.RF) 20 else 18, b.rows)
            val plan = PaintPlan(b, t, spec, 2)
            val file =
                File.createTempFile("block-detail", if (t == PaintTarget.WAV) ".wav" else ".sigmf")
            try {
                PaintedFiles.write(file, plan, 145500000)
                val reader = FileSpectrogram.open(file)
                val hint = checkNotNull(reader.hint)
                val start = hint.first * 1000.0 / t.rate
                val view =
                    if (t == PaintTarget.NFM) SpectrogramView.FM_AUDIO else SpectrogramView.RF
                val graph =
                    checkNotNull(
                        reader.read(
                            0,
                            SignalTimeRange(start, start + hint.length * 1000.0 / t.rate),
                            view,
                            hint.widthHz,
                        )
                    )
                // Read a vertical slice through the middle of the glyph. Both white spaces
                // must be appreciably quieter than the strokes immediately above and below.
                val col = b.columns / 2
                val time = start + (col + 1.5) * spec.columnMs
                val fft = graph.centersMs.indices.minBy { abs(graph.centersMs[it] - time) }
                val groups = mutableListOf<MutableList<Int>>()
                for (row in 0 until b.rows) {
                    val last = groups.lastOrNull()?.lastOrNull()
                    if (last == null || (b[row, col] >= .5f) != (b[last, col] >= .5f))
                        groups.add(mutableListOf())
                    groups.last().add(row)
                }
                val bands =
                    groups
                        .dropWhile { b[it.first(), col] < .5f }
                        .dropLastWhile { b[it.first(), col] < .5f }
                assertEquals("$t $glyph three strokes and two counters", 5, bands.size)
                fun db(row: Int): Float {
                    val bin =
                        ((spec.rowHz(row, b.rows) - graph.firstHz) / graph.stepHz).roundToInt()
                    return graph.relativeDb[fft * graph.bins + bin]
                }
                val contrast =
                    listOf(1, 3).map { gap ->
                        assertTrue("counter height", bands[gap].size >= 2)
                        val above = bands[gap - 1].maxOf(::db)
                        val below = bands[gap + 1].maxOf(::db)
                        min(above, below) - bands[gap].minOf(::db)
                    }
                println("$t $glyph upper/lower counter contrast $contrast dB")
                assertTrue("$t $glyph $contrast", contrast.all { it > 8f })
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun drawRecoveredWavUsingBothReceiverThemes() {
        for (style in TextStyle.entries) {
            val spec = PaintTarget.WAV.preset(style == TextStyle.SCRIPT)
            val p = PaintPlan(TextRasterizer.render("Fj.gyp", style, spec), PaintTarget.WAV, spec)
            val f = File.createTempFile("paint-", ".wav")
            try {
                PaintedFiles.write(f, p, 0)
                val range = SignalTimeRange(800.0, 800 + p.hint.length * 1000.0 / AUDIO_RATE)
                val spectrum =
                    checkNotNull(FileSpectrogram.open(f).read(0, range, SpectrogramView.RF, 16000))
                for (black in listOf(false, true)) {
                    val graph =
                        GraphColorPreferences(
                                RuntimeEnvironment.getApplication()
                                    .getSharedPreferences("test-paint", 0)
                            )
                            .read(black)
                    val image = Bitmap.createBitmap(640, 200, Bitmap.Config.ARGB_8888)
                    CanvasDrawScope().draw(
                        Density(1f),
                        LayoutDirection.Ltr,
                        Canvas(image.asImageBitmap()),
                        Size(640f, 200f),
                    ) {
                        drawMeasuredSpectrum(
                            spectrum,
                            range,
                            graph.signalColors,
                            receiverColorScheme(black).surfaceVariant,
                        )
                    }
                    val b = p.pieces.first()
                    val levels = (0..255).associateBy { graph.signalColors.levelArgb(it / 255f) }
                    fun score(flip: Boolean, reverse: Boolean, columns: IntRange): Double {
                        var bright = 0.0
                        var dark = 0.0
                        var yes = 0
                        var no = 0
                        for (c in columns) for (r in 0 until b.rows) {
                            val x = (640 * (c + 1.5) / (b.columns + 2)).toInt()
                            val bin = (spec.rowHz(r, b.rows) / spectrum.stepHz).roundToInt()
                            val y = (200 * (1 - (bin + .5) / spectrum.bins)).toInt()
                            val pixel = image.getPixel(x, y)
                            // Original goes through yellow to red and its perceived brightness is
                            // nonmonotone.
                            val level =
                                (levels[pixel]
                                        ?: (0..255).minBy { n ->
                                            val v = graph.signalColors.levelArgb(n / 255f)
                                            listOf(16, 8, 0).sumOf { shift ->
                                                val d =
                                                    ((v ushr shift) and 255) -
                                                        ((pixel ushr shift) and 255)
                                                d * d
                                            }
                                        })
                                    .toDouble()
                            val ink =
                                b[
                                    if (flip) b.rows - r - 1 else r,
                                    if (reverse) b.columns - c - 1 else c]
                            if (ink > .4) {
                                bright += level
                                yes++
                            } else {
                                dark += level
                                no++
                            }
                        }
                        return bright / yes - dark / no
                    }
                    val all = 0 until b.columns
                    val normal = score(false, false, all)
                    assertTrue(
                        "theme=$black style=$style normal=$normal",
                        normal > score(true, false, all) + 12 &&
                            normal > score(false, true, all) + 12,
                    )
                    val inkColumns = all.filter { c -> (0 until b.rows).any { b[it, c] > .4f } }
                    val first = inkColumns.first()
                    val last = inkColumns.last()
                    val left = score(false, false, first..min(first + 2, last))
                    val right = score(false, false, max(first, last - 2)..last)
                    println(
                        "Real glyphs theme=$black style=$style left=$left right=$right overall=$normal"
                    )
                    assertTrue("left $black $style $left", left > 5)
                    assertTrue("right $black $style $right", right > 5)
                }
            } finally {
                f.delete()
            }
        }
    }

    @Test
    fun libraryPublishRenameExportImportAndCancel() = runBlocking {
        val root = Files.createTempDirectory("paint-library").toFile()
        val db =
            Room.inMemoryDatabaseBuilder(
                    RuntimeEnvironment.getApplication(),
                    ChannelDatabase::class.java,
                )
                .allowMainThreadQueries()
                .build()
        val repo = LibraryRepository(root, db)
        try {
            for (t in PaintTarget.entries) {
                val style = if (t == PaintTarget.RF) TextStyle.SCRIPT else TextStyle.BLOCK
                val spec = t.preset(style == TextStyle.SCRIPT)
                val text = if (t == PaintTarget.RF) "zare" else "CQ de Zare"
                val b = TextRasterizer.render(text, style, spec)
                val p = PaintPlan(b, t, spec, 2)
                val id = repo.savePainting(p, 145500000, null, text) {}
                val created = checkNotNull(db.library().get(id))
                assertEquals(
                    if (t == PaintTarget.WAV) "$text - Spectro WAV" else "$text - Spectro IQ",
                    created.title,
                )
                assertFalse(created.path.contains(text))
                repo.edit(id, "Renamed sample", "", null)
                val f = repo.playable(id)
                assertEquals(p.hint, FileSpectrogram.open(f).hint)
                val row = checkNotNull(db.library().get(id))
                assertEquals("Synthetic", row.source)
                assertEquals("Renamed sample", row.title)
                val export = File(root, "unrelated-name.${f.extension}")
                export.outputStream().use { repo.export(id, it) }
                System.getenv("ZARE_PAINT_EXAMPLES")?.let { location ->
                    val dir = File(location).also { it.mkdirs() }
                    export.copyTo(
                        File(dir, "${t.name.lowercase()}.${f.extension}"),
                        overwrite = true,
                    )
                    File(dir, "${t.name}.bitmap").printWriter().use { out ->
                        for (r in 0 until p.pieces.first().rows) {
                            for (c in 0 until p.pieces.first().columns) out.print(
                                if (p.pieces.first()[r, c] > .4f) '#' else '.'
                            )
                            out.println()
                        }
                    }
                }
                val import =
                    if (t == PaintTarget.WAV)
                        File(root, "audio/Imported-unrelated.wav").also { dest ->
                            export.inputStream().use { WavImport.copy(it, dest) }
                        }
                    else {
                        export.inputStream().use {
                            importRecordedIq(it, File(root, "iq"), "unrelated-name")
                        }
                        File(root, "iq")
                            .listFiles()!!
                            .filter { it.name.startsWith("Imported-") }
                            .maxBy { it.lastModified() }
                    }
                repo.refresh()
                assertEquals(
                    "Synthetic",
                    db.library()
                        .all()
                        .single { it.path == import.relativeTo(root).invariantSeparatorsPath }
                        .source,
                )
                assertEquals(p.hint, FileSpectrogram.open(import).hint)
            }
            val prefix = "A".repeat(31) + "e\u0301"
            val longText = "$prefix another word"
            val longWav =
                PaintPlan(
                    TextRasterizer.render(longText, TextStyle.BLOCK, PaintSpec.AUDIO_BLOCK),
                    PaintTarget.WAV,
                    PaintSpec.AUDIO_BLOCK,
                )
            val id = repo.savePainting(longWav, 0, null, longText) {}
            assertEquals("$prefix… - Spectro WAV", db.library().get(id)?.title)
            repo.refresh()
            assertEquals("$prefix… - Spectro WAV", db.library().get(id)?.title)
            val before = db.library().all().size
            val plan =
                PaintPlan(
                    TextRasterizer.render("Cancel", TextStyle.BLOCK, PaintSpec.RF_BLOCK),
                    PaintTarget.RF,
                    PaintSpec.RF_BLOCK,
                    15,
                )
            val files = File(root, "iq").list()!!.toSet()
            for (cancel in listOf(true, false)) {
                val result = runCatching {
                    repo.savePainting(plan, 145500000, null, "Cancel") {
                        if (it >= 1)
                            if (cancel) throw CancellationException("cancel test")
                            else throw java.io.IOException("write failure test")
                    }
                }
                assertTrue(result.isFailure)
                assertEquals(files, File(root, "iq").list()!!.toSet())
                assertEquals(before, db.library().all().size)
            }
        } finally {
            db.close()
            root.deleteRecursively()
        }
        Unit
    }
}
