package dev.squall.map

import kotlin.math.max

/**
 * Mapbox Vector Tile decoding (protobuf) and conversion into draw buckets.
 * Coordinates are kept tile-local in [0, 1] so they stay precise at street-level zoom.
 */
object Mvt {
    class Feature(val type: Int, val tags: Map<String, Any>, val geom: IntArray)
    class Layer(val name: String, val extent: Int, val features: List<Feature>)

    private class Reader(val b: ByteArray, var p: Int, val end: Int) {
        fun more() = p < end
        fun varint(): Long {
            var r = 0L; var s = 0
            while (true) {
                val c = b[p++].toInt() and 0xFF
                r = r or ((c and 0x7F).toLong() shl s); s += 7
                if (c < 0x80) return r
            }
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> p += 8
                2 -> { val n = varint().toInt(); p += n }
                5 -> p += 4
                else -> error("wire $wire")
            }
        }
        fun sub(): Reader { val n = varint().toInt(); val r = Reader(b, p, p + n); p += n; return r }
        fun string(): String { val n = varint().toInt(); val s = String(b, p, n, Charsets.UTF_8); p += n; return s }
    }

    fun decode(bytes: ByteArray, wanted: Set<String>): List<Layer> {
        val out = ArrayList<Layer>()
        val r = Reader(bytes, 0, bytes.size)
        while (r.more()) {
            val key = r.varint().toInt()
            if (key shr 3 == 3 && key and 7 == 2) parseLayer(r.sub(), wanted)?.let(out::add) else r.skip(key and 7)
        }
        return out
    }

    private fun parseLayer(r: Reader, wanted: Set<String>): Layer? {
        var name = ""; var extent = 4096
        val keys = ArrayList<String>(); val values = ArrayList<Any>()
        val rawFeatures = ArrayList<Reader>()
        while (r.more()) {
            val key = r.varint().toInt()
            when (key shr 3) {
                1 -> { name = r.string(); if (name !in wanted) return null }
                2 -> rawFeatures += r.sub()
                3 -> keys += r.string()
                4 -> values += parseValue(r.sub())
                5 -> extent = r.varint().toInt()
                else -> r.skip(key and 7)
            }
        }
        val feats = rawFeatures.map { f ->
            var type = 0; var tags = IntArray(0); var geom = IntArray(0)
            while (f.more()) {
                val key = f.varint().toInt()
                when (key shr 3) {
                    2 -> tags = packed(f.sub())
                    3 -> type = f.varint().toInt()
                    4 -> geom = packed(f.sub())
                    else -> f.skip(key and 7)
                }
            }
            val m = HashMap<String, Any>(tags.size)
            var i = 0
            while (i + 1 < tags.size) { m[keys[tags[i]]] = values[tags[i + 1]]; i += 2 }
            Feature(type, m, geom)
        }
        return Layer(name, extent, feats)
    }

    private fun packed(r: Reader): IntArray {
        val tmp = ArrayList<Int>()
        while (r.more()) tmp += r.varint().toInt()
        return tmp.toIntArray()
    }

    private fun parseValue(r: Reader): Any {
        var v: Any = ""
        while (r.more()) {
            val key = r.varint().toInt()
            v = when (key shr 3) {
                1 -> r.string()
                2 -> { val x = Float.fromBits(java.nio.ByteBuffer.wrap(r.b, r.p, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int); r.p += 4; x }
                3 -> { val x = Double.fromBits(java.nio.ByteBuffer.wrap(r.b, r.p, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).long); r.p += 8; x }
                4, 5 -> r.varint()
                6 -> { val z = r.varint(); (z ushr 1) xor -(z and 1) }
                7 -> r.varint() != 0L
                else -> { r.skip(key and 7); v }
            }
        }
        return v
    }

    /** Decodes geometry commands into parts (rings or lines) of [x0, y0, x1, y1, …] tile units. */
    fun parts(geom: IntArray): List<IntArray> {
        val out = ArrayList<IntArray>()
        var cur = ArrayList<Int>()
        var x = 0; var y = 0; var i = 0
        fun zz(v: Int) = (v ushr 1) xor -(v and 1)
        while (i < geom.size) {
            val cmd = geom[i] and 7; val count = geom[i] ushr 3; i++
            when (cmd) {
                1 -> repeat(count) {
                    if (cur.size >= 2) out += cur.toIntArray()
                    cur = ArrayList()
                    x += zz(geom[i++]); y += zz(geom[i++]); cur += x; cur += y
                }
                2 -> repeat(count) { x += zz(geom[i++]); y += zz(geom[i++]); cur += x; cur += y }
                7 -> if (cur.size >= 2) { cur += cur[0]; cur += cur[1] }
            }
        }
        if (cur.size >= 2) out += cur.toIntArray()
        return out
    }
}

