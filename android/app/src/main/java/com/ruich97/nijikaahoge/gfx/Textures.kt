package com.ruich97.nijikaahoge.gfx

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES20
import android.opengl.GLUtils
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

class TextureRegion(val id: Int, val u0: Float = 0f, val v0: Float = 0f,
                    val u1: Float = 1f, val v1: Float = 1f, val opaque: Boolean = false)

/** Loads PNGs from assets into GL textures. */
class Textures(
    private val assets: AssetManager,
    private val lowEndProfile: Boolean = false
) {
    private class Decoded(val bitmap: Bitmap, val key: String,
                          val srcW: Int, val srcH: Int, val sample: Int,
                          val decodeNanos: Long)

    private val cache = ConcurrentHashMap<String, Int>()
    private val contentCache = HashMap<String, Int>()
    private val regions = HashMap<String, TextureRegion>()
    private val decoded = ConcurrentHashMap<String, Decoded>()
    private val decodeTasks = ConcurrentHashMap<String, FutureTask<Decoded>>()
    private val atlas = JSONObject(assets.open("render_atlas.json").bufferedReader().use { it.readText() })
    private val atlasRegions = atlas.getJSONObject("regions")
    private val largeRegions = atlas.optJSONObject("largeRegions")
    // fully-opaque source images (scanned offline into render_atlas.json):
    // these can be drawn without blending for mathematically identical output
    private val opaquePaths = HashSet<String>().apply {
        atlas.optJSONArray("opaqueRegions")?.let { arr ->
            for (i in 0 until arr.length()) add(arr.getString(i))
        }
    }

    fun get(path: String): TextureRegion {
        regions[path]?.let { return it }
        val r = if (atlasRegions.has(path)) {
            val rect = atlasRegions.getJSONArray(path)
            val side = atlas.getDouble("size").toFloat()
            val x = rect.getDouble(0).toFloat(); val y = rect.getDouble(1).toFloat()
            TextureRegion(load(atlas.getString("file")), x / side, y / side,
                (x + rect.getDouble(2).toFloat()) / side, (y + rect.getDouble(3).toFloat()) / side)
        } else if (largeRegions?.has(path) == true) {
            val rect = largeRegions.getJSONArray(path)
            val side = atlas.getDouble("largeSize").toFloat()
            val x = rect.getDouble(0).toFloat(); val y = rect.getDouble(1).toFloat()
            TextureRegion(load(atlas.getString("largeFile")), x / side, y / side,
                (x + rect.getDouble(2).toFloat()) / side, (y + rect.getDouble(3).toFloat()) / side)
        } else TextureRegion(load(path))
        val rf = if (opaquePaths.contains(path))
            TextureRegion(r.id, r.u0, r.v0, r.u1, r.v1, true) else r
        regions[path] = rf
        return rf
    }

    /**
     * Decode every texture that can be reached during normal play on a low
     * priority worker. PNG decode was the largest repeatable interaction spike
     * on the watch (30-55 ms for some character frames), while the GL upload
     * itself is short enough to amortise one texture per frame.
     */
    fun prewarmAll() {
        prewarmExecutor.execute {
            val paths = ArrayList<String>()
            paths.add(atlas.getString("file"))
            if (largeRegions != null) paths.add(atlas.getString("largeFile"))
            assets.list("frames")?.forEach { name ->
                val path = "frames/$name"
                // Atlas members still exist as source PNGs in assets, but the
                // renderer samples them from atlas textures instead.
                if (!atlasRegions.has(path) && largeRegions?.has(path) != true) paths.add(path)
            }
            for (path in paths) enqueueDecode(path)
        }
    }

    /** GL-thread only: upload at most [max] already-decoded textures. */
    fun pumpUploads(max: Int) {
        var count = 0
        val it = decoded.keys.iterator()
        while (count < max && it.hasNext()) {
            val path = it.next()
            val d = decoded.remove(path) ?: continue
            uploadDecoded(path, d)
            count++
        }
    }

    private fun enqueueDecode(path: String) {
        if (cache.containsKey(path) || decoded.containsKey(path) || decodeTasks.containsKey(path)) return
        val task = FutureTask(Callable { decodeBitmap(path) })
        if (decodeTasks.putIfAbsent(path, task) != null) return
        prewarmExecutor.execute {
            task.run()
            try {
                decoded[path] = task.get()
            } catch (t: Throwable) {
                android.util.Log.w("AhogeTexture", "prewarm failed: $path", t)
            } finally {
                decodeTasks.remove(path, task)
            }
        }
    }

    private fun decodeBitmap(path: String): Decoded {
        val loadStart = System.nanoTime()
        val bytes = assets.open(path).use { it.readBytes() }
        // Eleven pairs of source PNGs are byte-identical duplicates under
        // different frame names. Hash before decoding so those names share one
        // GL texture instead of paying for duplicate megabytes of RGBA memory.
        val key = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val opts = BitmapFactory.Options()
        if (lowEndProfile && path != atlas.getString("file") &&
            maxOf(bounds.outWidth, bounds.outHeight) >= 256) {
            // On a watch the whole 1280x1024 logical canvas is only about
            // 372 physical pixels wide, so even half-resolution textures are
            // still oversampled. This cuts the large sprite set from roughly
            // 20 MB RGBA to 6.5 MB without changing logical sprite sizes.
            opts.inSampleSize = 2
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: throw RuntimeException("missing asset: $path")
        return Decoded(bmp, key, bounds.outWidth, bounds.outHeight,
            opts.inSampleSize, System.nanoTime() - loadStart)
    }

    private fun load(path: String): Int {
        cache[path]?.let { return it }
        val loadStart = System.nanoTime()
        val d = decoded.remove(path) ?: run {
            val task = decodeTasks[path]
            if (task != null) {
                try {
                    task.get()
                } catch (t: Throwable) {
                    decodeBitmap(path)
                }
            } else decodeBitmap(path)
        }
        return uploadDecoded(path, d, loadStart)
    }

    private fun uploadDecoded(path: String, d: Decoded, loadStart: Long = 0L): Int {
        cache[path]?.let {
            if (!d.bitmap.isRecycled) d.bitmap.recycle()
            return it
        }
        contentCache[d.key]?.let {
            cache[path] = it
            if (!d.bitmap.isRecycled) d.bitmap.recycle()
            return it
        }
        val uploadStart = System.nanoTime()
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val t = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, d.bitmap, 0)
        d.bitmap.recycle()
        cache[path] = t
        contentCache[d.key] = t
        val uploadMs = (System.nanoTime() - uploadStart) / 1e6f
        val totalMs = if (loadStart == 0L) uploadMs else (System.nanoTime() - loadStart) / 1e6f
        if (totalMs > 2f) {
            android.util.Log.i("AhogeTexture",
                "load $path ${d.srcW}x${d.srcH} sample=${d.sample} " +
                "decodeMs=${d.decodeNanos / 1e6f} uploadMs=$uploadMs totalMs=$totalMs")
        }
        return t
    }

    private companion object {
        val prewarmExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "AhogeTexturePrewarm").apply {
                priority = Thread.MIN_PRIORITY
                isDaemon = true
            }
        }
    }
}
