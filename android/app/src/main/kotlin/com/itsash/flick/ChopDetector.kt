package com.itsash.flick

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val MS = 1_000_000L
private const val NEVER = Long.MIN_VALUE / 2

/**
 * Chop twice (Motorola style). Input is linear acceleration (m/s², gravity removed), any
 * orientation, optionally paired with raw accelerometer ([addRawAccel], for free-fall rejection)
 * and gyroscope ([addGyro], for wrist-whip verification and tumble rejection). Pure Kotlin,
 * time based (ns timestamps), independent of the sample rate.
 *
 * Tuned on a recording of Motorola's own hardware chop-chop sensor (motorola edge 30,
 * tools/sensorrec): a chop is a whip, a hard swing along one axis (x for a phone held like a
 * knife) stopped just as hard, so the acceleration along that axis swings + then -. A double
 * chop is four such lobes in a row, alternating in sign, peaks 70-280 ms apart, the whole
 * gesture about 350 ms, with alternating wrist rotation (gyro z +-10-20 rad/s) perpendicular
 * to the chop axis. Lobe peaks were 34-90 m/s² when Motorola fired and at most ~37 when
 * it did not; the accelerometer saturates at 8 g, so strong chops read flat at ~75-80.
 */
class ChopDetector(var threshold: Float = DEFAULT_THRESHOLD) {
    companion object {
        const val DEFAULT_THRESHOLD = 30f
        const val MIN_THRESHOLD = 15f
        const val MAX_THRESHOLD = 60f
        const val LOW = 40f
        const val NORMAL = 30f
        const val HIGH = 22f

        /** Easiest level, used while the user trains. */
        const val TRAIN_THRESHOLD = 15f

        /** Training learns 60% of the weakest lobe of each double chop. */
        const val TRAIN_FRACTION = 0.6f
        const val CONE_COS = 0.7071f

        private const val FLOOR_FRACTION = 0.4f
        private const val LOBE_END = 60 * MS
        private const val MIN_LOBE_WIDTH = 20 * MS
        private const val MAX_LOBE_WIDTH = 300 * MS
        private const val MIN_LOBE_GAP = 45 * MS
        private const val MAX_LOBE_GAP = 300 * MS
        private const val MIN_CHAIN_SPAN = 160 * MS
        private const val MIN_PEAK_ALIGN = 0.70f
        private const val END_WAIT = 200 * MS
        private const val MIN_STRONG = 3
        private const val MIN_CHAIN = 4
        private const val MAX_STRONG = 8
        private const val MAX_LOBES = 10
        private const val COOLDOWN = 500 * MS
        private const val NOISE_TAU = 3f
        private const val BURST_FLOOR = 2.5f
        private const val BURST_END = 200 * MS

        // Free-fall (raw total acceleration near 0g): rejects drops and throws onto a bed.
        private const val FREEFALL_ACCEL = 3.0f
        private const val MID_FREEFALL_ACCEL = 2.5f
        private const val FREEFALL_MIN = 90 * MS
        private const val MID_FREEFALL_MIN = 55 * MS
        private const val FREEFALL_LOCKOUT = 1500 * MS
        private const val SENSOR_GAP = 100 * MS

        // Gyroscope: a hand-held double chop whips back and forth perpendicular to the chop axis
        // with small net rotation, unlike flat mattress bounces or spinning tumbles.
        private const val MAX_GYRO_LOBES = 20
        private const val GYRO_MIN_SAMPLES = 4
        private const val GYRO_THR_SCALE = 0.08f
        private const val GYRO_THR_MIN = 1.8f
        private const val GYRO_THR_MAX = 4.0f
        private const val GYRO_FLOOR_FRACTION = 0.5f
        private const val GYRO_LOBE_END = 50 * MS
        private const val MIN_GYRO_GAP = 35 * MS
        private const val MAX_GYRO_GAP = 450 * MS
        private const val MIN_GYRO_CHAIN = 3
        private const val MIN_GYRO_STRONG = 2
        private const val MAX_NET_ANGLE = 2.0f
        private const val MAX_NET_RATIO = 0.72f
        private const val MAX_GYRO_AXIS_COS = 0.75f

        /** Maps the sensitivity names to thresholds (m/s²). */
        fun forSensitivity(s: String): Float = when (s) {
            "low" -> LOW
            "high" -> HIGH
            else -> NORMAL
        }
    }

