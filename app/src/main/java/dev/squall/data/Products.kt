package dev.squall.data

/** Radar products served as NEXRAD Level 3 files. */
enum class ProductKind { REF, VEL, CC, ZDR, KDP, HC, VIL, ET }

data class Product(
    val kind: ProductKind,
    val name: String,
    val short: String,
    /** Level 3 product suffix (B, G, ...) for tilted products, or the full code (DVL, EET). */
    val suffix: String,
    val tilted: Boolean,
    val unit: String,
    /** Legend range in display units. */
    val legendMin: Float,
    val legendMax: Float,
    val legendTicks: List<Float>,
) {
    fun code(tilt: String) = if (tilted) tilt + suffix else suffix
}

object Products {
    /** Level 3 tilt prefixes in ascending elevation order. */
    val TILTS = listOf("N0", "NA", "N1", "NB", "N2", "N3")

    val REF = Product(ProductKind.REF, "Reflectivity", "REF", "B", true, "dBZ", -10f, 80f, listOf(0f, 10f, 20f, 30f, 40f, 50f, 60f, 70f))
    val VEL = Product(ProductKind.VEL, "Velocity", "VEL", "G", true, "kt", -140f, 140f, listOf(-100f, -60f, -20f, 0f, 20f, 60f, 100f))
    val CC = Product(ProductKind.CC, "Correlation Coefficient", "CC", "C", true, "", 0.2f, 1.05f, listOf(0.3f, 0.5f, 0.7f, 0.8f, 0.9f, 0.95f, 1.0f))
    val ZDR = Product(ProductKind.ZDR, "Differential Reflectivity", "ZDR", "X", true, "dB", -4f, 8f, listOf(-2f, 0f, 1f, 2f, 3f, 4f, 6f))
    val KDP = Product(ProductKind.KDP, "Specific Differential Phase", "KDP", "K", true, "°/km", -2f, 8f, listOf(0f, 1f, 2f, 3f, 4f, 6f))
    val HC = Product(ProductKind.HC, "Hydrometeor Classification", "HC", "H", true, "", 0f, 160f, emptyList())
    val VIL = Product(ProductKind.VIL, "Digital VIL", "VIL", "DVL", false, "kg/m²", 0f, 80f, listOf(5f, 10f, 20f, 30f, 40f, 55f, 70f))
    val ET = Product(ProductKind.ET, "Enhanced Echo Tops", "ET", "EET", false, "kft", 0f, 70f, listOf(10f, 20f, 30f, 40f, 50f, 60f))

    val all = listOf(REF, VEL, CC, ZDR, KDP, HC, VIL, ET)

    fun byShort(s: String?) = all.firstOrNull { it.short == s }

    /** TDWR sites publish three tilts of reflectivity (TZ) and velocity (TV). */
    const val TDWR_TILTS = 3
    fun tdwrSupports(p: Product) = p.kind == ProductKind.REF || p.kind == ProductKind.VEL

    /** Level 3 product code for this site, or null when the site does not publish it. */
    fun l3Code(p: Product, tilt: String, tdwr: Boolean): String? {
        if (!tdwr) return p.code(tilt)
        val i = TILTS.indexOf(tilt)
        if (!tdwrSupports(p) || i !in 0 until TDWR_TILTS) return null
        return (if (p.kind == ProductKind.REF) "TZ" else "TV") + i
    }

    /** Hydrometeor classes: code to (label, colour). */
    val hcClasses = linkedMapOf(
        10 to ("Biological" to 0xFF9AA0A6.toInt()),
        20 to ("Ground clutter" to 0xFF7A5A36.toInt()),
        30 to ("Ice crystals" to 0xFFB8E6FF.toInt()),
        40 to ("Dry snow" to 0xFF6FA8E6.toInt()),
        50 to ("Wet snow" to 0xFF3460D9.toInt()),
        60 to ("Rain" to 0xFF5FD45F.toInt()),
        70 to ("Heavy rain" to 0xFF1C8F1C.toInt()),
        80 to ("Big drops" to 0xFFF2DD4B.toInt()),
        90 to ("Graupel" to 0xFFF5A142.toInt()),
        100 to ("Hail / rain" to 0xFFE8301F.toInt()),
        110 to ("Large hail" to 0xFFC0179E.toInt()),
        120 to ("Giant hail" to 0xFF7E1FD8.toInt()),
        140 to ("Unknown" to 0xFF505862.toInt()),
        150 to ("Range folded" to 0xFF7A2E9C.toInt()),
    )

    const val RF_COLOR = 0xFF7F00CF.toInt()

    private fun stops(vararg s: Pair<Float, Long>) = s.map { it.first to it.second.toInt() }