enum class FillKind { WATER, WOOD, PARK, URBAN, AIRPORT, BUILDING }
enum class LineKind { STREAM, RIVER, RAIL, TAXIWAY, RUNWAY, RAMP, PATH, MINOR, TERTIARY, SECONDARY, PRIMARY, TRUNK, MOTORWAY }

enum class LabelKind { CITY, TOWN, VILLAGE, HAMLET, SUBURB, AIRPORT, SHIELD }

class TileLabel(
    val kind: LabelKind, val text: String, val sub: String?, val wx: Double, val wy: Double,
    val priority: Int, val minZoom: Float, val network: String = "",
)

data class TileId(val z: Int, val x: Int, val y: Int) {
    val size get() = 1.0 / (1 shl z)
    val wx get() = x * size
    val wy get() = y * size
    fun parent() = TileId(z - 1, x shr 1, y shr 1)
}

/** A decoded tile: GL buffers in tile-local [0,1] coords, per style bucket, plus labels. */
class TileData(
    val id: TileId,
    val fills: Map<FillKind, FloatArray>, // triangle fans as GL_TRIANGLES, for stencil filling
    val lines: Map<LineKind, FloatArray>, // GL_LINES pairs
    val labels: List<TileLabel>,
)

object TileBuilder {
    val layers = setOf("water", "waterway", "landcover", "landuse", "park", "building", "aeroway",
        "transportation", "transportation_name", "place", "aerodrome_label")

    fun build(id: TileId, bytes: ByteArray): TileData {
        val fills = HashMap<FillKind, FloatList>()
        val lines = HashMap<LineKind, FloatList>()
        val labels = ArrayList<TileLabel>()
        for (layer in Mvt.decode(bytes, layers)) {
            val ext = layer.extent.toFloat()
            for (f in layer.features) {
                val cls = f.tags["class"] as? String ?: ""
                when (layer.name) {
                    "water" -> if (f.type == 3 && cls != "swimming_pool") fan(f, ext, fills.getOrPut(FillKind.WATER) { FloatList() })
                    "landcover" -> if (f.type == 3 && (cls == "wood" || cls == "forest")) fan(f, ext, fills.getOrPut(FillKind.WOOD) { FloatList() })
                    "park" -> if (f.type == 3) fan(f, ext, fills.getOrPut(FillKind.PARK) { FloatList() })
                    "landuse" -> if (f.type == 3 && cls in URBAN) fan(f, ext, fills.getOrPut(FillKind.URBAN) { FloatList() })
                    "building" -> if (f.type == 3) fan(f, ext, fills.getOrPut(FillKind.BUILDING) { FloatList() })
                    "aeroway" -> when {
                        f.type == 3 && (cls == "aerodrome" || cls == "apron") -> fan(f, ext, fills.getOrPut(FillKind.AIRPORT) { FloatList() })
                        f.type == 3 && cls == "runway" -> fan(f, ext, fills.getOrPut(FillKind.AIRPORT) { FloatList() })
                        f.type == 2 && cls == "runway" -> seg(f, ext, lines.getOrPut(LineKind.RUNWAY) { FloatList() })
                        f.type == 2 && cls == "taxiway" -> seg(f, ext, lines.getOrPut(LineKind.TAXIWAY) { FloatList() })
                    }
                    "waterway" -> if (f.type == 2 && f.tags["brunnel"] != "tunnel") {
                        val k = if (cls == "river") LineKind.RIVER else LineKind.STREAM
                        seg(f, ext, lines.getOrPut(k) { FloatList() })
                    }
                    "transportation" -> if (f.type == 2 && !cls.endsWith("_construction")) {
                        val ramp = (f.tags["ramp"] as? Number)?.toInt() == 1
                        val k = when {
                            ramp && cls in RAMP_CLASSES -> LineKind.RAMP
                            else -> when (cls) {
                            "motorway" -> LineKind.MOTORWAY
                            "trunk" -> LineKind.TRUNK
                            "primary" -> LineKind.PRIMARY
                            "secondary" -> LineKind.SECONDARY
                            "tertiary" -> LineKind.TERTIARY
                            "minor", "service" -> LineKind.MINOR
                            "path", "track" -> LineKind.PATH
                            "rail" -> if (f.tags["brunnel"] == "tunnel") null else LineKind.RAIL
                            else -> null
                            }
                        }
                        if (k != null) seg(f, ext, lines.getOrPut(k) { FloatList() })
                    }
                    "transportation_name" -> shield(id, f, ext)?.let(labels::add)
                    "place" -> place(id, f, ext, cls)?.let(labels::add)
                    "aerodrome_label" -> airport(id, f, ext, cls)?.let(labels::add)
                }
            }
        }
        return TileData(id, fills.mapValues { it.value.toArray() }, lines.mapValues { it.value.toArray() }, labels)
    }

