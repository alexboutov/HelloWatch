package com.natatometry.hellowatch

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Forward along the body's own roll axis, without the magnetometer (columns Pba and Vba).
 *
 * The swimmer's body rolls about its long axis. In the watch's own axes that axis is the
 * direction along which the gravity vector changes least while the body rolls. It is found
 * during the recording from the gravity vector alone:
 *   - the unit gravity vector of every row goes into a window of the last WINDOW_ROWS rows;
 *   - every UPDATE_EVERY rows, once the window is full: m = mean gravity of the window,
 *     t = the direction in which gravity moves most (the swing of the roll), candidate = m x t;
 *   - the candidate becomes the axis only if the window shows steady rolling:
 *       1. the mean gravity of its older half and of its newer half are within MAX_HALF_DEG;
 *       2. the swing along t is at least MIN_SWING in each half;
 *       3. along the candidate gravity changes by at most MAX_ALONG of its whole movement.
 *     Otherwise the axis found last is kept (rest at the wall, push-off, glide, turn).
 *
 * Pba  the linear acceleration along the axis with its vertical part (by the gravity of the
 *      row) taken out, m/s^2; null until an axis has been found.
 * Vba  running sum of Pba x dt from the first row with an axis, m/s; dt = the watch's own
 *      sampling period, one period per row.
 * The sign of the axis is a convention (its largest component positive, then kept through
 * the session); which end is forward is set by the push-off, in the analysis.
 * Used on the sensor thread only.
 */
class BodyAxisForward(private val periodSec: Double) {

    companion object {
        const val WINDOW_ROWS = 1200   // about 12 s
        const val UPDATE_EVERY = 50    // rows, about 0.5 s
        const val MIN_SWING = 0.02     // variance of the unit gravity vector along the swing
        const val MAX_ALONG = 0.05     // share of gravity's movement that lies along the axis
        const val MAX_HALF_DEG = 25.0
        private const val POWER_STEPS = 20
    }

    private val ring = DoubleArray(WINDOW_ROWS * 3)
    private var head = 0
    private var count = 0
    private var sinceUpdate = 0
    private val gravity = FloatArray(3)
    private var hasGravity = false
    private val axis = DoubleArray(3)
    private var hasAxis = false
    private val swing = DoubleArray(3) // t of the last update: where the next search starts
    private val minHalfCos = cos(Math.toRadians(MAX_HALF_DEG))

    /** Vba of the latest row, m/s. */
    var velocity = 0.0
        private set

    /** Call at the start of every session. */
    fun reset() {
        head = 0
        count = 0
        sinceUpdate = 0
        hasGravity = false
        hasAxis = false
        swing.fill(0.0)
        velocity = 0.0
    }

    /** Latest TYPE_GRAVITY values. */
    fun onGravity(values: FloatArray) {
        System.arraycopy(values, 0, gravity, 0, 3)
        hasGravity = true
    }

    /** Call once per row with its linear acceleration. Returns Pba, or null while there is no axis. */
    fun onRow(ax: Float, ay: Float, az: Float): Float? {
        if (!hasGravity) return null
        val gx = gravity[0].toDouble()
        val gy = gravity[1].toDouble()
        val gz = gravity[2].toDouble()
        val norm = sqrt(gx * gx + gy * gy + gz * gz)
        if (norm.isNaN() || norm < 1.0) return null
        val ux = gx / norm
        val uy = gy / norm
        val uz = gz / norm
        ring[head * 3] = ux
        ring[head * 3 + 1] = uy
        ring[head * 3 + 2] = uz
        head = (head + 1) % WINDOW_ROWS
        if (count < WINDOW_ROWS) count++
        sinceUpdate++
        if (count == WINDOW_ROWS && sinceUpdate >= UPDATE_EVERY) {
            sinceUpdate = 0
            update()
        }
        if (!hasAxis) return null
        val along = ax * axis[0] + ay * axis[1] + az * axis[2]
        val up = ax * ux + ay * uy + az * uz
        val p = along - up * (ux * axis[0] + uy * axis[1] + uz * axis[2])
        velocity += p * periodSec
        return p.toFloat()
    }