    /** Colour ramps in display units. A repeated value makes a hard edge. */
    private val ramps: Map<ProductKind, List<Pair<Float, Int>>> = mapOf(
        ProductKind.REF to stops(
            -10f to 0x00000000L, 4.99f to 0x00000000L,
            5f to 0x8C5D6B7EL, 10f to 0xB0628BA8L, 15f to 0xD04AA6C2L,
            20f to 0xFF2FC79AL, 27f to 0xFF1FA64AL, 34.99f to 0xFF0E6E24L,
            35f to 0xFF0E6E24L, 39.99f to 0xFFB8C21AL,
            40f to 0xFFF6E60CL, 44.99f to 0xFFF6B20CL,
            45f to 0xFFF59A0BL, 49.99f to 0xFFF0600BL,
            50f to 0xFFE8200CL, 59.99f to 0xFF8F0610L,
            60f to 0xFFF22FE2L, 64.99f to 0xFFB13AF0L,
            65f to 0xFF8A3CF0L, 69.99f to 0xFFD9C8FFL,
            70f to 0xFFFFFFFFL, 75f to 0xFFB0FFFFL, 80f to 0xFF40E0F0L,
        ),
        // Classic velocity scale, -140 to +140 kt: inbound magenta → blue → cyan → greens,
        // grey near zero, outbound reds → pink → cream → orange → brown.
        ProductKind.VEL to stops(
            -139.9f to 0xFFFF0084L,
            -136.7f to 0xFFF30085L,
            -133.6f to 0xFFE10188L,
            -130.4f to 0xFFCE018AL,
            -127.3f to 0xFFBC028DL,
            -124.1f to 0xFFA9028FL,
            -121.0f to 0xFF970392L,
            -117.8f to 0xFF8A0393L,
            -114.7f to 0xFF780496L,
            -111.6f to 0xFF5D0599L,
            -108.4f to 0xFF450499L,
            -105.3f to 0xFF2C0399L,
            -102.1f to 0xFF160299L,
            -99.0f to 0xFF1822A3L,
            -95.8f to 0xFF1A37AAL,
            -92.7f to 0xFF1D57B5L,
            -89.5f to 0xFF2077C0L,
            -86.4f to 0xFF2397CAL,
            -83.2f to 0xFF26B7D5L,
            -80.1f to 0xFF30E0E3L,
            -76.9f to 0xFF3AE0E3L,
            -73.8f to 0xFF4EE2E5L,
            -70.7f to 0xFF61E5E8L,
            -67.5f to 0xFF75E7EAL,
            -64.4f to 0xFF88E9ECL,
            -61.2f to 0xFF9CEBEEL,
            -58.1f to 0xFFAFEDF0L,
            -56.0f to 0xFFB6EEF1L,
            -55.7f to 0xFFA7F1DAL,
            -54.9f to 0xFFA7F1DAL,
            -51.8f to 0xFF7FF5A3L,
            -48.6f to 0xFF57F86CL,
            -45.5f to 0xFF2EFC34L,
            -43.9f to 0xFF21FD22L,
            -43.7f to 0xFF03FA03L,
            -42.3f to 0xFF03F503L,
            -39.2f to 0xFF03E503L,
            -36.0f to 0xFF03DB03L,
            -32.9f to 0xFF03CB03L,
            -29.8f to 0xFF03BB03L,
            -26.6f to 0xFF02AB02L,
            -23.5f to 0xFF029C02L,
            -20.3f to 0xFF028C02L,
            -17.2f to 0xFF027C02L,
            -14.0f to 0xFF027202L,
            -10.9f to 0xFF056603L,
            -10.6f to 0xFF056603L,
            -10.4f to 0xFF4E794CL,
            -7.7f to 0xFF567C54L,
            -4.6f to 0xFF628060L,
            -1.4f to 0xFF6E846CL,
            0.4f to 0xFF728570L,
            0.7f to 0xFF8A7676L,
            1.7f to 0xFF8A7281L,
            4.9f to 0xFF896673L,
            8.0f to 0xFF87525EL,
            11.1f to 0xFF853F48L,
            12.5f to 0xFF843841L,
            12.7f to 0xFF6E0000L,
            14.3f to 0xFF730000L,
            17.4f to 0xFF840001L,
            20.6f to 0xFF950002L,
            23.7f to 0xFFA50003L,
            26.9f to 0xFFB00003L,
            30.0f to 0xFFC10004L,
            33.2f to 0xFFD20005L,
            36.3f to 0xFFE30006L,
            39.5f to 0xFFF30007L,
            40.0f to 0xFFF30007L,
            40.2f to 0xFFFA3751L,
            42.6f to 0xFFFA4161L,
            45.7f to 0xFFFB4C71L,
            48.9f to 0xFFFC5D8AL,
            52.0f to 0xFFFC6DA3L,
            55.2f to 0xFFFD7EBCL,
            58.3f to 0xFFFF8CD5L,
            61.5f to 0xFFFFA8C6L,
            64.6f to 0xFFFFC5B7L,
            67.8f to 0xFFFFD8ADL,
            70.9f to 0xFFFFE49FL,
            74.1f to 0xFFFFD793L,
            77.2f to 0xFFFFCA86L,
            80.4f to 0xFFFFBD79L,
            83.5f to 0xFFFFB06CL,
            86.6f to 0xFFFFA260L,
            89.8f to 0xFFFF9A57L,
            92.9f to 0xFFFC874EL,
            96.1f to 0xFFF17E48L,
            99.2f to 0xFFE77543L,
            102.4f to 0xFFDC6C3EL,
            105.5f to 0xFFD16238L,
            108.7f to 0xFFCA5C35L,
            111.8f to 0xFFC0532FL,
            115.0f to 0xFFB54A2AL,
            118.1f to 0xFFAA4024L,
            121.3f to 0xFFA0371FL,
            124.4f to 0xFF952E1AL,
            127.5f to 0xFF8A2414L,
            130.7f to 0xFF831E11L,
            133.8f to 0xFF79150BL,
            137.0f to 0xFF6E0C06L,
            139.6f to 0xFF670602L,
        ),
        ProductKind.CC to stops(
            0.2f to 0xFF1C1C66L, 0.45f to 0xFF3050C0L, 0.6f to 0xFF3FA2E0L,
            0.7f to 0xFF2FC9A0L, 0.8f to 0xFF80D44AL, 0.85f to 0xFFDAE040L,
            0.9f to 0xFFF5B021L, 0.95f to 0xFFEF5A1FL, 0.97f to 0xFFC8143CL,
            1.0f to 0xFFF0A0E8L, 1.05f to 0xFFFFFFFFL,
        ),
        ProductKind.ZDR to stops(
            -4f to 0xFF2E2E2EL, -1f to 0xFF606A80L, 0f to 0xFFA9AEB8L,
            0.5f to 0xFF4FA3E0L, 1f to 0xFF2FBF7FL, 2f to 0xFFD6E040L,
            3f to 0xFFF59A1FL, 4f to 0xFFE8301FL, 5f to 0xFFB0103EL,
            6f to 0xFFF040E0L, 8f to 0xFFFFFFFFL,
        ),
        ProductKind.KDP to stops(
            -2f to 0x60404040L, 0f to 0x70707070L, 0.3f to 0xC04A7FB0L,
            0.6f to 0xFF3F8FD0L, 1f to 0xFF2FBF7FL, 2f to 0xFFD6E040L,
            3f to 0xFFF59A1FL, 4f to 0xFFE8301FL, 6f to 0xFFF040E0L,
            8f to 0xFFFFFFFFL,
        ),
        ProductKind.VIL to stops(
            0f to 0x00000000L, 0.99f to 0x00000000L, 1f to 0xA02B3F5AL,
            5f to 0xFF2F7FBFL, 10f to 0xFF2FBF7FL, 20f to 0xFFD6E040L,
            30f to 0xFFF59A1FL, 40f to 0xFFE8301FL, 55f to 0xFFF040E0L,
            70f to 0xFFFFFFFFL, 80f to 0xFFB0FFFFL,
        ),
        ProductKind.ET to stops(
            0f to 0x00000000L, 4.99f to 0x00000000L, 5f to 0xA02B3F5AL,
            15f to 0xFF2F7FBFL, 25f to 0xFF2FBF7FL, 35f to 0xFFD6E040L,
            45f to 0xFFF59A1FL, 55f to 0xFFE8301FL, 65f to 0xFFF040E0L,
            70f to 0xFFFFFFFFL,
        ),
    )

