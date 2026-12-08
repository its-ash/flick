package com.itsash.flick

import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Replays a real recording (tools/sensorrec, `L` linear acceleration, `A` raw accelerometer,
 * `G` gyroscope + `CHOP` rows from Motorola's hardware chop-chop sensor) through [ChopDetector]
 * and prints, per threshold, how many Motorola chop-chops it caught and how many extra fires it
 * made. Skipped unless the env var CHOP_REC points at the CSV. Fed at 100 Hz like GestureEngine.
 */
class ChopReplayTest {
    private class Sample(val kind: Char, val tMs: Float, val x: Float, val y: Float, val z: Float)

    @Test
    fun replay() {
        val path = System.getenv("CHOP_REC")
        assumeTrue(path != null && File(path).exists())
        val step = (System.getenv("CHOP_STEP") ?: "2").toInt()
        val samples = mutableListOf<Sample>()
        val moto = mutableListOf<Double>()
        var lCount = 0
        var aCount = 0
        var gCount = 0
        File(path!!).forEachLine { line ->
            val p = line.split(',')
            when (p[0]) {
                "L" -> if (lCount++ % step == 0) samples += Sample('L', p[1].toFloat(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                "A" -> if (aCount++ % (step * 2).coerceAtLeast(1) == 0) samples += Sample('A', p[1].toFloat(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                "G" -> if (gCount++ % step == 0) samples += Sample('G', p[1].toFloat(), p[2].toFloat(), p[3].toFloat(), p[4].toFloat())
                "CHOP" -> moto += p[1].toDouble()
            }
        }
        samples.sortBy { it.tMs }
        println("samples L=$lCount A=$aCount G=$gCount (step $step), moto chop-chops ${moto.size}")
        for (thr in listOf(15f, 22f, 30f, 35f, 40f, 50f, 60f)) {
            val d = ChopDetector(thr)
            val fires = mutableListOf<Double>()
            val motions = StringBuilder()
            for (s in samples) {
                val t = ((s.tMs + 100_000.0) * 1_000_000.0).toLong()
                when (s.kind) {
                    'A' -> d.addRawAccel(t, s.x, s.y, s.z)
                    'G' -> d.addGyro(t, s.x, s.y, s.z)
                    'L' -> {
                        val seq = d.motionSeq
                        if (d.add(t, s.x, s.y, s.z)) fires += s.tMs.toDouble()
                        if (d.motionSeq != seq && d.lastMotion.contains("strong in a row 0").not()) {
                            val m = moto.minByOrNull { kotlin.math.abs(it - s.tMs) }
                            motions.append("  %8.2f s (moto %+5.0f ms): %s\n".format(s.tMs / 1000, s.tMs - (m ?: 0.0), d.lastMotion))
                        }
                    }
                }
            }
            if (thr == 30f) print(motions)
            // Flick fires when the motion has ended, a few hundred ms after Motorola's event.
            fun near(f: Double, m: Double) = f - m in -300.0..800.0
            val delays = moto.mapNotNull { m -> fires.firstOrNull { near(it, m) }?.minus(m) }
            val missed = moto.filter { m -> fires.none { near(it, m) } }.map { (it / 1000).toInt() }
            val extra = fires.filter { f -> moto.none { near(f, it) } }.map { (it / 1000).toInt() }
            println(
                "thr %4.1f: fires %2d, caught %2d / %d, missed at %s s, extra at %s s, delay after moto %s ms"
                    .format(thr, fires.size, delays.size, moto.size, missed, extra, delays.map { it.toInt() }.sorted())
            )
        }
    }
}
