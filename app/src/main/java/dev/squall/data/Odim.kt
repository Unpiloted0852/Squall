package dev.squall.data

import dev.squall.map.Site
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Where a site's data comes from. All but NEXRAD and TDWR publish ODIM_H5 polar scans. */
enum class Network(val credit: String) {
    NEXRAD("NOAA"), TDWR("NOAA"),
    DWD("Deutscher Wetterdienst"), FMI("Finnish Meteorological Institute"), DMI("Danish Meteorological Institute"),
    SMHI("SMHI"), CHMI("Czech Hydrometeorological Institute"), OPERA("EUMETNET OPERA"),
    ECCC("Environment and Climate Change Canada"),
}

/** Countries whose radars come through EUMETNET OPERA's open data cache. */
private val OPERA_COUNTRIES = setOf("BE", "CH", "EE", "ES", "FR", "HR", "HU", "IE", "IS", "LT", "MT", "NL", "NO", "PL", "RO", "SK")

val Site.network: Network
    get() = if (icao.length == 5) when (icao.take(2)) {
        "DE" -> Network.DWD
        "FI" -> Network.FMI
        "DK" -> Network.DMI
        "SE" -> Network.SMHI
        "CZ" -> Network.CHMI
        in OPERA_COUNTRIES -> Network.OPERA
        "CA" -> Network.ECCC
        else -> Network.NEXRAD
    } else if (tdwr) Network.TDWR else Network.NEXRAD

val Site.international get() = network.ordinal >= Network.DWD.ordinal

/** Decodes one ODIM_H5 sweep into a [RadarFrame]. */
object Odim {
    private const val MS_TO_KT = 1.943844f

    /** Display range used to quantise each product into 8-bit levels (2..255). */
    internal fun range(kind: ProductKind): Pair<Float, Float> = when (kind) {
        ProductKind.REF -> -32f to 94.5f
        ProductKind.VEL -> -140f to 140f
        ProductKind.CC -> 0.2f to 1.05f
        ProductKind.ZDR -> -8f to 8f
        ProductKind.KDP -> -2f to 10f
        else -> 0f to 255f
    }

    /** ODIM quantities for each product, best first. */
    fun quantities(kind: ProductKind): List<String> = when (kind) {
        ProductKind.REF -> listOf("DBZH", "TH")
        ProductKind.VEL -> listOf("VRADDH", "VRADH", "VRAD")
        ProductKind.CC -> listOf("RHOHV", "URHOHV")
        ProductKind.ZDR -> listOf("ZDR")
        ProductKind.KDP -> listOf("KDP")
        else -> emptyList()
    }

    class Sweep(val path: String, val elevation: Double, val rangeKm: Double, val data: Map<String, String>)

    /** The sweeps in a file with their elevation and the quantities each carries. */
    fun sweeps(h: Hdf5): List<Sweep> {
        val out = ArrayList<Sweep>()
        for (ds in h.list("/").filter { it.startsWith("dataset") }) {
            val w = h.attrs("$ds/where")
            val el = (w["elangle"] as? Double) ?: continue
            val nb = (w["nbins"] as? Double) ?: 0.0
            val rs = (w["rscale"] as? Double) ?: 0.0
            val data = LinkedHashMap<String, String>()
            for (d in h.list(ds).filter { it.startsWith("data") }) {
                val q = h.attrs("$ds/$d/what")["quantity"] as? String ?: continue
                data[q.uppercase()] = "$ds/$d"
            }
            out += Sweep(ds, el, nb * rs / 1000.0, data)
        }
        return out
    }

