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
    val VEL = Product(ProductKind.VEL, "Velocity", "VEL", "G", true, "kt", -100f, 100f, listOf(-80f, -50f, -20f, 0f, 20f, 50f, 80f))
    val CC = Product(ProductKind.CC, "Correlation Coefficient", "CC", "C", true, "", 0.2f, 1.05f, listOf(0.3f, 0.5f, 0.7f, 0.8f, 0.9f, 0.95f, 1.0f))
    val ZDR = Product(ProductKind.ZDR, "Differential Reflectivity", "ZDR", "X", true, "dB", -4f, 8f, listOf(-2f, 0f, 1f, 2f, 3f, 4f, 6f))
    val KDP = Product(ProductKind.KDP, "Specific Differential Phase", "KDP", "K", true, "°/km", -2f, 8f, listOf(0f, 1f, 2f, 3f, 4f, 6f))
    val HC = Product(ProductKind.HC, "Hydrometeor Classification", "HC", "H", true, "", 0f, 160f, emptyList())
    val VIL = Product(ProductKind.VIL, "Digital VIL", "VIL", "DVL", false, "kg/m²", 0f, 80f, listOf(5f, 10f, 20f, 30f, 40f, 55f, 70f))
    val ET = Product(ProductKind.ET, "Enhanced Echo Tops", "ET", "EET", false, "kft", 0f, 70f, listOf(10f, 20f, 30f, 40f, 50f, 60f))

    val all = listOf(REF, VEL, CC, ZDR, KDP, HC, VIL, ET)

    fun byShort(s: String?) = all.firstOrNull { it.short == s }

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

    const val RF_COLOR = 0xFF7A2E9C.toInt()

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
        ProductKind.VEL to stops(
            -140f to 0xFFE0FFFFL, -100f to 0xFF00E5FFL, -70f to 0xFF00FF56L,
            -40f to 0xFF12C445L, -15f to 0xFF0F8A35L, -2f to 0xFF3E5A44L,
            0f to 0xFF555555L,
            2f to 0xFF5E4040L, 15f to 0xFF9A1616L, 40f to 0xFFDA1E1EL,
            70f to 0xFFFF3D2EL, 100f to 0xFFFFB000L, 140f to 0xFFFFF5C0L,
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
        ProductKind.VEL -> "%+.0f %s".format(v, p.unit)
        ProductKind.VIL -> "%.1f %s".format(v, p.unit)
        ProductKind.ET -> "%.0f %s".format(v, p.unit)
    }
}
