package dev.squall.map

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.squall.data.Net
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Loads OpenFreeMap vector tiles (OpenMapTiles schema) for the visible area and keeps the
 * decoded buckets in memory. Tiles are immutable per planet build and cached on disk.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TileManager(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("squall", Context.MODE_PRIVATE)
    private val http = Net.http.newBuilder().cache(Cache(File(ctx.cacheDir, "tiles"), 250L shl 20)).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(6))
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var template: String? = prefs.getString("tileUrl", null)
    private var templateChecked = false

    private val ready = object : LinkedHashMap<TileId, TileData>(128, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<TileId, TileData>) = size > 220
    }
    private val inflight = ConcurrentHashMap.newKeySet<TileId>()
    private val failedAt = ConcurrentHashMap<TileId, Long>()

    /** Bumped (on the main thread) whenever a tile arrives. */
    var onChange: (() -> Unit)? = null
    @Volatile var version = 0
        private set

    fun get(id: TileId): TileData? = synchronized(ready) { ready[id] }

    /** Requests every tile in [ids] that is not loaded yet, nearest-to-centre first. */
    fun want(ids: List<TileId>) {
        val now = System.currentTimeMillis()
        for (id in ids) {
            if (get(id) != null || id in inflight) continue
            if ((failedAt[id] ?: 0L) > now - 20_000) continue
            if (inflight.size >= 24) break
            inflight += id
            scope.launch {
                try {
                    val t = TileBuilder.build(id, fetch(id))
                    synchronized(ready) { ready[id] = t }
                    failedAt.remove(id)
                    main.post { version++; onChange?.invoke() }
                } catch (e: Exception) {
                    failedAt[id] = System.currentTimeMillis()
                    Log.w("Squall", "tile $id: ${e.message}")
                } finally {
                    inflight -= id
                }
            }
        }
    }

    private fun fetch(id: TileId): ByteArray {
        var url = template ?: refreshTemplate()
        if (!templateChecked) runCatching { url = refreshTemplate() }
        var resp = http.newCall(Request.Builder().url(fill(url, id)).build()).execute()
        if (resp.code == 404 || resp.code == 410) {
            // The planet build rolled over; pick up the new URL.
            resp.close()
            url = refreshTemplate()
            resp = http.newCall(Request.Builder().url(fill(url, id)).build()).execute()
        }
        resp.use {
            if (it.code == 204) return ByteArray(0)
            if (!it.isSuccessful) error("HTTP ${it.code}")
            return it.body!!.bytes()
        }
    }

    @Synchronized
    private fun refreshTemplate(): String {
        if (templateChecked) template?.let { return it }
        val json = http.newCall(Request.Builder().url(TILEJSON).header("Cache-Control", "no-cache").build()).execute().use {
            if (!it.isSuccessful) error("TileJSON HTTP ${it.code}")
            it.body!!.string()
        }
        val t = JSONObject(json).getJSONArray("tiles").getString(0)
        template = t; templateChecked = true
        prefs.edit().putString("tileUrl", t).apply()
        return t
    }

    private fun fill(t: String, id: TileId) =
        t.replace("{z}", id.z.toString()).replace("{x}", id.x.toString()).replace("{y}", id.y.toString())

    /** One visible tile and, when it is not loaded yet, the loaded ancestor drawn in its place. */
    class Slot(val id: TileId, val data: TileData)

    /** Loaded data covering the view: each visible tile, or its nearest loaded ancestor clipped to it. */
    fun cover(c: Cam): List<Slot> {
        val ids = visible(c)
        want(ids)
        val out = ArrayList<Slot>(ids.size)
        for (id in ids) {
            var a = id
            var t = get(a)
            while (t == null && a.z > 0 && id.z - a.z < 6) { a = a.parent(); t = get(a) }
            if (t != null) out += Slot(id, t)
        }
        return out
    }

    /** Labels from loaded tiles in view, best first. */
    fun labels(c: Cam): List<TileLabel> {
        val out = ArrayList<TileLabel>()
        for (s in cover(c)) {
            val clip = s.data.id != s.id
            for (l in s.data.labels) {
                if (l.minZoom > c.zoom) continue
                if (clip && (l.wx < s.id.wx || l.wy < s.id.wy || l.wx >= s.id.wx + s.id.size || l.wy >= s.id.wy + s.id.size)) continue
                out += l
            }
        }
        out.sortBy { it.priority }
        return out
    }

    companion object {
        const val TILEJSON = "https://tiles.openfreemap.org/planet"
        const val MAX_Z = 14

        fun zoomFor(c: Cam) = floor(c.zoom + 0.6).toInt().coerceIn(0, MAX_Z)

        /** Tiles covering the viewport at the zoom matching the camera, centre first. */
        fun visible(c: Cam): List<TileId> {
            val z = zoomFor(c)
            val n = 1 shl z
            val x0 = floor(c.toWorldX(0f) * n).toInt().coerceIn(0, n - 1)
            val x1 = floor(c.toWorldX(c.width.toFloat()) * n).toInt().coerceIn(0, n - 1)
            val y0 = floor(c.toWorldY(0f) * n).toInt().coerceIn(0, n - 1)
            val y1 = floor(c.toWorldY(c.height.toFloat()) * n).toInt().coerceIn(0, n - 1)
            val out = ArrayList<TileId>()
            for (y in y0..y1) for (x in x0..x1) out += TileId(z, x, y)
            val mx = c.cx * n; val my = c.cy * n
            out.sortBy { (it.x + 0.5 - mx) * (it.x + 0.5 - mx) + (it.y + 0.5 - my) * (it.y + 0.5 - my) }
            return out.subList(0, min(out.size, max(1, 64)))
        }
    }
}