    /** Learned chop direction (unit vector, device coordinates) or null for any direction. */
    var axis: FloatArray? = null

    /** Set while the phone is covered (proximity near), when the pocket gate is on. */
    var blocked = false

    private var last = -1L
    private var muteUntil = Long.MIN_VALUE
    private var noiseMs = 0f
    private var cooldownUntil = NEVER

    // Free-fall state from raw accelerometer.
    private var lastRawT = NEVER
    private var freefallSince = -1L
    private var midFreefallSince = -1L
    private var freefallUntil = NEVER
    private var motionFreefall = false

    // Current motion.
    private var active = false
    private var motionStart = 0L
    private val trace = StringBuilder()
    private val sum = FloatArray(3)
    private var lobes = 0
    private var prevSign = 0
    private var prevPeakT = NEVER
    private var run = 0
    private var runMin = 0f
    private var chain = 0
    private var qualified = false

    // Stored linear-accel lobes for final-axis re-evaluation in endMotion.
    private var storedLobes = 0
    private val lobePeakTs = LongArray(MAX_LOBES)
    private val lobeWidths = LongArray(MAX_LOBES)
    private val lobePx = FloatArray(MAX_LOBES)
    private val lobePy = FloatArray(MAX_LOBES)
    private val lobePz = FloatArray(MAX_LOBES)

    // Current linear-accel lobe.
    private var lobeSign = 0
    private var lobeStart = 0L
    private var lobePeak = 0f
    private var lobePeakT = 0L
    private var lobePeakX = 0f
    private var lobePeakY = 0f
    private var lobePeakZ = 0f
    private var lobeBelowSince = -1L

    // Gyroscope tracking during active motion (snapshotted at each accel lobe close).
    private var lastGyroT = NEVER
    private var gyroSamples = 0
    private val gyroNet = FloatArray(3)
    private var gyroTravel = 0f
    private val gSum = FloatArray(3)
    private var gLobeCount = 0
    private val gPeakTs = LongArray(MAX_GYRO_LOBES)
    private val gPx = FloatArray(MAX_GYRO_LOBES)
    private val gPy = FloatArray(MAX_GYRO_LOBES)
    private val gPz = FloatArray(MAX_GYRO_LOBES)
    private var gLobeSign = 0
    private var gLobePeak = 0f
    private var gLobePeakT = 0L
    private var gLobePeakX = 0f
    private var gLobePeakY = 0f
    private var gLobePeakZ = 0f
    private var gLobeBelowSince = -1L

    // Snapshot of gyro state frozen at the last closed accel lobe (excludes END_WAIT aiming).
    private var snapGyroSamples = 0
    private val snapGyroNet = FloatArray(3)
    private var snapGyroTravel = 0f
    private val snapGSum = FloatArray(3)
    private var snapGLobeCount = 0
    private var snapHasOpen = false
    private var snapOpenT = 0L
    private var snapOpenX = 0f
    private var snapOpenY = 0f
    private var snapOpenZ = 0f

    private var burstMax = 0f
    private var burstLast = NEVER
    private var inBurst = false

    /** Current |a| (m/s²), for the live meter. */
    var level = 0f
        private set

    /** Peak |a| of the last burst of motion above 2.5 m/s², whatever its shape (live meter). */
    var burstPeak = 0f
        private set

    /** Incremented for every finished burst. */
    var burstSeq = 0
        private set

    /** Weaker lobe of the last chop (pair of strong lobes), and a counter. */
    var lastChopPeak = 0f
        private set
    var chopSeq = 0
        private set

    /** Weakest strong lobe of the double chop that fired last, for training. */
    var lastPeak = 0f
        private set

    /** Chop axis (unit) of the double chop that fired last, for training. */
    val lastAxis = FloatArray(3)

    /** Summary of the last finished motion, for diagnostics. */
    var lastMotion = ""
        private set
    var motionSeq = 0
        private set

    /** 1 when a first chop is waiting for its partner. */
    val pendingChops: Int get() = if (active && !qualified && run >= 2) 1 else 0

    /** Slow motion level (m/s², RMS over a few seconds), for the Test screen. */
    val noiseLevel: Float get() = sqrt(noiseMs)

    fun mute(untilNs: Long) {
        muteUntil = untilNs
        active = false
        midFreefallSince = -1L
    }