    /** ARGB colour for a value in display units. */
    fun color(kind: ProductKind, v: Float): Int {
        if (kind == ProductKind.HC) return hcClasses[v.toInt()]?.second ?: 0
        val r = ramps.getValue(kind)
        if (v <= r.first().first) return r.first().second
        if (v >= r.last().first) return r.last().second
        for (i in 1 until r.size) {
            val (v1, c1) = r[i]
            if (v <= v1) {
                val (v0, c0) = r[i - 1]
                val t = if (v1 == v0) 1f else (v - v0) / (v1 - v0)
                return lerp(c0, c1, t)
            }
        }
        return r.last().second
    }

    private fun lerp(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a ushr s) and 0xFF) + (((b ushr s) and 0xFF) - ((a ushr s) and 0xFF)) * t).toInt().coerceIn(0, 255)
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    fun format(p: Product, v: Float): String = when (p.kind) {
        ProductKind.HC -> hcClasses[v.toInt()]?.first ?: "—"
        ProductKind.CC -> "%.3f".format(v)
        ProductKind.ZDR, ProductKind.KDP -> "%.2f %s".format(v, p.unit)
        ProductKind.REF -> "%.1f %s".format(v, p.unit)
        ProductKind.VEL -> "%+.0f %s".format(dev.squall.Units.productValue(p.kind, v), dev.squall.Units.productUnit(p))
        ProductKind.VIL -> "%.1f %s".format(v, p.unit)
        ProductKind.ET -> (if (dev.squall.Units.height == dev.squall.Units.Height.M) "%.1f %s" else "%.0f %s").format(dev.squall.Units.productValue(p.kind, v), dev.squall.Units.productUnit(p))
    }
}
