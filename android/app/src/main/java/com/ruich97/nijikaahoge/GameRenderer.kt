package com.ruich97.nijikaahoge

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Build
import android.os.PowerManager
import com.ruich97.nijikaahoge.game.Emitter
import com.ruich97.nijikaahoge.game.FrameProbe
import com.ruich97.nijikaahoge.game.Game
import com.ruich97.nijikaahoge.game.Obj
import com.ruich97.nijikaahoge.gfx.SpriteBatch
import com.ruich97.nijikaahoge.gfx.Textures
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class GameRenderer(
    private val context: Context,
    private val lowEndProfile: Boolean = false
) : GLSurfaceView.Renderer {

    @Volatile var game: Game? = null
        private set

    private val batch = SpriteBatch()
    private lateinit var textures: Textures
    private val proj = FloatArray(16)
    private var viewW = 0
    private var viewH = 0
    private var lastT = System.nanoTime()
    private val debugMetrics = context.applicationInfo.flags and
        android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private var metricStart = lastT
    private var metricFrames = 0
    private var metricCpuNanos = 0L
    private var metricSimNanos = 0L
    private var metricPhysNanos = 0L
    private var metricDrawNanos = 0L
    private var metricPreNanos = 0L
    private var metricMaxFrameNanos = 0L
    private var metricMaxCpuNanos = 0L
    private var metricJank18 = 0
    private var metricJank25 = 0
    private var metricJank33 = 0
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private var eventTag: String? = null
    private var eventFramesLeft = 0
    private var refreshRate = 60f
    private var metricDtJitNanos = 0L

    init { FrameProbe.enabled = debugMetrics }

    // letterbox transform
    private var frameCount = 0
    private var lScale = 1f
    private var lOffX = 0f
    private var lOffY = 0f

    companion object {
        const val CW = 1280f
        const val CH = 1024f
        // app background color #f58484
        const val BG_R = 0xf5 / 255f
        const val BG_G = 0x84 / 255f
        const val BG_B = 0x84 / 255f
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        batch.init()
        textures = Textures(context.assets, lowEndProfile)
        textures.prewarmAll()
        // Context loss invalidates GL assets, but the live game remains valid.
        if (game == null) game = Game(context, lowEndProfile)
        if (lowEndProfile) {
            // Frequent touch/collect/feed cues first, then the long golden-feed
            // cues (5/7/8/9...). Leaving those cold made them decode on demand
            // and play 0.7-0.9 s after the feed animation.
            game?.snd?.preloadAllInBackground(listOf("0", "1", "2", "3", "4", "6"))
        }
        lastT = System.nanoTime()
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        viewW = w; viewH = h
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
            @Suppress("DEPRECATION")
            val r = wm.defaultDisplay.refreshRate
            if (r > 1f) refreshRate = r
        } catch (t: Throwable) { /* keep 60 Hz default */ }
        GLES20.glViewport(0, 0, w, h)
        lScale = minOf(w / CW, h / CH)
        lOffX = (w - CW * lScale) / 2f
        lOffY = (h - CH * lScale) / 2f
        // ortho: logical (0..CW,0..CH) -> centered letterbox; y down
        Matrix.orthoM(proj, 0, -lOffX / lScale, (w - lOffX) / lScale,
            (h - lOffY) / lScale, -lOffY / lScale, -1f, 1f)
    }

    fun logicalX(sx: Float): Float = (sx - lOffX) / lScale
    fun logicalY(sy: Float): Float = (sy - lOffY) / lScale

    fun toLogical(sx: Float, sy: Float): Pair<Float, Float> =
        Pair(logicalX(sx), logicalY(sy))

    fun toLogicalDistance(pixels: Float): Float = pixels / lScale

    private fun thermalHeadroom(): Float {
        if (Build.VERSION.SDK_INT < 30) return Float.NaN
        return try { powerManager?.getThermalHeadroom(0) ?: Float.NaN }
        catch (t: Throwable) { Float.NaN }
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val threadCpuStart = if (debugMetrics) android.os.SystemClock.currentThreadTimeMillis() else 0L
        val frameNanos = now - lastT
        var dt = frameNanos / 1e9f
        lastT = now
        // Quantize dt to whole vsyncs. Presents are vsync-locked, so when every
        // frame makes its deadline the correct simulation step is exactly one
        // refresh period. Raw entry-to-entry timing jitters ±2-5 ms even when
        // nothing is dropped (swap backpressure shifts where in the vsync cycle
        // the thread wakes), and that jitter used to become visible cadence
        // noise in every moving object. Quantizing removes it; a real missed
        // vsync still steps 2x or 3x.
        val vsync = 1f / refreshRate
        val steps = (dt / vsync + 0.5f).toInt().coerceIn(1, 3)
        if (debugMetrics) {
            val dev = kotlin.math.abs(dt - steps * vsync)
            metricDtJitNanos += (dev * 1e9f).toLong()
        }
        dt = steps * vsync
        // Clamp long frames (GC pause, app switch) so physics never jumps.
        if (dt > 0.05f) dt = 0.05f
        if (dt <= 0f) dt = vsync

        val g = game
        FrameProbe.begin()
        val simStart = System.nanoTime()
        g?.update(dt)
        val simNanos = System.nanoTime() - simStart
        val frameEvent = FrameProbe.takeEvent()

        val preStart = System.nanoTime()
        GLES20.glClearColor(BG_R, BG_G, BG_B, 1f)
        // The opaque background sprite (Sprite4, alpha 255 everywhere, larger
        // than the canvas) rewrites every canvas pixel every frame, so a
        // full-screen clear is redundant fill work: on this bandwidth-starved
        // GPU one full extra fill of the framebuffer per frame. Once the
        // background is definitely streaming in (after the first frames),
        // clear only the letterbox bars, which are the only pixels the scene
        // never touches. EGL backbuffer contents are undefined after swap,
        // so the bars must still be rewritten every frame.
        frameCount++
        if (g == null || frameCount <= 90) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        } else {
            // clear only the letterbox strips around the canvas; the canvas
            // itself is rewritten edge-to-edge by the opaque background.
            // handles both width-fit (top/bottom bars) and height-fit
            // (left/right bars) layouts.
            val cLeft = lOffX
            val cRight = lOffX + CW * lScale
            val cBottom = viewH - lOffY - CH * lScale   // GL-space bottom of canvas
            val cTop = viewH - lOffY                    // GL-space top of canvas
            GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            if (cBottom > 0.5f) {
                GLES20.glScissor(0, 0, viewW, cBottom.toInt() + 1)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            if (viewH - cTop > 0.5f) {
                GLES20.glScissor(0, cTop.toInt() - 1, viewW, viewH - cTop.toInt() + 1)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            if (cLeft > 0.5f) {
                GLES20.glScissor(0, cBottom.toInt(), cLeft.toInt() + 1,
                    (cTop - cBottom).toInt() + 2)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            if (viewW - cRight > 0.5f) {
                GLES20.glScissor(cRight.toInt() - 1, cBottom.toInt(),
                    viewW - cRight.toInt() + 1, (cTop - cBottom).toInt() + 2)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        }
        if (g == null) return

        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        val probe = FrameProbe.gpuProbeMode
        if (probe == 2) {
            GLES20.glScissor(
                lOffX.toInt(), (viewH - lOffY - CH * lScale).toInt(),
                (CW * lScale * 0.5f).toInt(), (CH * lScale * 0.5f).toInt()
            )
        } else {
            GLES20.glScissor(
                lOffX.toInt(), (viewH - lOffY - CH * lScale).toInt(),
                (CW * lScale).toInt(), (CH * lScale).toInt()
            )
        }
        textures.pumpUploads(1)
        val preNanos = System.nanoTime() - preStart
        val drawStart = System.nanoTime()
        batch.begin(proj)
        if (probe == 3) GLES20.glDisable(GLES20.GL_BLEND)
        val objects = if (probe == 1) emptyList() else g.logic.objsDrawOrder()
        var index = 0
        for (layer in 0 until g.data.layerCount) {
            while (index < objects.size && objects[index].layer == layer) {
                val o = objects[index++]
                if (!o.destroyed && o.visible && o.isOnScreen(CW, CH)) drawObj(o)
            }
            val emitters = g.parts.emitters
            var ei = 0
            while (ei < emitters.size) {
                val e = emitters[ei++]
                if (e.layer == layer) drawEmitter(e)
            }
        }
        batch.end()
        val drawNanos = System.nanoTime() - drawStart
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        val cpuNanos = System.nanoTime() - now
        if (frameEvent != null) { eventTag = frameEvent; eventFramesLeft = 6 }
        if (debugMetrics && (frameNanos > 33_000_000L || eventFramesLeft > 0)) {
            val threadCpuMs = android.os.SystemClock.currentThreadTimeMillis() - threadCpuStart
            val tag = if (eventFramesLeft > 0) " event=$eventTag+${6 - eventFramesLeft}" else ""
            android.util.Log.i("AhogeSpike",
                "frameMs=${frameNanos / 1e6f} cpuMs=${cpuNanos / 1e6f} threadCpuMs=$threadCpuMs " +
                "simMs=${simNanos / 1e6f} physMs=${g.phys.lastStepNanos / 1e6f} " +
                "preMs=${preNanos / 1e6f} drawMs=${drawNanos / 1e6f} " +
                "drawCalls=${batch.drawCalls} debris=${g.world.allOf("p3").size} " +
                "contacts=${g.phys.contactCount()} fixtures=${g.phys.fixtureCount()} awake=${g.phys.awakeCount()}" +
                "$tag split=${FrameProbe.format()}")
        }
        if (eventFramesLeft > 0) eventFramesLeft--
        if (debugMetrics) {
            metricFrames++
            metricCpuNanos += cpuNanos
            if (cpuNanos > metricMaxCpuNanos) metricMaxCpuNanos = cpuNanos
            if (frameNanos > metricMaxFrameNanos) metricMaxFrameNanos = frameNanos
            if (frameNanos > 18_000_000L) metricJank18++
            if (frameNanos > 25_000_000L) metricJank25++
            if (frameNanos > 33_000_000L) metricJank33++
            metricSimNanos += simNanos
            metricPhysNanos += g.phys.lastStepNanos
            metricDrawNanos += drawNanos
            metricPreNanos += preNanos
            if (now - metricStart >= 2_000_000_000L) {
                val fps = metricFrames * 1e9 / (now - metricStart)
                val cpuMs = metricCpuNanos / 1e6 / metricFrames
                val simMs = metricSimNanos / 1e6 / metricFrames
                val physMs = metricPhysNanos / 1e6 / metricFrames
                val drawMs = metricDrawNanos / 1e6 / metricFrames
                val preMs = metricPreNanos / 1e6 / metricFrames
                val maxFrameMs = metricMaxFrameNanos / 1e6f
                val maxCpuMs = metricMaxCpuNanos / 1e6f
                val dtJitMs = metricDtJitNanos / 1e6 / metricFrames
                val thermal = thermalHeadroom()
                android.util.Log.i("AhogeRender",
                    "fps=$fps cpuMs=$cpuMs simMs=$simMs physMs=$physMs drawMs=$drawMs preMs=$preMs " +
                    "drawCalls=${batch.drawCalls} debris=${g.world.allOf("p3").size} thermal=$thermal " +
                    "maxFrameMs=$maxFrameMs maxCpuMs=$maxCpuMs dtJitMs=$dtJitMs j18=$metricJank18 j25=$metricJank25 j33=$metricJank33")
                metricStart = now; metricFrames = 0; metricCpuNanos = 0L
                metricSimNanos = 0L; metricPhysNanos = 0L; metricDrawNanos = 0L
                metricPreNanos = 0L; metricMaxFrameNanos = 0L; metricMaxCpuNanos = 0L
                metricDtJitNanos = 0L
                metricJank18 = 0; metricJank25 = 0; metricJank33 = 0
            }
        }
    }

    private fun drawEmitter(e: Emitter) {
        val img = e.type.image ?: return
        val tex = textures.get(img)
        var pi = 0
        while (pi < e.particles.size) {
            val q = e.particles[pi++]
            val s = q.size
            if (q.x + s < 0 || q.x - s > CW || q.y + s < 0 || q.y - s > CH) continue
            // premultiplied pipeline: rgb must scale with alpha or the fade
            // only drops the alpha channel while the particle keeps rendering
            // at full brightness until it pops (matches how sprites pass
            // color[i] * a at the other call sites)
            val qa = e.opacity(q).coerceIn(0f, 1f)
            batch.quadUV(tex.id, tex.u0, tex.v0, tex.u1, tex.v1,
                q.x - s / 2, q.y - s / 2, s, s,
                q.x, q.y, q.angle, false,
                qa, qa, qa, qa)
        }
    }

    private fun drawObj(o: Obj) {
        when (o.type.kind) {
            "sprite" -> {
                val f = o.frame() ?: return
                val tex = textures.get(f.file)
                val w = f.w * o.scaleX; val h = f.h * o.scaleY
                val a = o.color[3].coerceIn(0f, 1f)
                batch.quadUV(
                    tex.id, tex.u0, tex.v0, tex.u1, tex.v1,
                    o.x - o.ox * w, o.y - o.oy * h, w, h,
                    o.x, o.y, o.angle, o.mirrored,
                    o.color[0] * a, o.color[1] * a, o.color[2] * a, a,
                    a >= 1f && tex.opaque
                )
            }
            "spritefont" -> drawFont(o)
        }
    }

    private fun drawFont(o: Obj) {
        val img = o.type.image ?: return
        val tex = textures.get(img)
        val chars = o.fontCharset
        val cw = o.fontW; val ch = o.fontH
        val scale = o.fontScale
        val text = o.text.ifEmpty { return }
        val texCols = (o.type.iw / cw).toInt().coerceAtLeast(1)
        var totalW = text.length.toFloat() * (cw + o.fontSpacing) * scale
        if (text.isNotEmpty()) totalW -= o.fontSpacing * scale
        val boxW = o.fontBoxW; val boxH = o.fontBoxH
        val bx = o.x - o.ox * boxW
        val by = o.y - o.oy * boxH
        var cx = when (o.fontHAlign) {   // 0=left 1=center 2=right
            1 -> bx + (boxW - totalW) / 2f
            2 -> bx + boxW - totalW
            else -> bx
        }
        val cy = when (o.fontVAlign) {   // 0=top 1=center 2=bottom
            1 -> by + (boxH - ch * scale) / 2f
            2 -> by + boxH - ch * scale
            else -> by
        }
        var ci = 0
        while (ci < text.length) {
            val c = text[ci++]
            val idx = chars.indexOf(c)
            if (idx >= 0) {
                val gx = (idx % texCols) * cw
                val gy = (idx / texCols) * ch
                val du = tex.u1 - tex.u0
                val dv = tex.v1 - tex.v0
                batch.quadUV(tex.id,
                    tex.u0 + (gx / o.type.iw) * du,
                    tex.v0 + (gy / o.type.ih) * dv,
                    tex.u0 + ((gx + cw) / o.type.iw) * du,
                    tex.v0 + ((gy + ch) / o.type.ih) * dv,
                    cx, cy, cw * scale, ch * scale, cx, cy, 0f, false,
                    o.color[0] * o.color[3], o.color[1] * o.color[3],
                    o.color[2] * o.color[3], o.color[3])
            }
            cx += (cw + o.fontSpacing) * scale
        }
    }
}