    private val dateFmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    fun decode(h: Hdf5, sweep: String, data: String, key: String, product: Product, fallbackTimeMs: Long): RadarFrame {
        val where = h.attrs("where")
        val sw = h.attrs("$sweep/where")
        val dw = h.attrs("$data/what").ifEmpty { h.attrs("$sweep/what") }
        val sWhat = h.attrs("$sweep/what")
        val raw = h.dataset("$data/data")
        val nRays = raw.dims[0].toInt()
        val nBins = raw.dims[1].toInt()
        val gain = (dw["gain"] as? Double ?: 1.0).toFloat()
        val offset = (dw["offset"] as? Double ?: 0.0).toFloat()
        val nodata = (dw["nodata"] as? Double)?.toInt()
        val undetect = (dw["undetect"] as? Double)?.toInt()
        val vel = product.kind == ProductKind.VEL
        val (lo, hi) = range(product.kind)
        val inc = (hi - lo) / 253f

        val levels = ByteArray(nRays * nBins)
        for (i in 0 until nRays * nBins) {
            val r = raw.int(i)
            if (r == nodata || r == undetect) continue
            var v = gain * r + offset
            if (vel) v *= MS_TO_KT
            if (product.kind == ProductKind.REF && v < -31.9f) continue
            levels[i] = (2 + Math.round((v.coerceIn(lo, hi) - lo) / inc)).coerceIn(2, 255).toByte()
        }

        // ODIM rows run clockwise from north, each 360/nrays wide.
        val az = ShortArray(3600)
        for (a in 0 until 3600) az[a] = ((a * nRays) / 3600).coerceAtMost(nRays - 1).toShort()

        val values = FloatArray(256) { Float.NaN }
        for (c in 2..255) values[c] = lo + (c - 2) * inc
        val folded = BooleanArray(256)
        val palette = IntArray(256) { c -> if (values[c].isNaN()) 0 else Products.color(product.kind, values[c]) }

        val stamp = (sWhat["startdate"] as? String ?: h.attrs("what")["date"] as? String).orEmpty() +
            (sWhat["starttime"] as? String ?: h.attrs("what")["time"] as? String).orEmpty()
        val time = runCatching { synchronized(dateFmt) { dateFmt.parse(stamp)!!.time } }.getOrDefault(fallbackTimeMs)

        return RadarFrame(
            key, product, time,
            where["lat"] as Double, where["lon"] as Double, ((where["height"] as? Double ?: 0.0) * 3.28084).toInt(),
            (sw["elangle"] as? Double ?: 0.0).toFloat(), 0, nRays, nBins,
            ((sw["rscale"] as? Double ?: 250.0) / 1000.0).toFloat(), (sw["rstart"] as? Double ?: 0.0).toFloat(),
            levels, az, values, folded, palette,
        )
    }

    fun supports(p: Product) = quantities(p.kind).isNotEmpty()
}

/**
 * Per-radar scans from European weather services, all openly published without keys:
 * Germany's DWD (one small file per sweep and moment), Czechia's CHMI (one file per moment
 * with every sweep), and full volumes from Finland's FMI and Sweden's SMHI (read in pieces
 * with range requests) and Denmark's DMI.
 */
object OdimFeed {
    const val TILTS = 6

