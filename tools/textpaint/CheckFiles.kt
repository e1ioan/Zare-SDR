package dev.carpathian.sdr.tools.textpaint

import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.core.signalid.*
import dev.carpathian.sdr.core.spectrogram.FileSpectrogram
import dev.carpathian.sdr.core.textpaint.*
import java.io.File
import java.util.Locale
import kotlin.math.*

/** Fixed asymmetric "Fj.g" with both a dot and descender. Never depends on a platform font. */
private val ink =
    listOf(
        "#####....#..........",
        "##..................",
        "##.......#....####..",
        "####.....#...#...#..",
        "##.......#...#...#..",
        "##.......#....####..",
        "##....#..#.......#..",
        "......###.....###...",
    )

private fun bitmap(spec: PaintSpec): TextBitmap {
    val width = ink.first().length
    return TextBitmap(
        spec.rows,
        width,
        FloatArray(width * spec.rows) { idx ->
            val r = idx / width
            if (ink[r * ink.size / spec.rows][idx % width] == '#') 1f else 0f
        },
    )
}

private fun contrast(
    s: BurstSpectrogram,
    b: TextBitmap,
    spec: PaintSpec,
    firstMs: Double,
    flip: Boolean,
    reverse: Boolean,
): Double {
    var on = 0.0
    var off = 0.0
    var yes = 0
    var no = 0
    for (c in 0 until b.columns) {
        val t = firstMs + (c + 1.5) * spec.columnMs
        val row = s.centersMs.indices.minBy { abs(s.centersMs[it] - t) }
        for (r in 0 until b.rows) {
            val bin = ((spec.rowHz(r, b.rows) - s.firstHz) / s.stepHz).roundToInt()
            check(bin in 0 until s.bins)
            val v = s.relativeDb[row * s.bins + bin]
            if (b[if (flip) b.rows - r - 1 else r, if (reverse) b.columns - c - 1 else c] > .5) {
                on += v
                yes++
            } else {
                off += v
                no++
            }
        }
    }
    return on / yes - off / no
}

fun main(args: Array<String>) {
    val root = File(args[0]).apply { mkdirs() }
    val center = 145500000L
    if (args.getOrNull(1) == "benchmark") {
        val spec = PaintSpec.AUDIO_SCRIPT.copy(columnMs = 10.25)
        val plan = PaintPlan(bitmap(spec), PaintTarget.NFM, spec, 60)
        val file = File(root, "60s.sigmf")
        val start = System.nanoTime()
        PaintedFiles.write(file, plan, center)
        check(SigMfArchive.inspect(file).recording.samples == 60L * IQ_RATE)
        println("60 s NFM: ${(System.nanoTime()-start)/1e9} s, ${file.length()} bytes")
        File("/proc/self/status")
            .takeIf { it.exists() }
            ?.useLines { lines -> println(lines.first { it.startsWith("VmHWM:") }) }
        file.delete()
        return
    }
    if (args.getOrNull(1) == "samples") {
        for (t in PaintTarget.entries) {
            val file =
                File(root, t.name.lowercase() + if (t == PaintTarget.WAV) ".wav" else ".sigmf")
            val f = FileSpectrogram.open(file)
            val hint = checkNotNull(f.hint)
            val b = TextBitmap.fromRows(*File(root, "${t.name}.bitmap").readLines().toTypedArray())
            val spec = t.preset(t == PaintTarget.RF)
            val range =
                SignalTimeRange(
                    hint.first * 1000.0 / f.rate,
                    (hint.first + hint.length) * 1000.0 / f.rate,
                )
            val view = if (t == PaintTarget.NFM) SpectrogramView.FM_AUDIO else SpectrogramView.RF
            val s = checkNotNull(f.read(0, range, view, hint.widthHz))
            val good = contrast(s, b, spec, range.startMs, false, false)
            val flip = contrast(s, b, spec, range.startMs, true, false)
            val back = contrast(s, b, spec, range.startMs, false, true)
            check(good > max(flip, back) + 5)
            println(
                "${file.name} ${range.startMs}..${range.endMs} ms width=${hint.widthHz} Hz; painted-minus-blank $good dB, flipped $flip, reversed $back"
            )
        }
        return
    }
    // A deliberately narrow geometry forces three differently shaped pieces. Inspect the
    // last one from disk with the minimum admitted duration, then inspect the second WAV pass.
    for (t in PaintTarget.entries) {
        val spec = t.preset(false).copy(maxColumns = 8)
        val initial = PaintPlan(bitmap(spec), t, spec, 2)
        val p = PaintPlan(bitmap(spec), t, spec, max(2, initial.minimumSeconds))
        check(p.pieces.size >= 3)
        val file = File(root, "split." + if (t == PaintTarget.WAV) "wav" else "sigmf")
        PaintedFiles.write(file, p, center)
        val f = FileSpectrogram.open(file)
        for (pass in 0 until if (t == PaintTarget.WAV) 3 else 1) {
            var at = p.lead + pass * p.cycle
            for ((n, b) in p.pieces.withIndex()) {
                val start = at * 1000.0 / p.paintRate
                val end = (at + p.lengths[n]) * 1000.0 / p.paintRate
                val view =
                    if (t == PaintTarget.NFM) SpectrogramView.FM_AUDIO else SpectrogramView.RF
                val plot =
                    checkNotNull(f.read(0, SignalTimeRange(start, end), view, p.hint.widthHz))
                check(contrast(plot, b, spec, start, false, false) > 8) {
                    "Missing $t piece $n pass $pass"
                }
                at += p.slots[n]
            }
        }
        file.delete()
    }
    println("PASS all pieces from disk, including later windows and all three WAV passes")
    checkRecordings(root)
    for (t in PaintTarget.entries) for (script in listOf(false, true)) {
        val spec = t.preset(script)
        val p = PaintPlan(bitmap(spec), t, spec, 2)
        val tag = "${t.name}-${if(script) "script" else "block"}"
        for (noise in
            if (!script && t != PaintTarget.WAV) listOf(null, 20, 12, 6, 0) else listOf(null)) {
            val file =
                File(
                    root,
                    "$tag-${noise ?: "clean"}." + if (t == PaintTarget.WAV) "wav" else "sigmf",
                )
            PaintedFiles.write(file, p, center, noise)
            val f = FileSpectrogram.open(file)
            check(f.hint == p.hint && f.rate == t.rate && f.sections.single().end == p.frames)
            check(LibraryFiles.inspect(file).source == "Synthetic")
            if (t != PaintTarget.WAV) check(f.sections.single().listeningHz == center)
            val start = p.hint.first * 1000.0 / t.rate
            val range = SignalTimeRange(start, start + p.hint.length * 1000.0 / t.rate)
            val mode = if (t == PaintTarget.NFM) SpectrogramView.FM_AUDIO else SpectrogramView.RF
            if (noise != null && noise != 6) continue
            val s = checkNotNull(f.read(0, range, mode, p.hint.widthHz))
            val b = p.pieces.first()
            val good = contrast(s, b, spec, start, false, false)
            val flip = contrast(s, b, spec, start, true, false)
            val reverse = contrast(s, b, spec, start, false, true)
            println(
                "%s %s measured painted – blank %.2f dB, flipped %.2f, reversed %.2f"
                    .format(Locale.US, tag, noise ?: "clean", good, flip, reverse)
            )
            check(good > 7 && good > flip + 5 && good > reverse + 5)
        }
    }
}
