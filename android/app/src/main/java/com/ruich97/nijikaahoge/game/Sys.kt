package com.ruich97.nijikaahoge.game

/**
 * Construct Tween eases. The indices are the C3 runtime's predefined-ease
 * table positions (verified against the original game's c3runtime.js):
 * 0=default 1=noease 2-4=sine 5-7=elastic 8-10=back 11-13=bounce
 * 14=inCubic 15=outCubic 16=inOutCubic 17-19=quad 20-22=quart 23-25=quint
 * 26-28=circ 29-31=expo.
 * The curves are cubic-bezier keyframe splines, copied control-point-exact
 * from the runtime data; the game itself only uses 14/15/16.
 */
object Ease {
    // one bezier segment: P0 + outgoing handle, P1 + incoming handle
    private class Seg(
        val x0: Float, val y0: Float,
        val c0x: Float, val c0y: Float,
        val c1x: Float, val c1y: Float,
        val x1: Float, val y1: Float
    ) {
        fun xAt(t: Float): Float {
            val u = 1f - t
            return u * u * u * x0 + 3f * u * u * t * c0x + 3f * u * t * t * c1x + t * t * t * x1
        }
        fun yAt(t: Float): Float {
            val u = 1f - t
            return u * u * u * y0 + 3f * u * u * t * c0y + 3f * u * t * t * c1y + t * t * t * y1
        }
        fun dxAt(t: Float): Float {
            val u = 1f - t
            return 3f * u * u * (c0x - x0) + 6f * u * t * (c1x - c0x) + 3f * t * t * (x1 - c1x)
        }
    }

    // two-keyframe spline helper: (0,0)-(1,1) with the runtime's handle values
    private fun simple(c0x: Float, c0y: Float, c1xRel: Float, c1yRel: Float) = arrayOf(
        Seg(0f, 0f, c0x, c0y, 1f + c1xRel, 1f + c1yRel, 1f, 1f)
    )

    private val splines: Map<Int, Array<Seg>> = mapOf(
        // easeincubic:  cp0=(.75,0) cp1=(1-.138,1-.321)
        14 to simple(0.75f, 0f, -0.138f, -0.321f),
        // easeoutcubic: cp0=(.138,.321) cp1=(1-.75,1)
        15 to simple(0.138f, 0.321f, -0.75f, 0f),
        // easeinoutcubic: three keyframes (0,0)-(.5,.5)-(1,1)
        16 to arrayOf(
            Seg(0f, 0f, 0.285f, 0f, 0.5f - 0.081f, 0.5f - 0.272f, 0.5f, 0.5f),
            Seg(0.5f, 0.5f, 0.5f + 0.081f, 0.5f + 0.272f, 1f - 0.285f, 1f, 1f, 1f)
        )
    )

    private fun evalSpline(segs: Array<Seg>, xIn: Float): Float {
        val x = xIn.coerceIn(0f, 1f)
        var seg = segs[0]
        for (s in segs) {
            if (x <= s.x1 || s === segs[segs.size - 1]) { seg = s; break }
        }
        // newton-solve x(t)=x; x is monotonic in t for these curves
        var t = (x - seg.x0) / (seg.x1 - seg.x0).coerceAtLeast(1e-6f)
        for (i in 0 until 8) {
            val err = seg.xAt(t) - x
            if (err * err < 1e-8f) break
            val d = seg.dxAt(t)
            if (kotlin.math.abs(d) < 1e-6f) break
            t = (t - err / d).coerceIn(0f, 1f)
        }
        return seg.yAt(t)
    }

    fun apply(idx: Int, t: Float): Float {
        val segs = splines[idx] ?: return t.coerceIn(0f, 1f)
        return evalSpline(segs, t)
    }
}

class Tween(
    val obj: Obj, var ease: Int, var dur: Float,
    var sx: Float, var sy: Float, var ex: Float, var ey: Float,
    var moveX: Boolean, var moveY: Boolean
) {
    var t = 0f
    val done get() = t >= dur
    fun tick(dt: Float) {
        t += dt
        val k = Ease.apply(ease, t / dur)
        if (moveX) obj.x = sx + (ex - sx) * k
        if (moveY) obj.y = sy + (ey - sy) * k
    }
}