    private val cache = object : LinkedHashMap<String, RadarFrame>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, RadarFrame>) = size > 36
    }
    private val volumes = object : LinkedHashMap<String, Hdf5>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Hdf5>) = size > 12
    }

    /** Products each network publishes. */
    fun supports(s: Site, p: Product): Boolean = when (s.network) {
        Network.DWD, Network.FMI -> p.kind in setOf(ProductKind.REF, ProductKind.VEL, ProductKind.CC, ProductKind.ZDR, ProductKind.KDP)
        Network.DMI, Network.CHMI -> p.kind in setOf(ProductKind.REF, ProductKind.VEL, ProductKind.CC, ProductKind.ZDR)
        Network.SMHI -> p.kind == ProductKind.REF || p.kind == ProductKind.VEL
        // OPERA carries reflectivity and velocity; the Dutch volumes also include dual-pol.
        Network.OPERA -> p.kind == ProductKind.REF || p.kind == ProductKind.VEL ||
            (s.icao.startsWith("NL") && (p.kind == ProductKind.CC || p.kind == ProductKind.ZDR))
        // Canada: reflectivity only, from ECCC's mosaic.
        Network.ECCC -> p.kind == ProductKind.REF
        else -> true
    }

    fun cached(key: String): RadarFrame? = synchronized(cache) { cache[key] }

    /** Most recent [count] frames, newest last. */
    suspend fun latest(s: Site, p: Product, tilt: Int, count: Int): List<FrameRef> =
        list(s, p, tilt).sortedBy { it.timeMs }.takeLast(count)

    suspend fun since(s: Site, p: Product, tilt: Int, after: FrameRef?): List<FrameRef> =
        list(s, p, tilt).filter { after == null || it.timeMs > after.timeMs }.sortedBy { it.timeMs }

    private suspend fun list(s: Site, p: Product, tilt: Int): List<FrameRef> {
        if (!supports(s, p) || tilt !in 0 until TILTS) return emptyList()
        return when (s.network) {
            Network.DWD -> Dwd.list(s, p, tilt)
            Network.FMI -> volumeRefs(s, p, tilt, Fmi.list(s))
            Network.SMHI -> volumeRefs(s, p, tilt, Smhi.list(s))
            Network.DMI -> volumeRefs(s, p, tilt, Dmi.list(s, p))
            Network.CHMI -> volumeRefs(s, p, tilt, Chmi.list(s, p))
            Network.OPERA -> Opera.list(s, p, tilt)
            Network.ECCC -> if (tilt == 0) Eccc.times(30).map { FrameRef("eccc|${s.icao}|$it", it) } else emptyList()
            else -> emptyList()
        }
    }

    suspend fun load(ref: FrameRef, p: Product): RadarFrame {
        cached(ref.key)?.let { return it }
        val f = when {
            ref.key.startsWith("dwd|") -> Dwd.load(ref, p)
            ref.key.startsWith("opera|") -> Opera.load(ref, p)
            ref.key.startsWith("eccc|") -> loadEccc(ref, p)
            else -> Volume.load(ref, p)
        }
        synchronized(cache) { cache[ref.key] = f }
        return f
    }

    /** Set by the app so Canadian frames can find their site from the key. */
    @Volatile var siteLookup: (String) -> Site? = { null }
    /** Turns PNG bytes into ARGB pixels; Android supplies BitmapFactory. */
    @Volatile var decodePng: (ByteArray) -> IntArray? = { null }

    private suspend fun loadEccc(ref: FrameRef, p: Product): RadarFrame = withContext(Dispatchers.IO) {
        val s = siteLookup(ref.key.split('|')[1]) ?: error("Unknown radar")
        val px = decodePng(Net.bytes(Eccc.mapUrl(s, ref.timeMs))) ?: error("Couldn't read the radar image")
        withContext(Dispatchers.Default) { Eccc.frame(ref.key, s, ref.timeMs, px, p) }
    }

    /** How often new scans are worth looking for. */
    fun pollMs(s: Site, tilt: Int) = when {
        s.network == Network.DWD && tilt > 0 -> 120_000L
        s.network == Network.CHMI -> 120_000L
        s.network == Network.ECCC -> 120_000L
        else -> 60_000L
    }

    private class Item(val url: String, val timeMs: Long, val ranged: Boolean)

    /** Refs into whole-volume files; the key carries the product and tilt to pick inside the file. */
    private fun volumeRefs(s: Site, p: Product, tilt: Int, items: List<Item>) =
        items.map { FrameRef("vol|${p.short}|$tilt|${s.icao}|${if (it.ranged) "r" else "f"}|${it.url}", it.timeMs) }

    private fun utc(pattern: String) = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    private fun parse(f: SimpleDateFormat, s: String) = runCatching { synchronized(f) { f.parse(s)!!.time } }.getOrNull()

    /** Dates (UTC) whose listings to read: today, plus yesterday just after midnight. */
    private fun days(f: SimpleDateFormat): List<String> {
        val now = System.currentTimeMillis()
        val hour = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(java.util.Calendar.HOUR_OF_DAY)
        return (if (hour < 2) listOf(now - 86_400_000L, now) else listOf(now)).map { synchronized(f) { f.format(it) } }
    }

    // ------------------------------------------------------------------ Germany

    private object Dwd {
        private const val BASE = "https://opendata.dwd.de/weather/radar/sites/"
        // Tilt 0 is the precipitation scan (lowest, terrain-following); the rest are volume sweeps.
        private val volIndex = listOf(-1, 4, 3, 2, 1, 0) // 1.5°, 2.5°, 3.5°, 4.5°, 5.5°
        private val nameFmt = utc("yyyyMMddHHmmss")

        private fun dir(s: Site, p: Product, tilt: Int): Pair<String, String>? {
            val scan = if (tilt == 0) "pcp" else "vol"
            val site = s.icao.substring(2).lowercase()
            return when (p.kind) {
                ProductKind.REF -> "sweep_${scan}_z/$site/hdf5/filter_polarimetric/" to "dbzh"
                ProductKind.VEL -> "sweep_${scan}_v/$site/hdf5/filter_polarimetric/" to "vradh"
                ProductKind.CC -> "sweep_${scan}_rhohv/$site/unfiltered/" to "urhohv"
                ProductKind.ZDR -> "sweep_${scan}_zdr/$site/filter_polarimetric/" to "attcorrzdrcorr"
                ProductKind.KDP -> "sweep_${scan}_kdp/$site/filter_polarimetric/" to "kdpcorr"
                else -> null
            }
        }

        suspend fun list(s: Site, p: Product, tilt: Int): List<FrameRef> {
            val (d, tok) = dir(s, p, tilt) ?: return emptyList()
            val idx = if (tilt == 0) "00" else "%02d".format(volIndex[tilt])
            val html = Net.text(BASE + d)
            val re = Regex("href=\"(ras07-[a-z0-9]+_sweeph5onem_${tok}_$idx-(\\d{14})\\d*-[a-z]+-\\d+-hd5)\"")
            return re.findAll(html).mapNotNull { m ->
                parse(nameFmt, m.groupValues[2])?.let { FrameRef("dwd|$BASE$d${m.groupValues[1]}", it) }
            }.toList()
        }

        suspend fun load(ref: FrameRef, p: Product): RadarFrame {
            val url = ref.key.substringAfter('|')
            val bytes = Net.bytes(url)
            val f = withContext(Dispatchers.Default) {
                Odim.decode(Hdf5(ArraySource(bytes)), "dataset1", "dataset1/data1", ref.key, p, ref.timeMs)
            }
            if (p.kind != ProductKind.CC) return f
            // DWD's correlation coefficient is unfiltered: noise fills every bin. Keep only
            // bins where the same scan's reflectivity saw something.
            val zUrl = url.replace(Regex("sweep_(pcp|vol)_rhohv/([a-z]+)/unfiltered/"), "sweep_$1_z/$2/hdf5/filter_polarimetric/").replace("_urhohv_", "_dbzh_")
            val z = runCatching { Net.bytes(zUrl) }.getOrNull() ?: return f
            return withContext(Dispatchers.Default) {
                val zf = Odim.decode(Hdf5(ArraySource(z)), "dataset1", "dataset1/data1", "", Products.REF, ref.timeMs)
                if (zf.data.size == f.data.size) for (i in f.data.indices) if (zf.data[i].toInt() == 0) f.data[i] = 0
                f
            }
        }
    }

    // ------------------------------------------------------------------ volume networks

    private object Fmi {
        private const val BUCKET = "fmi-opendata-radar-volume-hdf5"
        private val dayFmt = utc("yyyy/MM/dd")
        private val nameFmt = utc("yyyyMMddHHmm")
        private val KEY = Regex("<Key>([^<]+/(\\d{12})_[a-z]+_PVOL\\.h5)</Key>")

        suspend fun list(s: Site): List<Item> = days(dayFmt).flatMap { day ->
            val xml = Net.text("https://$BUCKET.s3.amazonaws.com/?list-type=2&prefix=$day/${s.icao.lowercase()}/")
            KEY.findAll(xml).mapNotNull { m ->
                parse(nameFmt, m.groupValues[2])?.let { Item("https://$BUCKET.s3.amazonaws.com/${m.groupValues[1]}", it, true) }
            }.toList()
        }
    }

    private object Smhi {
        private val areas = mapOf(
            "SEANG" to "angelholm", "SEATV" to "atvidaberg", "SEBAA" to "balsta", "SEHEM" to "hemse",
            "SEHUV" to "hudiksvall", "SEKAA" to "karlskrona", "SEKRN" to "kiruna", "SELEK" to "leksand",
            "SELLA" to "lulea", "SEOER" to "ornskoldsvik", "SEOSD" to "ostersund", "SEVAX" to "vara",
        )
        private val dayFmt = utc("yyyy/MM/dd")
        private val nameFmt = utc("yyyyMMddHHmm")

        suspend fun list(s: Site): List<Item> {
            val area = areas[s.icao] ?: return emptyList()
            val re = Regex("\"link\":\"(https://[^\"]+/radar_${area}_qcvol_(\\d{12})\\.h5)\"")
            return days(dayFmt).flatMap { day ->
                val json = Net.text("https://opendata-download-radar.smhi.se/api/version/latest/area/$area/product/qcvol/$day")
                re.findAll(json).mapNotNull { m -> parse(nameFmt, m.groupValues[2])?.let { Item(m.groupValues[1], it, true) } }.toList()
            }
        }
    }

    private object Dmi {
        private val stations = mapOf("DKROM" to "60960", "DKSTE" to "06177", "DKSIN" to "06036", "DKSAM" to "06133", "DKBOR" to "06194")
        private val nameFmt = utc("yyyyMMddHHmm")
        private val HREF = Regex("\"href\":\"(https://opendataapi\\.dmi\\.dk/v1/radardata/download/dk[a-z]+_(\\d{12})\\.vol\\.h5)\"")

        suspend fun list(s: Site, p: Product): List<Item> {
            val st = stations[s.icao] ?: return emptyList()
            // Long-range scans every 10 minutes; Doppler scans (shorter range, better velocity) in between.
            val scan = if (p.kind == ProductKind.VEL) "doppler" else "fullRange"
            val json = Net.text("https://opendataapi.dmi.dk/v1/radardata/collections/volume/items?stationId=$st&scanType=$scan&limit=40&sortorder=datetime,DESC")
            return HREF.findAll(json).mapNotNull { m -> parse(nameFmt, m.groupValues[2])?.let { Item(m.groupValues[1], it, false) } }.toList()
        }
    }

    private object Chmi {
        private val nameFmt = utc("yyyyMMddHHmmss")

        suspend fun list(s: Site, p: Product): List<Item> {
            val m = when (p.kind) {
                ProductKind.REF -> "z"; ProductKind.VEL -> "v"; ProductKind.ZDR -> "zdr"; ProductKind.CC -> "rhohv"
                else -> return emptyList()
            }
            val base = "https://opendata.chmi.cz/meteorology/weather/radar/sites/${s.icao.substring(2).lowercase()}/vol_$m/hdf5/"
            // "…Z" files hold the main volume scan (every sweep); the others are single supplementary sweeps.
            val re = Regex("href=\"(T_PA[A-Z]Z\\d\\d_C_OKPR_(\\d{14})\\.hdf)\"")
            return re.findAll(Net.text(base)).mapNotNull { r -> parse(nameFmt, r.groupValues[2])?.let { Item(base + r.groupValues[1], it, false) } }.toList()
        }
    }

    /**
     * EUMETNET OPERA's open 24-hour cache (CC BY 4.0). Each file name gives the radar, time,
     * elevations and quantities, so frames are chosen from the listing alone. Some radars send
     * whole volumes, others one sweep per file.
     */
    private object Opera {
        // The service moved to EUMETSAT's cloud in December 2026; the ECMWF backup mirrors it.
        private val endpoints = listOf(
            "https://s3.r1.cloud.eumetsat.int/openradar-24h",
            "https://object-store.os-api.cci1.ecmwf.int/openradar-24h-backup",
        )
        @Volatile private var endpoint = endpoints[0]
        private val dayFmt = utc("yyyy/MM/dd")
        private val stampFmt = utc("yyyyMMdd'T'HHmm")
        private val ITEM = Regex("<Key>([^<]+/(PVOL|SCAN)/[a-z]+@(\\d{8}T\\d{4})@([-0-9._]+)@([A-Za-z_]+)\\.h5)</Key>.*?<Size>(\\d+)</Size>")
        private val NEXT = Regex("<NextContinuationToken>([^<]+)</NextContinuationToken>")

        class File(val url: String, val size: Long, val timeMs: Long, val elevs: List<Double>, val qs: Set<String>, val family: String)

        private val listed = HashMap<String, Pair<Long, List<File>>>()

        private suspend fun listPrefix(base: String, prefix: String, startAfter: String): List<File> {
            val out = ArrayList<File>()
            var token: String? = null
            repeat(4) {
                val url = "$base?list-type=2&prefix=$prefix&start-after=$startAfter" +
                    (token?.let { "&continuation-token=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
                val xml = Net.text(url)
                for (m in ITEM.findAll(xml)) {
                    val (key, dir, stamp, el, q, size) = m.destructured
                    val t = parse(stampFmt, stamp) ?: continue
                    val elevs = el.split('_').mapNotNull { it.toDoubleOrNull() }.filter { it < 89.0 }
                    out += File("$base/$key", size.toLong(), t, elevs, q.uppercase().split('_').toSet(), "$dir@$el@$q")
                }
                token = NEXT.find(xml)?.groupValues?.get(1) ?: return out
            }
            return out
        }

        /** The radar's files from the last two and a half hours, re-listed at most every 30 s. */
        private suspend fun files(s: Site): List<File> {
            val now = System.currentTimeMillis()
            synchronized(listed) { listed[s.icao] }?.let { (at, l) -> if (now - at < 30_000) return l }
            val nod = s.icao.lowercase()
            val cc = s.icao.take(2)
            val cutoff = now - 150 * 60_000L
            val days = listOf(cutoff, now).map { synchronized(dayFmt) { dayFmt.format(it) } }.distinct()
            var out: List<File> = emptyList()
            for (base in listOf(endpoint) + endpoints.filter { it != endpoint }) {
                out = days.flatMap { day ->
                    val after = synchronized(stampFmt) { stampFmt.format(cutoff) }
                    listOf("PVOL", "SCAN").flatMap { dir ->
                        listPrefix(base, "$day/$cc/$nod/$dir/", "$day/$cc/$nod/$dir/$nod@$after")
                    }
                }.filter { it.timeMs >= cutoff }
                if (out.isNotEmpty()) { endpoint = base; break }
            }
            synchronized(listed) { listed[s.icao] = now to out }
            return out
        }

        private fun wanted(kind: ProductKind, all: List<File>): List<String> {
            val q = Odim.quantities(kind)
            // Prefer cleaned reflectivity when the radar sends it.
            return if (kind == ProductKind.REF && all.any { "DBZH" in it.qs }) listOf("DBZH") else q
        }

        suspend fun list(s: Site, p: Product, tilt: Int): List<FrameRef> {
            val all = files(s)
            val qs = wanted(p.kind, all)
            val usable = all.filter { f -> qs.any { it in f.qs } }
            if (usable.isEmpty()) return emptyList()
            // Elevations scanned recently, lowest first, merging angles within 0.15°.
            val recent = usable.filter { it.timeMs > usable.maxOf { f -> f.timeMs } - 40 * 60_000L }
            val angles = ArrayList<Double>()
            for (e in recent.flatMap { it.elevs }.sorted()) if (angles.isEmpty() || e - angles.last() > 0.15) angles += e
            val target = angles.getOrNull(tilt) ?: return emptyList()
            val cands = usable.filter { f -> f.elevs.any { Math.abs(it - target) <= 0.15 } }
            // Stick to one kind of file so the loop doesn't flip between scan modes:
            // for reflectivity favour long-range scans (no velocity), then whichever arrives most often.
            val fam = cands.groupBy { it.family }.maxByOrNull { (_, l) ->
                val longRange = p.kind == ProductKind.REF && l[0].qs.none { it.startsWith("VRAD") }
                (if (longRange) 10_000 else 0) + l.size
            }?.value ?: return emptyList()
            return fam.map { FrameRef("opera|${p.short}|$target|${if (it.size > 3_000_000) "r|${it.size}" else "f|0"}|${it.url}", it.timeMs) }
        }

        suspend fun load(ref: FrameRef, p: Product): RadarFrame = withContext(Dispatchers.IO) {
            val parts = ref.key.split('|', limit = 6)
            val target = parts[2].toDouble()
            val url = parts[5]
            val site = url.substringAfterLast('/').substringBefore('@').uppercase()
            val h = synchronized(volumes) { volumes[url] } ?: run {
                val src: ByteSource = if (parts[3] == "r") RangeSource(Net.http, url, parts[4].toLong()) else ArraySource(Net.bytes(url))
                Hdf5(src).also { synchronized(volumes) { volumes[url] = it } }
            }
            val sweeps = h.list("/").filter { it.startsWith("dataset") }.mapNotNull { ds ->
                val w = h.attrs("$ds/where")
                val el = w["elangle"] as? Double ?: return@mapNotNull null
                if (Math.abs(el - target) > 0.2) null else ds to (w["nbins"] as? Double ?: 0.0) * (w["rscale"] as? Double ?: 0.0)
            }
            val ds = sweeps.maxByOrNull { it.second }?.first ?: error("No sweep at this tilt")
            // MeteoSwiss leaves DBZH empty and sends its reflectivity as TH.
            val qs = if (p.kind == ProductKind.REF && site.startsWith("CH")) listOf("TH", "DBZH") else Odim.quantities(p.kind)
            val path = Volume.dataFor(site, h, ds, qs) ?: error("No ${p.short} at this tilt")
            val f = withContext(Dispatchers.Default) { Odim.decode(h, ds, path, ref.key, p, ref.timeMs) }
            if (p.kind == ProductKind.CC || p.kind == ProductKind.ZDR) runCatching { Volume.mask(f, site, h, ds, url, 0, false) }
            f
        }
    }

    /** Opens whole-volume files (in full or by range) and picks the sweep and moment. */
    private object Volume {
        /** Per radar: each dataset's elevation and range, which stay the same from scan to scan. */
        private val tables = HashMap<String, List<Triple<String, Double, Double>>>()
        /** Per radar and quantity: the data group it was last found in. */
        private val names = HashMap<String, String>()

        private fun table(h: Hdf5) = h.list("/").filter { it.startsWith("dataset") }.mapNotNull { ds ->
            val w = h.attrs("$ds/where")
            val el = w["elangle"] as? Double ?: return@mapNotNull null
            Triple(ds, el, (w["nbins"] as? Double ?: 0.0) * (w["rscale"] as? Double ?: 0.0) / 1000.0)
        }

        /** The dataset for tilt [tilt]: one per elevation, the longest-range one when an angle is scanned twice. */
        private fun sweepFor(key: String, h: Hdf5, tilt: Int): String {
            fun pick(t: List<Triple<String, Double, Double>>) = t.groupBy { Math.round(it.second * 10) }.values
                .map { g -> g.maxBy { it.third } }.sortedBy { it.second }.getOrNull(tilt)
            var c = synchronized(tables) { tables[key] }?.let { pick(it) }
            // Check against this file; rebuild if the scan strategy changed.
            val ok = c != null && (h.attrs("${c.first}/where")["elangle"] as? Double)?.let { Math.abs(it - c.second) < 0.05 } == true
            if (!ok) {
                val t = table(h)
                synchronized(tables) { tables[key] = t }
                c = pick(t)
            }
            return c?.first ?: error("No sweep at this tilt")
        }

        fun dataFor(site: String, h: Hdf5, ds: String, wanted: List<String>): String? {
            for (q in wanted) {
                val known = synchronized(names) { names["$site|$q"] } ?: continue
                if ((h.attrs("$ds/$known/what")["quantity"] as? String)?.uppercase() == q) return "$ds/$known"
            }
            val found = HashMap<String, String>()
            for (g in h.list(ds).filter { it.startsWith("data") }) {
                val q = (h.attrs("$ds/$g/what")["quantity"] as? String)?.uppercase() ?: continue
                found[q] = g
                synchronized(names) { names["$site|$q"] = g }
                if (q == wanted.first()) break
            }
            return wanted.firstNotNullOfOrNull { q -> found[q]?.let { "$ds/$it" } }
        }

        suspend fun load(ref: FrameRef, p: Product): RadarFrame = withContext(Dispatchers.IO) {
            val parts = ref.key.split('|', limit = 6)
            val tilt = parts[2].toInt()
            val site = parts[3]
            val url = parts[5]
            val h = synchronized(volumes) { volumes[url] } ?: run {
                val src: ByteSource = if (parts[4] == "r") RangeSource(Net.http, url) else ArraySource(Net.bytes(url))
                Hdf5(src).also { synchronized(volumes) { volumes[url] = it } }
            }
            // CHMI files differ per moment, so their layout is remembered per moment too.
            val chmi = site.startsWith("CZ")
            val ds = sweepFor("$site|${if (chmi) p.short else ""}", h, tilt)
            val path = dataFor(site, h, ds, Odim.quantities(p.kind)) ?: error("No ${p.short} at this tilt")
            val f = withContext(Dispatchers.Default) { Odim.decode(h, ds, path, ref.key, p, ref.timeMs) }
            if (p.kind == ProductKind.CC || p.kind == ProductKind.ZDR || p.kind == ProductKind.KDP) runCatching { mask(f, site, h, ds, url, tilt, chmi) }
            f
        }

        /** Dual-pol moments carry values in clutter and noise; keep bins where the scan's reflectivity has echo. */
        suspend fun mask(f: RadarFrame, site: String, h: Hdf5, ds: String, url: String, tilt: Int, chmi: Boolean) {
            val (zh, zds) = if (chmi) {
                val zUrl = url.replace(Regex("/vol_(rhohv|zdr)/"), "/vol_z/").replace(Regex("T_PA[KL]Z"), "T_PAGZ")
                val zh = Hdf5(ArraySource(Net.bytes(zUrl)))
                zh to sweepFor("$site|REF", zh, tilt)
            } else h to ds
            val zPath = dataFor(site, zh, zds, Odim.quantities(ProductKind.REF)) ?: return
            val z = withContext(Dispatchers.Default) { Odim.decode(zh, zds, zPath, "", Products.REF, f.timeMs) }
            if (z.data.size != f.data.size) return
            for (i in f.data.indices) if (z.data[i].toInt() == 0) f.data[i] = 0
        }
    }
}