    /** One look at the full window; replaces the axis if the window shows steady rolling. */
    private fun update() {
        val half = WINDOW_ROWS / 2
        val s1 = DoubleArray(3) // sum of the older half
        val s2 = DoubleArray(3) // sum of the newer half
        var xx = 0.0; var xy = 0.0; var xz = 0.0; var yy = 0.0; var yz = 0.0; var zz = 0.0
        for (k in 0 until WINDOW_ROWS) {
            val i = ((head + k) % WINDOW_ROWS) * 3 // oldest row first
            val x = ring[i]; val y = ring[i + 1]; val z = ring[i + 2]
            val s = if (k < half) s1 else s2
            s[0] += x; s[1] += y; s[2] += z
            xx += x * x; xy += x * y; xz += x * z; yy += y * y; yz += y * z; zz += z * z
        }
        val n = WINDOW_ROWS.toDouble()
        val mx = (s1[0] + s2[0]) / n; val my = (s1[1] + s2[1]) / n; val mz = (s1[2] + s2[2]) / n
        val cxx = xx / n - mx * mx; val cxy = xy / n - mx * my; val cxz = xz / n - mx * mz
        val cyy = yy / n - my * my; val cyz = yz / n - my * mz; val czz = zz / n - mz * mz
        val total = cxx + cyy + czz
        if (total <= 0.0) return

        // t: the direction of the largest change of gravity, by power iteration.
        var tx = swing[0]; var ty = swing[1]; var tz = swing[2]
        if (tx * tx + ty * ty + tz * tz <= 0.0) {
            if (cxx >= cyy && cxx >= czz) tx = 1.0 else if (cyy >= czz) ty = 1.0 else tz = 1.0
        }
        for (step in 0 until POWER_STEPS) {
            val vx = cxx * tx + cxy * ty + cxz * tz
            val vy = cxy * tx + cyy * ty + cyz * tz
            val vz = cxz * tx + cyz * ty + czz * tz
            val len = sqrt(vx * vx + vy * vy + vz * vz)
            if (len <= 0.0) break
            tx = vx / len; ty = vy / len; tz = vz / len
        }
        swing[0] = tx; swing[1] = ty; swing[2] = tz

        // Rule 1: the two halves have the same mean posture.
        val n1 = sqrt(s1[0] * s1[0] + s1[1] * s1[1] + s1[2] * s1[2])
        val n2 = sqrt(s2[0] * s2[0] + s2[1] * s2[1] + s2[2] * s2[2])
        if (n1 <= 0.0 || n2 <= 0.0) return
        if ((s1[0] * s2[0] + s1[1] * s2[1] + s1[2] * s2[2]) / (n1 * n2) < minHalfCos) return

        // Rule 2: the swing along t is there in each half (variance about that half's own mean).
        var p1 = 0.0; var q1 = 0.0; var p2 = 0.0; var q2 = 0.0
        for (k in 0 until WINDOW_ROWS) {
            val i = ((head + k) % WINDOW_ROWS) * 3
            val p = ring[i] * tx + ring[i + 1] * ty + ring[i + 2] * tz
            if (k < half) { p1 += p; q1 += p * p } else { p2 += p; q2 += p * p }
        }
        val h = half.toDouble()
        if (min(q1 / h - (p1 / h) * (p1 / h), q2 / h - (p2 / h) * (p2 / h)) < MIN_SWING) return

        // Candidate axis = m x t; rule 3: gravity hardly changes along it.
        var cx = my * tz - mz * ty; var cy = mz * tx - mx * tz; var cz = mx * ty - my * tx
        val len = sqrt(cx * cx + cy * cy + cz * cz)
        if (len <= 1e-6) return
        cx /= len; cy /= len; cz /= len
        val along = cx * (cxx * cx + cxy * cy + cxz * cz) + cy * (cxy * cx + cyy * cy + cyz * cz) +
            cz * (cxz * cx + cyz * cy + czz * cz)
        if (along / total > MAX_ALONG) return

        val flip = if (hasAxis) {
            cx * axis[0] + cy * axis[1] + cz * axis[2] < 0.0
        } else {
            val largest = if (abs(cx) >= abs(cy) && abs(cx) >= abs(cz)) cx else if (abs(cy) >= abs(cz)) cy else cz
            largest < 0.0
        }
        val sign = if (flip) -1.0 else 1.0
        axis[0] = sign * cx; axis[1] = sign * cy; axis[2] = sign * cz
        hasAxis = true
    }
}
