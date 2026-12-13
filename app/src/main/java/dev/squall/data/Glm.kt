package dev.squall.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/**
 * A lightning flash. [showMs] is when it reached us, when that's well after the flash (Meteosat's
 * maps come out about 15 minutes late); 0 for GOES, whose flashes arrive within seconds. Markers
 * stay up for the lightning window counted from [seenMs], so late data still shows.
 */
class Flash(val lat: Float, val lon: Float, val timeMs: Long) {
    @Volatile var showMs = 0L
    val seenMs get() = maxOf(timeMs, showMs)
}

/**
 * Reads the few variables we need out of a GLM L2 LCFA file (NetCDF-4 / HDF5).
 *
 * This is deliberately not a general HDF5 reader: it locates each variable through its
 * link (name followed by the object-header address), then walks that object header for
 * the dataspace, datatype, filter pipeline and chunk B-tree. GLM files are stable in
 * layout, which is what makes this small reader sufficient.
 */
object Glm {
    // Packing used by NOAA for flash time offsets (fixed in the GLM product definition).
    private const val TIME_SCALE = 0.00038148
    private const val TIME_OFFSET = -5.0

    /** GOES-East and GOES-West sub-satellite longitudes. */
    private val SUBPOINTS = doubleArrayOf(-75.2, -137.2)

    /** Whether either GLM sees this point: roughly 55° of arc around each satellite's sub-point. */
    fun covers(lat: Double, lon: Double): Boolean =
        SUBPOINTS.any { dev.squall.map.Earth.distanceKm(lat, lon, 0.0, it) < 55.0 * 111.2 }

    /** [startMs] is the file's start time, taken from its name (the "s…" field). */
    fun parse(bytes: ByteArray, startMs: Long): List<Flash> {
        val h = H5(bytes)
        val lat = h.readFloats("flash_lat")
        val lon = h.readFloats("flash_lon")
        val t = h.readUShorts("flash_time_offset_of_first_event")
        val q = runCatching { h.readUShorts("flash_quality_flag") }.getOrNull()
        val n = minOf(lat.size, lon.size, t.size)
        val out = ArrayList<Flash>(n)
        for (i in 0 until n) {
            if (q != null && i < q.size && q[i] != 0) continue
            val off = t[i] * TIME_SCALE + TIME_OFFSET
            out += Flash(lat[i], lon[i], startMs + (off * 1000).toLong())
        }
        return out
    }

    /** Start time from a name like OR_GLM-L2-LCFA_G19_s20263392219200_e…  */
    fun startTimeMs(key: String): Long? {
        val m = Regex("_s(\\d{4})(\\d{3})(\\d{2})(\\d{2})(\\d{2})(\\d)").find(key) ?: return null
        val (y, doy, hh, mm, ss, tenth) = m.destructured
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(java.util.Calendar.YEAR, y.toInt())
        cal.set(java.util.Calendar.DAY_OF_YEAR, doy.toInt())
        cal.set(java.util.Calendar.HOUR_OF_DAY, hh.toInt())
        cal.set(java.util.Calendar.MINUTE, mm.toInt())
        cal.set(java.util.Calendar.SECOND, ss.toInt())
        return cal.timeInMillis + tenth.toInt() * 100
    }

    private class H5(val b: ByteArray) {
        val bb: ByteBuffer = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