    /** Raw total acceleration (gravity included, m/s²) for free-fall rejection. */
    fun addRawAccel(t: Long, ax: Float, ay: Float, az: Float) {
        if (lastRawT != NEVER && t - lastRawT > SENSOR_GAP) {
            freefallSince = -1L
            midFreefallSince = -1L
        }
        lastRawT = t
        val rawMag = sqrt(ax * ax + ay * ay + az * az)
        if (rawMag < FREEFALL_ACCEL) {
            if (freefallSince < 0) freefallSince = t
            if (t - freefallSince >= FREEFALL_MIN) {
                freefallUntil = max(freefallUntil, t + FREEFALL_LOCKOUT)
                if (active) motionFreefall = true
            }
        } else {
            freefallSince = -1L
        }
        if (active && t >= muteUntil && !blocked && rawMag < MID_FREEFALL_ACCEL) {
            if (midFreefallSince < 0) midFreefallSince = t
            if (t - midFreefallSince >= MID_FREEFALL_MIN) {
                motionFreefall = true
                freefallUntil = max(freefallUntil, t + FREEFALL_LOCKOUT)
            }
        } else {
            midFreefallSince = -1L
        }
    }

    /** Gyroscope angular velocity (rad/s) for wrist-whip verification and tumble rejection. */
    fun addGyro(t: Long, gx: Float, gy: Float, gz: Float) {
        val dt = if (lastGyroT == NEVER || t <= lastGyroT) 0.01f else ((t - lastGyroT) / 1e9f).coerceIn(0.001f, 0.05f)
        lastGyroT = t
        if (!active || t < muteUntil || blocked) return

        gyroSamples++
        gyroNet[0] += gx * dt
        gyroNet[1] += gy * dt
        gyroNet[2] += gz * dt
        val gmag = sqrt(gx * gx + gy * gy + gz * gz)
        gyroTravel += gmag * dt

        if (gmag >= 0.5f) {
            val dot = gx * gSum[0] + gy * gSum[1] + gz * gSum[2]
            val s = (if (dot < 0f) -1f else 1f) * gmag
            gSum[0] += s * gx; gSum[1] += s * gy; gSum[2] += s * gz
        }
        val gn = sqrt(gSum[0] * gSum[0] + gSum[1] * gSum[1] + gSum[2] * gSum[2])
        if (gn < 1e-4f) return
        val gp = (gx * gSum[0] + gy * gSum[1] + gz * gSum[2]) / gn
        val agp = abs(gp)
        val thr = threshold.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
        val gFloor = GYRO_FLOOR_FRACTION * (GYRO_THR_SCALE * thr).coerceIn(GYRO_THR_MIN, GYRO_THR_MAX)

        if (agp >= gFloor) {
            val sign = if (gp > 0f) 1 else -1
            if (gLobeSign == 0) {
                startGyroLobe(t, sign, agp, gx, gy, gz)
            } else if (sign == gLobeSign) {
                gLobeBelowSince = -1L
                if (agp > gLobePeak) {
                    gLobePeak = agp; gLobePeakT = t
                    gLobePeakX = gx; gLobePeakY = gy; gLobePeakZ = gz
                }
            } else {
                closeGyroLobe()
                startGyroLobe(t, sign, agp, gx, gy, gz)
            }
        } else if (gLobeSign != 0) {
            if (gLobeBelowSince < 0) gLobeBelowSince = t
            if (t - gLobeBelowSince >= GYRO_LOBE_END) closeGyroLobe()
        }
    }