class Tweens {
    private val list = ArrayList<Tween>()
    private val reusable = HashMap<Obj, Tween>()
    fun to(obj: Obj, ex: Float, dur: Float, ease: Int): Tween {
        return restart(obj, ex, obj.y, dur, ease, false)
    }
    fun toXY(obj: Obj, ex: Float, ey: Float, dur: Float, ease: Int): Tween {
        return restart(obj, ex, ey, dur, ease, true)
    }
    private fun restart(obj: Obj, ex: Float, ey: Float, dur: Float, ease: Int, moveY: Boolean): Tween {
        // The event logic re-issues the same slide tween every tick while its
        // ivar condition holds. Restarting on every re-issue recaptures the
        // start position and resets the clock each frame, which turns the
        // motion into an exponential crawl that never reaches the target
        // (measured: ryo asymptotically approaching 1320 without arriving).
        // The original's effective behavior is a single uninterrupted tween,
        // so an identical in-flight tween is left running here.
        val active = list.firstOrNull { it.obj === obj && !it.done }
        if (active != null && active.ex == ex && active.moveY == moveY &&
            (!moveY || active.ey == ey) &&
            active.ease == ease && active.dur == dur) return active
        val tw = reusable.getOrPut(obj) { Tween(obj, ease, dur, obj.x, obj.y, ex, ey, true, moveY) }
        tw.sx = obj.x; tw.sy = obj.y; tw.ex = ex; tw.ey = ey
        tw.ease = ease; tw.dur = dur; tw.moveY = moveY; tw.t = 0f
        kill(obj)
        list.add(tw)
        return tw
    }
    fun kill(obj: Obj) { list.removeAll { it.obj === obj } }
    fun forget(obj: Obj) { kill(obj); reusable.remove(obj) }
    fun busy(obj: Obj): Boolean = list.any { it.obj === obj && !it.done }
    fun tick(dt: Float) {
        var i = list.size - 1
        while (i >= 0) {
            val tw = list[i]
            tw.tick(dt)
            if (tw.done) list.removeAt(i)
            i--
        }
    }
}

/**
 * Deferred-action scheduler reproducing C3's Wait / WaitForSignal /
 * WaitForPreviousActions semantics. Sequences are written as step lists:
 *   sched.seq( Wait(1f), Act{...}, WaitSignal("Z"), Act{...} )
 * Steps after a wait resume on the same object context (passed via lambda).
 */
class Scheduler {
    interface Step { fun advance(s: Seq): Boolean }
    class Act(val f: () -> Unit) : Step {
        override fun advance(s: Seq): Boolean { f(); return true }
    }
    class Wait(val sec: Float) : Step {
        override fun advance(s: Seq): Boolean {
            if (sec <= 0f) return true
            s.waitT = sec; return false
        }
    }
    class WaitSignal(val sig: String) : Step {
        override fun advance(s: Seq): Boolean { s.waitSig = sig; return false }
    }
    class WaitTweens(val obj: Obj, val tweens: Tweens) : Step {
        override fun advance(s: Seq): Boolean { s.waitTw = Pair(obj, tweens); return false }
    }

    class Seq(val steps: List<Step>, var i: Int = 0) {
        var waitT = 0f
        var waitSig: String? = null
        var waitTw: Pair<Obj, Tweens>? = null
        var dead = false
    }

    private val seqs = ArrayList<Seq>()
    private val pendingAdd = ArrayList<Seq>()
    private var ticking = false
    private val signals = HashMap<String, ArrayList<Seq>>()

    fun seq(vararg steps: Step) {
        val s = Seq(steps.toList())
        // actions may run new sequences while we iterate -> defer the add
        if (ticking) pendingAdd.add(s) else seqs.add(s)
        progress(s)
    }

    fun signal(name: String) {
        signals.remove(name)?.let { list -> for (s in list) progress(s) }
    }

    private fun progress(s: Seq) {
        s.waitSig = null; s.waitTw = null; s.waitT = 0f
        while (s.i < s.steps.size) {
            if (!s.steps[s.i].advance(s)) {
                s.i++
                s.waitSig?.let { sig -> signals.getOrPut(sig) { ArrayList() }.add(s) }
                return
            }
            s.i++
        }
        s.dead = true
    }

    fun tick(dt: Float) {
        ticking = true
        var i = 0
        while (i < seqs.size) {
            val s = seqs[i]
            if (s.dead) { seqs.removeAt(i); continue }
            if (s.waitT > 0) {
                s.waitT -= dt
                if (s.waitT <= 0) { s.waitT = 0f; progress(s) }
            } else if (s.waitTw != null) {
                val (o, tw) = s.waitTw!!
                if (!tw.busy(o)) { s.waitTw = null; progress(s) }
            }
            // waitSig seqs resume via signal()
            i++
        }
        ticking = false
        if (pendingAdd.isNotEmpty()) { seqs.addAll(pendingAdd); pendingAdd.clear() }
    }
}