    /** Exit and entrance ramps (OSM *_link roads) are drawn apart from their highway, subdued. */
    private val RAMP_CLASSES = setOf("motorway", "trunk", "primary", "secondary", "tertiary")

    private val URBAN = setOf("residential", "commercial", "industrial", "retail", "railway", "hospital", "university", "college", "school", "stadium")

    private fun fan(f: Mvt.Feature, ext: Float, out: FloatList) {
        for (ring in Mvt.parts(f.geom)) {
            val n = ring.size / 2
            if (n < 3) continue
            val x0 = ring[0] / ext; val y0 = ring[1] / ext
            for (i in 1 until n - 1) {
                out.add(x0); out.add(y0)
                out.add(ring[2 * i] / ext); out.add(ring[2 * i + 1] / ext)
                out.add(ring[2 * i + 2] / ext); out.add(ring[2 * i + 3] / ext)
            }
        }
    }

    private fun seg(f: Mvt.Feature, ext: Float, out: FloatList) {
        for (line in Mvt.parts(f.geom)) {
            for (i in 0 until line.size / 2 - 1) {
                out.add(line[2 * i] / ext); out.add(line[2 * i + 1] / ext)
                out.add(line[2 * i + 2] / ext); out.add(line[2 * i + 3] / ext)
            }
        }
    }

    private fun point(id: TileId, f: Mvt.Feature, ext: Float, mid: Boolean = false): Pair<Double, Double>? {
        val parts = Mvt.parts(f.geom)
        val p = parts.firstOrNull() ?: return null
        val k = if (mid) (p.size / 4) * 2 else 0
        val lx = p[k] / ext; val ly = p[k + 1] / ext
        if (lx < 0 || ly < 0 || lx >= 1 || ly >= 1) return null // label belongs to the neighbouring tile
        return (id.wx + lx * id.size) to (id.wy + ly * id.size)
    }

    private fun name(f: Mvt.Feature) = (f.tags["name:latin"] ?: f.tags["name_en"] ?: f.tags["name"]) as? String

    private fun num(v: Any?) = when (v) { is Long -> v.toInt(); is Double -> v.toInt(); is Float -> v.toInt(); else -> 99 }

    private fun place(id: TileId, f: Mvt.Feature, ext: Float, cls: String): TileLabel? {
        val n = name(f) ?: return null
        val (kind, base, minZ) = when (cls) {
            "city" -> Triple(LabelKind.CITY, 0, 3.5f)
            "town" -> Triple(LabelKind.TOWN, 200, 6.5f)
            "village" -> Triple(LabelKind.VILLAGE, 400, 9.0f)
            "hamlet" -> Triple(LabelKind.HAMLET, 600, 11.0f)
            "suburb", "quarter" -> Triple(LabelKind.SUBURB, 500, 11.0f)
            "neighbourhood" -> Triple(LabelKind.SUBURB, 700, 12.5f)
            else -> return null
        }
        val (x, y) = point(id, f, ext) ?: return null
        val rank = num(f.tags["rank"])
        return TileLabel(kind, n, null, x, y, base + rank, if (cls == "city" && rank > 8) 5.5f else minZ)
    }

    private fun airport(id: TileId, f: Mvt.Feature, ext: Float, cls: String): TileLabel? {
        val code = (f.tags["icao"] ?: f.tags["iata"]) as? String
        val n = name(f)
        val text = code ?: n ?: return null
        val (x, y) = point(id, f, ext) ?: return null
        val major = cls == "international" || cls == "public" || cls == "regional"
        val minZ = when { major -> 7.5f; f.tags["icao"] != null -> 8.5f; code != null -> 9.5f; else -> 11f }
        return TileLabel(LabelKind.AIRPORT, text, if (code != null) n else null, x, y, if (major) 150 else if (code != null) 450 else 650, minZ)
    }

    private fun shield(id: TileId, f: Mvt.Feature, ext: Float): TileLabel? {
        val ref = (f.tags["ref"] as? String)?.takeIf { it.isNotBlank() && it.length <= 6 } ?: return null
        val cls = f.tags["class"] as? String ?: return null
        val minZ = when (cls) { "motorway" -> 6.5f; "trunk" -> 8f; "primary" -> 9f; "secondary" -> 11f; else -> return null }
        val (x, y) = point(id, f, ext, mid = true) ?: return null
        val net = f.tags["network"] as? String ?: ""
        val pri = when (cls) { "motorway" -> 300; "trunk" -> 350; "primary" -> 380; else -> 420 }
        return TileLabel(LabelKind.SHIELD, ref, null, x, y, pri, minZ, net)
    }
}

/** Growable float array without boxing. */
class FloatList {
    private var a = FloatArray(256); var size = 0; private set
    fun add(v: Float) { if (size == a.size) a = a.copyOf(max(256, a.size * 2)); a[size++] = v }
    fun toArray(): FloatArray = a.copyOf(size)
}