    fun add(t: Long, x: Float, y: Float, z: Float): Boolean {
        val mag = sqrt(x * x + y * y + z * z)
        level = mag
        if (t < muteUntil || blocked) {
            active = false
            midFreefallSince = -1L
            last = t
            return false
        }
        val dt = if (last < 0) 0.01f else ((t - last) / 1e9f).coerceIn(0.001f, 0.2f)
        last = t
        val thr = threshold.coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
        val floor = FLOOR_FRACTION * thr

        trackBurst(t, mag)
        val clip = min(mag, thr)
        noiseMs += (clip * clip - noiseMs) * min(1f, dt / NOISE_TAU)

        if (!active) {
            if (mag < floor) return false
            startMotion(t, x, y, z)
        }
        if (mag >= floor) {
            // Weighted by |a| again, so the big chop lobes set the axis, not the small sideways
            // samples at the start of a motion.
            val s = (if (x * sum[0] + y * sum[1] + z * sum[2] < 0f) -1f else 1f) * mag
            sum[0] += s * x; sum[1] += s * y; sum[2] += s * z
        }
        val n = sqrt(sum[0] * sum[0] + sum[1] * sum[1] + sum[2] * sum[2])
        if (n < 1e-6f) return false
        val p = (x * sum[0] + y * sum[1] + z * sum[2]) / n
        val ap = abs(p)

        if (ap >= floor) {
            val sign = if (p > 0f) 1 else -1
            if (lobeSign == 0) {
                startLobe(t, sign, ap, x, y, z)
            } else if (sign == lobeSign) {
                lobeBelowSince = -1L
                if (ap > lobePeak) {
                    lobePeak = ap; lobePeakT = t
                    lobePeakX = x; lobePeakY = y; lobePeakZ = z
                }
            } else {
                closeLobe(t, thr)
                startLobe(t, sign, ap, x, y, z)
            }
        } else if (lobeSign != 0) {
            if (lobeBelowSince < 0) lobeBelowSince = t
            if (t - lobeBelowSince >= LOBE_END) closeLobe(t, thr)
        }
        if (lobeSign == 0 && t - prevPeakT > END_WAIT) return endMotion(t, thr)
        return false
    }

    private fun startMotion(t: Long, x: Float, y: Float, z: Float) {
        active = true
        motionStart = t
        motionFreefall = false
        midFreefallSince = -1L
        trace.setLength(0)
        // Seeded so the first sample has a direction; it is added again as a strong sample.
        sum[0] = x * 1e-3f; sum[1] = y * 1e-3f; sum[2] = z * 1e-3f
        lobes = 0
        storedLobes = 0
        prevSign = 0
        prevPeakT = NEVER
        run = 0
        chain = 0
        qualified = false
        lobeSign = 0
        gyroSamples = 0
        gyroNet.fill(0f)
        gyroTravel = 0f
        gSum.fill(0f)
        gLobeCount = 0
        gLobeSign = 0
        snapGyroSamples = 0
        snapGyroNet.fill(0f)
        snapGyroTravel = 0f
        snapGSum.fill(0f)
        snapGLobeCount = 0
        snapHasOpen = false
    }

    private fun startLobe(t: Long, sign: Int, ap: Float, x: Float, y: Float, z: Float) {
        lobeSign = sign
        lobeStart = t
        lobePeak = ap
        lobePeakT = t
        lobePeakX = x
        lobePeakY = y
        lobePeakZ = z
        lobeBelowSince = -1L
    }

    private fun startGyroLobe(t: Long, sign: Int, agp: Float, gx: Float, gy: Float, gz: Float) {
        gLobeSign = sign
        gLobePeak = agp
        gLobePeakT = t
        gLobePeakX = gx
        gLobePeakY = gy
        gLobePeakZ = gz
        gLobeBelowSince = -1L
    }

    private fun closeGyroLobe() {
        if (gLobeCount < MAX_GYRO_LOBES) {
            gPeakTs[gLobeCount] = gLobePeakT
            gPx[gLobeCount] = gLobePeakX
            gPy[gLobeCount] = gLobePeakY
            gPz[gLobeCount] = gLobePeakZ
            gLobeCount++
        }
        gLobeSign = 0
        gLobeBelowSince = -1L
    }

    private fun snapshotGyro() {
        snapGyroSamples = gyroSamples
        for (i in 0..2) {
            snapGyroNet[i] = gyroNet[i]
            snapGSum[i] = gSum[i]
        }
        snapGyroTravel = gyroTravel
        snapGLobeCount = gLobeCount
        snapHasOpen = gLobeSign != 0
        if (snapHasOpen) {
            snapOpenT = gLobePeakT
            snapOpenX = gLobePeakX
            snapOpenY = gLobePeakY
            snapOpenZ = gLobePeakZ
        }
    }