        fun u(o: Int, n: Int): Long {
            var v = 0L
            for (i in n - 1 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
            return v
        }

        fun isSig(a: Int, s: String) = a >= 0 && a + 4 <= b.size && (0..3).all { b[a + it] == s[it].code.toByte() }

        fun findObject(name: String): Int {
            val nb = name.toByteArray()
            var i = 1
            outer@ while (i < b.size - nb.size - 8) {
                for (k in nb.indices) if (b[i + k] != nb[k]) { i++; continue@outer }
                if ((b[i - 1].toInt() and 0xFF) == nb.size) {
                    val a = u(i + nb.size, 8)
                    if (a in 0 until b.size.toLong() && isSig(a.toInt(), "OHDR")) return a.toInt()
                }
                i++
            }
            error("$name not found")
        }

        class Msg(val type: Int, val off: Int, val size: Int)

        fun messages(a: Int): List<Msg> {
            require(isSig(a, "OHDR"))
            val flags = b[a + 5].toInt() and 0xFF
            var p = a + 6
            if (flags and 0x20 != 0) p += 16
            if (flags and 0x10 != 0) p += 4
            val sz = 1 shl (flags and 3)
            val chunk0 = u(p, sz).toInt(); p += sz
            val blocks = ArrayDeque<Pair<Int, Int>>()
            blocks += p to (p + chunk0)
            val out = ArrayList<Msg>()
            while (blocks.isNotEmpty()) {
                val (st, en) = blocks.removeFirst()
                var q = st
                while (q + 4 <= en - 4) {
                    val t = b[q].toInt() and 0xFF
                    val ms = u(q + 1, 2).toInt()
                    q += 4
                    if (flags and 4 != 0) q += 2
                    if (t == 0x10) {
                        val ca = u(q, 8).toInt(); val cl = u(q + 8, 8).toInt()
                        require(isSig(ca, "OCHK"))
                        blocks += (ca + 4) to (ca + cl - 4)
                    } else if (t != 0) out += Msg(t, q, ms)
                    q += ms
                }
            }
            return out
        }

        /** Returns raw little-endian element bytes and the element size. */
        fun readRaw(name: String): Pair<ByteArray, Int> {
            val msgs = messages(findObject(name))
            var dims = longArrayOf()
            var elSize = 0
            val filters = ArrayList<Int>()
            var layout: IntArray? = null // [class, a, b, chunkDim0]
            for (m in msgs) {
                val q = m.off
                when (m.type) {
                    1 -> {
                        val v = b[q].toInt(); val nd = b[q + 1].toInt()
                        val o = q + if (v == 2) 4 else 8
                        dims = LongArray(nd) { u(o + 8 * it, 8) }
                    }
                    3 -> elSize = u(q + 4, 4).toInt()
                    11 -> {
                        val v = b[q].toInt(); val n = b[q + 1].toInt()
                        var o = q + if (v == 1) 8 else 2
                        repeat(n) {
                            val fid = u(o, 2).toInt()
                            val nc: Int
                            if (v == 1 || fid >= 256) {
                                val nl = u(o + 2, 2).toInt(); nc = u(o + 6, 2).toInt(); o += 8
                                o += if (v == 1) (nl + 7) / 8 * 8 else nl
                            } else {
                                nc = u(o + 4, 2).toInt(); o += 6
                            }
                            o += 4 * nc
                            if (v == 1 && nc % 2 == 1) o += 4
                            filters += fid
                        }
                    }
                    8 -> {
                        val v = b[q].toInt(); val cls = b[q + 1].toInt()
                        require(v == 3) { "layout v$v" }
                        layout = when (cls) {
                            2 -> intArrayOf(2, u(q + 3, 8).toInt(), b[q + 2].toInt(), u(q + 11, 4).toInt())
                            1 -> intArrayOf(1, u(q + 2, 8).toInt(), u(q + 10, 8).toInt(), 0)
                            0 -> intArrayOf(0, q + 4, u(q + 2, 2).toInt(), 0)
                            else -> error("layout class $cls")
                        }
                    }
                }
            }
            var n = 1L
            for (d in dims) n *= d
            val total = (n * elSize).toInt()
            val lay = layout ?: error("no layout")
            val raw = when (lay[0]) {
                1 -> if (lay[1] < 0) ByteArray(total) else b.copyOfRange(lay[1], lay[1] + total)
                0 -> b.copyOfRange(lay[1], lay[1] + lay[2])
                else -> ByteArray(total).also { if (total > 0) btree(lay[1], lay[2], lay[3], elSize, filters, it) }
            }
            return raw to elSize
        }

        fun btree(a: Int, ndp1: Int, chunkDim0: Int, es: Int, filters: List<Int>, out: ByteArray) {
            require(isSig(a, "TREE"))
            val level = b[a + 5].toInt()
            val entries = u(a + 6, 2).toInt()
            var p = a + 24
            val keySize = 8 + 8 * ndp1
            repeat(entries) {
                val csz = u(p, 4).toInt()
                val off0 = u(p + 8, 8)
                p += keySize
                val child = u(p, 8).toInt(); p += 8
                if (level > 0) { btree(child, ndp1, chunkDim0, es, filters, out); return@repeat }
                var data = b.copyOfRange(child, child + csz)
                for (f in filters.reversed()) data = when (f) {
                    1 -> inflate(data, chunkDim0 * es)
                    2 -> unshuffle(data, es)
                    else -> data // fletcher32 etc: payload unchanged for our purposes
                }
                val start = (off0 * es).toInt()
                val cnt = minOf(chunkDim0 * es, out.size - start, data.size)
                if (cnt > 0) System.arraycopy(data, 0, out, start, cnt)
            }
        }

        fun inflate(d: ByteArray, expect: Int): ByteArray {
            val inf = Inflater()
            inf.setInput(d)
            val out = ByteArray(maxOf(expect, 64))
            var n = 0
            while (!inf.finished() && n < out.size) {
                val r = inf.inflate(out, n, out.size - n)
                if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break
                n += r
            }
            inf.end()
            return out.copyOf(n)
        }

        fun unshuffle(d: ByteArray, es: Int): ByteArray {
            if (es <= 1) return d
            val m = d.size / es
            val o = ByteArray(d.size)
            for (i in 0 until m) for (j in 0 until es) o[i * es + j] = d[j * m + i]
            return o
        }

        fun readFloats(name: String): FloatArray {
            val (raw, es) = readRaw(name)
            require(es == 4)
            val f = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(f.remaining()).also { f.get(it) }
        }

        fun readUShorts(name: String): IntArray {
            val (raw, es) = readRaw(name)
            require(es == 2)
            val s = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            return IntArray(s.remaining()) { s.get(it).toInt() and 0xFFFF }
        }
    }
}