    private fun closeLobe(t: Long, thr: Float) {
        val lobeEnd = if (lobeBelowSince >= 0) lobeBelowSince else t
        val width = lobeEnd - lobeStart
        val gap = lobePeakT - prevPeakT
        val alternates = prevSign != 0 && lobeSign != prevSign && gap in MIN_LOBE_GAP..MAX_LOBE_GAP
        if (storedLobes < MAX_LOBES) {
            lobePeakTs[storedLobes] = lobePeakT
            lobeWidths[storedLobes] = width
            lobePx[storedLobes] = lobePeakX
            lobePy[storedLobes] = lobePeakY
            lobePz[storedLobes] = lobePeakZ
            storedLobes++
        }
        snapshotGyro()
        lobes++
        chain = if (alternates) chain + 1 else 1
        prevSign = lobeSign
        prevPeakT = lobePeakT
        val strong = lobePeak >= thr && width in MIN_LOBE_WIDTH..MAX_LOBE_WIDTH
        // Lobe trace for diagnostics: sign+peak, peak time from motion start, width (ms).
        trace.append(if (lobeSign > 0) '+' else '-').append(lobePeak.toInt())
            .append('@').append((lobePeakT - motionStart) / MS).append(" w").append(width / MS).append(' ')
        lobeSign = 0
        if (!strong) {
            if (alternates && run >= MIN_STRONG && chain >= MIN_CHAIN) qualified = true
            run = 0
            return
        }
        if (run > 0 && alternates) {
            run++
            runMin = min(runMin, lobePeak)
        } else {
            run = 1
            runMin = lobePeak
        }
        if (run % 2 == 0) {
            chopSeq++
            lastChopPeak = runMin
        }
        if (run >= MIN_STRONG && chain >= MIN_CHAIN) qualified = true
    }

    private fun evaluateGyro(u: FloatArray, thr: Float): String? {
        if (snapGyroSamples < GYRO_MIN_SAMPLES) return null
        val gn = sqrt(snapGSum[0] * snapGSum[0] + snapGSum[1] * snapGSum[1] + snapGSum[2] * snapGSum[2])
        if (gn < 1e-4f) return "gyro(flat)"
        val gxAxis = snapGSum[0] / gn
        val gyAxis = snapGSum[1] / gn
        val gzAxis = snapGSum[2] / gn

        val gThr = (GYRO_THR_SCALE * thr).coerceIn(GYRO_THR_MIN, GYRO_THR_MAX)
        val gFloor = GYRO_FLOOR_FRACTION * gThr

        var prevGSign = 0
        var prevGPeakT = NEVER
        var gChain = 0
        var gStrong = 0
        var waveOk = false

        val total = snapGLobeCount + if (snapHasOpen) 1 else 0
        for (i in 0 until total) {
            val pt = if (i < snapGLobeCount) gPeakTs[i] else snapOpenT
            val vx = if (i < snapGLobeCount) gPx[i] else snapOpenX
            val vy = if (i < snapGLobeCount) gPy[i] else snapOpenY
            val vz = if (i < snapGLobeCount) gPz[i] else snapOpenZ
            val gp = vx * gxAxis + vy * gyAxis + vz * gzAxis
            val agp = abs(gp)
            if (agp < gFloor) continue
            val sign = if (gp > 0f) 1 else -1
            val strong = agp >= gThr
            val alt = prevGSign != 0 && sign != prevGSign && (pt - prevGPeakT) in MIN_GYRO_GAP..MAX_GYRO_GAP
            if (alt) {
                gChain++
                if (strong) gStrong++
            } else {
                gChain = 1
                gStrong = if (strong) 1 else 0
            }
            prevGSign = sign
            prevGPeakT = pt
            if (gChain >= MIN_GYRO_CHAIN && gStrong >= MIN_GYRO_STRONG) waveOk = true
        }
        if (!waveOk) return "gyro(no-whip)"

        val netAngle = sqrt(snapGyroNet[0] * snapGyroNet[0] + snapGyroNet[1] * snapGyroNet[1] + snapGyroNet[2] * snapGyroNet[2])
        if (netAngle > MAX_NET_ANGLE || snapGyroTravel < 1e-3f || netAngle > MAX_NET_RATIO * snapGyroTravel) {
            return "gyro(tumble %.1f/%.1f)".format(Locale.US, netAngle, snapGyroTravel)
        }
        val axisCos = abs(gxAxis * u[0] + gyAxis * u[1] + gzAxis * u[2])
        if (axisCos > MAX_GYRO_AXIS_COS) return "gyro(coaxial %.2f)".format(Locale.US, axisCos)
        return null
    }

    /** The motion ended: fires when it was a hand-held double chop. */
    private fun endMotion(t: Long, thr: Float): Boolean {
        active = false
        midFreefallSince = -1L
        val n = sqrt(sum[0] * sum[0] + sum[1] * sum[1] + sum[2] * sum[2])
        if (n < 1e-6f) return false
        val u = floatArrayOf(sum[0] / n, sum[1] / n, sum[2] / n)
        val floor = FLOOR_FRACTION * thr

        // Re-evaluate all lobes against the final fixed axis u (catches 3D tumbling and axis drift).
        var evalPrevSign = 0
        var evalPrevT = NEVER
        var evalChain = 0
        var evalRun = 0
        var evalRunMin = 0f
        var evalBestRun = 0
        var evalBestMin = 0f
        var evalQualified = false

        for (i in 0 until storedLobes) {
            val px = lobePx[i]; val py = lobePy[i]; val pz = lobePz[i]
            val proj = px * u[0] + py * u[1] + pz * u[2]
            val ap = abs(proj)
            if (ap < floor) {
                evalChain = 0
                evalRun = 0
                evalPrevSign = 0
                continue
            }
            val pmag = sqrt(px * px + py * py + pz * pz)
            val align = if (pmag > 1e-6f) ap / pmag else 0f
            val sign = if (proj > 0f) 1 else -1
            val gap = lobePeakTs[i] - evalPrevT
            val alt = evalPrevSign != 0 && sign != evalPrevSign && gap in MIN_LOBE_GAP..MAX_LOBE_GAP
            evalChain = if (alt) evalChain + 1 else 1
            evalPrevSign = sign
            evalPrevT = lobePeakTs[i]
            val strong = ap >= thr && align >= MIN_PEAK_ALIGN && lobeWidths[i] in MIN_LOBE_WIDTH..MAX_LOBE_WIDTH
            val spanOk = evalChain >= MIN_CHAIN && (lobePeakTs[i] - lobePeakTs[i - (MIN_CHAIN - 1)]) >= MIN_CHAIN_SPAN
            if (!strong) {
                if (alt && evalRun >= MIN_STRONG && spanOk) {
                    if (!evalQualified || evalRunMin > evalBestMin) evalBestMin = evalRunMin
                    evalQualified = true
                }
                evalRun = 0
            } else {
                if (evalRun > 0 && alt) {
                    evalRun++
                    evalRunMin = min(evalRunMin, ap)
                } else {
                    evalRun = 1
                    evalRunMin = ap
                }
                if (evalRun > evalBestRun) evalBestRun = evalRun
                if (evalRun >= MIN_STRONG && spanOk) {
                    if (!evalQualified || evalRunMin > evalBestMin) evalBestMin = evalRunMin
                    evalQualified = true
                }
            }
        }

        val ax = axis
        val onAxis = ax == null || abs(u[0] * ax[0] + u[1] * ax[1] + u[2] * ax[2]) >= CONE_COS
        val freefallOk = !motionFreefall && t >= freefallUntil
        val gyroReject = evaluateGyro(u, thr)
        val fire = evalQualified && evalBestRun <= MAX_STRONG && lobes <= MAX_LOBES &&
            onAxis && freefallOk && gyroReject == null && t >= cooldownUntil
        val note = when {
            fire -> ", fired"
            !freefallOk -> ", freefall"
            gyroReject != null -> ", $gyroReject"
            !onAxis -> ", off-axis"
            else -> ""
        }
        motionSeq++
        lastMotion = "lobes $lobes, strong in a row $evalBestRun, weakest %.1f, axis (%.2f, %.2f, %.2f)%s"
            .format(Locale.US, evalBestMin, u[0], u[1], u[2], note) + "; lobes: $trace"
        if (fire) {
            lastPeak = evalBestMin
            for (i in 0..2) lastAxis[i] = u[i]
            cooldownUntil = t + COOLDOWN
        }
        return fire
    }

    private fun trackBurst(t: Long, mag: Float) {
        if (mag >= BURST_FLOOR) {
            inBurst = true
            burstLast = t
            if (mag > burstMax) burstMax = mag
        } else if (inBurst && t - burstLast > BURST_END) {
            inBurst = false
            burstPeak = burstMax
            burstMax = 0f
            burstSeq++
        }
    }
}
