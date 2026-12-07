package dev.squall.data

import okhttp3.OkHttpClient
import okhttp3.Request
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater

/** Random access to a file's bytes, in memory or over HTTP range requests. */
interface ByteSource {
    val size: Long
    fun read(off: Long, len: Int): ByteArray
    /** Hint that these (offset, length) ranges are about to be read, so they can be fetched together. */
    fun prefetch(ranges: List<Pair<Long, Int>>) {}
}

class ArraySource(private val b: ByteArray) : ByteSource {
    override val size get() = b.size.toLong()
    override fun read(off: Long, len: Int): ByteArray {
        require(off >= 0 && off + len <= b.size) { "read past end" }
        return b.copyOfRange(off.toInt(), off.toInt() + len)
    }
}

/**
 * Reads a remote file in fixed blocks with HTTP range requests, keeping the blocks it has
 * fetched. Large single reads (compressed chunks) go out as one request.
 */
class RangeSource(private val http: OkHttpClient, private val url: String, knownSize: Long = -1) : ByteSource {
    private val blocks = HashMap<Long, ByteArray>()
    /** Large reads (compressed chunks), kept so a second pass over the same chunk is free. */
    private val big = HashMap<Long, ByteArray>()
    /** The whole file, when the server ignores range requests. */
    @Volatile private var whole: ByteArray? = null
    @Volatile private var total = knownSize
    var requests = 0; private set

    /** File size; some servers don't report it, in which case reads just stop at the end. */
    override val size: Long get() {
        if (total < 0) read(0, 1)
        return if (total < 0) Long.MAX_VALUE else total
    }

    override fun read(off: Long, len: Int): ByteArray {
        whole?.let { w -> return w.copyOfRange(off.toInt(), minOf(w.size, (off + len).toInt())) }
        if (len > BLOCK * 2) {
            synchronized(big) { big[off] }?.takeIf { it.size >= len }?.let { return if (it.size == len) it else it.copyOf(len) }
            return fetch(off, len).also { b -> synchronized(big) { big[off] = b } }
        }
        val out = java.io.ByteArrayOutputStream(len)
        var p = 0
        while (p < len) {
            val at = off + p
            val bi = at / BLOCK
            val blk = synchronized(blocks) { blocks[bi] } ?: run {
                val b = fetch(bi * BLOCK, BLOCK)
                whole?.let { w -> return w.copyOfRange(off.toInt(), minOf(w.size, (off + len).toInt())) }
                b.also { synchronized(blocks) { blocks[bi] = it } }
            }
            val o = (at - bi * BLOCK).toInt()
            if (o >= blk.size) break // past the end of the file
            val n = minOf(len - p, blk.size - o)
            out.write(blk, o, n)
            p += n
            if (blk.size < BLOCK) break
        }
        return out.toByteArray()
    }

    /**
     * Fetches the given ranges at once: neighbouring small reads merge into one request of up to
     * [SPAN] blocks, and the requests run in parallel. Over a slow, distant server the round trips,
     * not the bytes, are what take the time.
     */
    override fun prefetch(ranges: List<Pair<Long, Int>>) {
        if (whole != null || ranges.isEmpty()) return
        val needBlocks = java.util.TreeSet<Long>()
        val bigs = ArrayList<Pair<Long, Int>>()
        for ((off, len) in ranges) {
            if (len <= 0) continue
            if (len > BLOCK * 2) { if (synchronized(big) { big[off] } == null) bigs += off to len }
            else for (bi in off / BLOCK..(off + len - 1) / BLOCK) if (synchronized(blocks) { blocks[bi] } == null) needBlocks += bi
        }
        val tasks = ArrayList<java.util.concurrent.Callable<Unit>>()
        // Runs of neighbouring blocks, each one request.
        var start = -1L; var n = 0
        fun flush() {
            if (n == 0) return
            val s0 = start; val cnt = n
            tasks += java.util.concurrent.Callable {
                val b = fetch(s0 * BLOCK, cnt * BLOCK)
                if (whole == null) for (i in 0 until cnt) {
                    val a = i * BLOCK
                    if (a >= b.size) break
                    synchronized(blocks) { blocks[s0 + i] = b.copyOfRange(a, minOf(b.size, a + BLOCK)) }
                }
            }
            n = 0
        }
        for (bi in needBlocks) {
            if (n > 0 && (bi != start + n || n >= SPAN)) flush()
            if (n == 0) start = bi
            n++
        }
        flush()
        for ((off, len) in bigs) tasks += java.util.concurrent.Callable { val b = fetch(off, len); synchronized(big) { big[off] = b } }
        if (tasks.size == 1) { tasks[0].call(); return }
        // Failures are left for the ordinary read to retry and report.
        pool.invokeAll(tasks)
    }

    private fun fetch(off: Long, len: Int): ByteArray {
        requests++
        val req = Request.Builder().url(url).header("Range", "bytes=$off-${off + len - 1}").build()
        http.newCall(req).execute().use { r ->
            if (r.code == 416) return ByteArray(0)
            if (r.code != 206 && r.code != 200) error("HTTP ${r.code}")
            val body = r.body!!.bytes()
            if (r.code == 200) {
                whole = body; total = body.size.toLong()
                return body.copyOfRange(minOf(off, total).toInt(), minOf(total, off + len).toInt())
            }
            r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.let { total = it }
            return body
        }
    }

    companion object {
        const val BLOCK = 32 * 1024
        /** Most blocks merged into one request. */
        const val SPAN = 16
        private val pool = java.util.concurrent.Executors.newFixedThreadPool(6) { r -> Thread(r, "range-fetch").apply { isDaemon = true } }
    }
}

/**
 * A small read-only HDF5 reader covering what radar volume files (ODIM_H5) use: superblock
 * versions 0–3, version 1 and 2 object headers, symbol-table and compact-link groups,
 * compact attributes (numbers and fixed-length strings), and contiguous or chunked datasets
 * with deflate and shuffle filters.
 */
class Hdf5(private val src: ByteSource) {
    private var so = 8 // size of offsets
    private var sl = 8 // size of lengths
    private val root: Long

    init {
        val sb = src.read(0, minOf(128L, src.size).toInt())
        val sig = byteArrayOf(0x89.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'F'.code.toByte(), 0x0d, 0x0a, 0x1a, 0x0a)
        require((0 until 8).all { sb[it] == sig[it] }) { "Not an HDF5 file" }
        val ver = sb[8].toInt()
        root = when (ver) {
            0, 1 -> {
                so = sb[13].toInt(); sl = sb[14].toInt()
                val base = 24 + if (ver == 1) 4 else 0
                // base, free-space, EOF, driver addresses; then the root symbol table entry.
                le(sb, base + 4 * so + so, so)
            }
            2, 3 -> {
                so = sb[9].toInt(); sl = sb[10].toInt()
                le(sb, 12 + 3 * so, so)
            }
            else -> error("HDF5 superblock v$ver")
        }
    }

    // ------------------------------------------------------------------ objects

    class Msg(val type: Int, val data: ByteArray)

    private val headerCache = HashMap<Long, List<Msg>>()

    private fun messages(addr: Long): List<Msg> = synchronized(headerCache) { headerCache[addr] } ?: readMessages(addr).also {
        synchronized(headerCache) { headerCache[addr] = it }
    }

    private fun readMessages(addr: Long): List<Msg> {
        val head = src.read(addr, 16)
        val out = ArrayList<Msg>()
        if (head[0] == 'O'.code.toByte() && head[1] == 'H'.code.toByte() && head[2] == 'D'.code.toByte() && head[3] == 'R'.code.toByte()) {
            val flags = head[5].toInt() and 0xFF
            var p = 6
            if (flags and 0x20 != 0) p += 16
            if (flags and 0x10 != 0) p += 4
            val sz = 1 shl (flags and 3)
            val more = src.read(addr + p, sz)
            val len0 = le(more, 0, sz)
            val blocks = ArrayDeque<Pair<Long, Long>>()
            blocks += (addr + p + sz) to len0
            while (blocks.isNotEmpty()) {
                val (st, n) = blocks.removeFirst()
                val b = src.read(st, n.toInt())
                var q = 0
                val gap = if (flags and 4 != 0) 6 else 4
                while (q + gap <= b.size - 4) {
                    val t = b[q].toInt() and 0xFF
                    val ms = le(b, q + 1, 2).toInt()
                    q += gap
                    if (q + ms > b.size) break
                    val d = b.copyOfRange(q, q + ms)
                    if (t == 0x10) {
                        val ca = le(d, 0, so); val cl = le(d, so, sl)
                        blocks += (ca + 4) to (cl - 8) // skip OCHK signature and checksum
                    } else if (t != 0) out += Msg(t, d)
                    q += ms
                }
            }
        } else {
            require(head[0].toInt() == 1) { "object header v${head[0]}" }
            val nMsgs = le(head, 2, 2).toInt()
            val size = le(head, 8, 4)
            val blocks = ArrayDeque<Pair<Long, Long>>()
            blocks += (addr + 16) to size
            var seen = 0
            while (blocks.isNotEmpty() && seen < nMsgs) {
                val (st, n) = blocks.removeFirst()
                val b = src.read(st, n.toInt())
                var q = 0
                while (q + 8 <= b.size && seen < nMsgs) {
                    val t = le(b, q, 2).toInt()
                    val ms = le(b, q + 2, 2).toInt()
                    q += 8
                    if (q + ms > b.size) break
                    val d = b.copyOfRange(q, q + ms)
                    seen++
                    if (t == 0x10) blocks += le(d, 0, so) to le(d, so, sl)
                    else if (t != 0) out += Msg(t, d)
                    q += ms
                }
            }
        }
        return out
    }

    /** Child names and object-header addresses of a group. */
    private val childCache = HashMap<Long, Map<String, Long>>()

    fun children(addr: Long): Map<String, Long> = synchronized(childCache) { childCache[addr] } ?: run {
        val out = LinkedHashMap<String, Long>()
        for (m in messages(addr)) when (m.type) {
            0x11 -> symbolTable(le(m.data, 0, so), le(m.data, so, so), out)
            0x06 -> link(m.data)?.let { out[it.first] = it.second }
        }
        synchronized(childCache) { childCache[addr] = out }
        out
    }

    private fun symbolTable(btree: Long, heap: Long, out: MutableMap<String, Long>) {
        val h = src.read(heap, 8 + 2 * sl + so)
        require(String(h, 0, 4, Charsets.US_ASCII) == "HEAP") { "bad local heap" }
        val dataSize = le(h, 8, sl).toInt()
        val dataAddr = le(h, 8 + 2 * sl, so)
        val names = src.read(dataAddr, dataSize)
        fun name(off: Long): String {
            var e = off.toInt()
            while (e < names.size && names[e].toInt() != 0) e++
            return String(names, off.toInt(), e - off.toInt(), Charsets.UTF_8)
        }
        fun walk(node: Long) {
            val hd = src.read(node, 8 + 2 * so)
            require(String(hd, 0, 4, Charsets.US_ASCII) == "TREE") { "bad group B-tree" }
            val level = hd[5].toInt()
            val entries = le(hd, 6, 2).toInt()
            val body = src.read(node + 8 + 2 * so, (entries + 1) * sl + entries * so)
            for (i in 0 until entries) {
                val child = le(body, (i + 1) * sl + i * so, so)
                if (level > 0) walk(child) else {
                    val sn = src.read(child, 8)
                    require(String(sn, 0, 4, Charsets.US_ASCII) == "SNOD") { "bad symbol node" }
                    val n = le(sn, 6, 2).toInt()
                    val es = 2 * so + 24
                    val ent = src.read(child + 8, n * es)
                    for (k in 0 until n) out[name(le(ent, k * es, so))] = le(ent, k * es + so, so)
                }
            }
        }
        walk(btree)
    }

    private fun link(d: ByteArray): Pair<String, Long>? {
        val flags = d[1].toInt() and 0xFF
        var p = 2
        var type = 0
        if (flags and 0x08 != 0) { type = d[p].toInt(); p++ }
        if (flags and 0x04 != 0) p += 8
        if (flags and 0x10 != 0) p++
        val lsz = 1 shl (flags and 3)
        val nl = le(d, p, lsz).toInt(); p += lsz
        val name = String(d, p, nl, Charsets.UTF_8); p += nl
        if (type != 0) return null // soft or external link
        return name to le(d, p, so)
    }

    /** Object-header address of [path] such as "dataset1/data1/what", or null. */
    fun find(path: String): Long? {
        var a = root
        for (part in path.trim('/').split('/')) {
            if (part.isEmpty()) continue
            a = children(a)[part] ?: return null
        }
        return a
    }

    fun list(path: String): List<String> = find(path)?.let { children(it).keys.toList() } ?: emptyList()

    // ------------------------------------------------------------------ attributes

    /** Attributes of the object at [path]: numbers as Double/DoubleArray, strings as String. */
    fun attrs(path: String): Map<String, Any> {
        val a = find(path) ?: return emptyMap()
        val out = HashMap<String, Any>()
        for (m in messages(a)) if (m.type == 0x0C) runCatching { attribute(m.data) }.getOrNull()?.let { out[it.first] = it.second }
        return out
    }

    private fun attribute(d: ByteArray): Pair<String, Any>? {
        val v = d[0].toInt()
        val nameSize = le(d, 2, 2).toInt()
        val dtSize = le(d, 4, 2).toInt()
        val dsSize = le(d, 6, 2).toInt()
        var p = if (v == 3) 9 else 8
        fun pad(n: Int) = if (v == 1) (n + 7) / 8 * 8 else n
        val name = String(d, p, nameSize, Charsets.UTF_8).trimEnd('\u0000'); p += pad(nameSize)
        val dt = Datatype.parse(d, p); p += pad(dtSize)
        val count = dataspaceCount(d, p); p += pad(dsSize)
        return name to (dt.decode(d, p, count) ?: return null)
    }

    private fun dataspaceDims(d: ByteArray, p: Int): LongArray {
        val v = d[p].toInt()
        val rank = d[p + 1].toInt()
        val off = p + if (v == 1) 8 else 4
        return LongArray(rank) { le(d, off + it * sl, sl) }
    }

    private fun dataspaceCount(d: ByteArray, p: Int): Int {
        if (d[p].toInt() == 2 && d[p + 3].toInt() == 2) return 0 // null dataspace
        var n = 1L
        for (x in dataspaceDims(d, p)) n *= x
        return n.toInt()
    }

    class Datatype(val cls: Int, val size: Int, val bigEndian: Boolean, val signed: Boolean) {
        companion object {
            fun parse(d: ByteArray, p: Int): Datatype {
                val cls = d[p].toInt() and 0x0F
                val bits = d[p + 1].toInt() and 0xFF
                return Datatype(cls, le(d, p + 4, 4).toInt(), bits and 1 != 0, cls == 0 && bits and 8 != 0)
            }
        }

        fun number(b: ByteArray, o: Int): Double {
            val raw = if (bigEndian) be(b, o, size) else le(b, o, size)
            return when (cls) {
                1 -> if (size == 4) Float.fromBits(raw.toInt()).toDouble() else Double.fromBits(raw)
                else -> if (signed && size < 8) {
                    val shift = 64 - size * 8
                    ((raw shl shift) shr shift).toDouble()
                } else if (!signed && size == 8 && raw < 0) raw.toULong().toDouble() else raw.toDouble()
            }
        }

        fun decode(b: ByteArray, o: Int, count: Int): Any? = when (cls) {
            0, 1 -> if (count == 1) number(b, o) else DoubleArray(count) { number(b, o + it * size) }
            3 -> {
                var e = o
                while (e < o + size && e < b.size && b[e].toInt() != 0) e++
                String(b, o, e - o, Charsets.UTF_8).trimEnd()
            }
            else -> null
        }
    }

    // ------------------------------------------------------------------ datasets

    class Data(val dims: LongArray, val type: Datatype, val bytes: ByteArray) {
        val count get() = bytes.size / type.size

        /** Element [i] as an integer (for integer datasets). */
        fun int(i: Int): Int = when (type.size) {
            1 -> if (type.signed) bytes[i].toInt() else bytes[i].toInt() and 0xFF
            2 -> {
                val v = if (type.bigEndian) ((bytes[2 * i].toInt() and 0xFF) shl 8) or (bytes[2 * i + 1].toInt() and 0xFF)
                else ((bytes[2 * i + 1].toInt() and 0xFF) shl 8) or (bytes[2 * i].toInt() and 0xFF)
                if (type.signed) v.toShort().toInt() else v
            }
            else -> type.number(bytes, i * type.size).toInt()
        }

        fun double(i: Int): Double = type.number(bytes, i * type.size)
    }

    fun dataset(path: String): Data {
        val (dims, t, filters, lay) = header(path)
        var n = 1L
        for (d in dims) n *= d
        val out = ByteArray((n * t.size).toInt())
        val lv = lay[0].toInt()
        val sink = { offs: LongArray, cdims: IntArray, data: ByteArray -> place(data, offs, cdims, dims, t.size, out) }
        if (lv == 3) {
            when (lay[1].toInt()) {
                0 -> { val sz = le(lay, 2, 2).toInt(); System.arraycopy(lay, 4, out, 0, minOf(sz, out.size)) }
                1 -> { val addr = le(lay, 2, so); if (addr != UNDEF && out.isNotEmpty()) System.arraycopy(src.read(addr, out.size), 0, out, 0, out.size) }
                2 -> {
                    val nd = lay[2].toInt()
                    val bt = le(lay, 3, so)
                    val cdims = IntArray(nd - 1) { le(lay, 3 + so + 4 * it, 4).toInt() }
                    if (bt != UNDEF) chunks(bt, nd, cdims, dims, t.size, filters, null, sink)
                }
                else -> error("layout class ${lay[1]}")
            }
        } else {
            val nd = lay[1].toInt(); val cls = lay[2].toInt()
            var p = 8
            val addr = if (cls != 0) le(lay, p, so).also { p += so } else UNDEF
            val ld = IntArray(nd) { le(lay, p + 4 * it, 4).toInt() }
            when (cls) {
                1 -> if (addr != UNDEF) System.arraycopy(src.read(addr, out.size), 0, out, 0, out.size)
                2 -> chunks(addr, nd, ld, dims, t.size, filters, null, sink)
                else -> error("layout class $cls")
            }
        }
        return Data(dims, t, out)
    }

    private data class Header(val dims: LongArray, val type: Datatype, val filters: List<Int>, val layout: ByteArray)

    private fun header(path: String): Header {
        val a = find(path) ?: error("$path not found")
        var dims = longArrayOf()
        var type: Datatype? = null
        val filters = ArrayList<Int>()
        var layout: ByteArray? = null
        for (m in messages(a)) when (m.type) {
            0x01 -> dims = dataspaceDims(m.data, 0)
            0x03 -> type = Datatype.parse(m.data, 0)
            0x0B -> filters += filterIds(m.data)
            0x08 -> layout = m.data
        }
        return Header(dims, type ?: error("no datatype"), filters, layout ?: error("no layout"))
    }

    /** Shape and element type of a dataset, without reading it. */
    fun shape(path: String): Pair<LongArray, Datatype> = header(path).let { it.dims to it.type }

    /**
     * Decodes a chunked 2-D dataset one chunk at a time, so a large grid never has to be held
     * whole. Only chunks whose box ([row0], [col0], rows, cols) passes [want] are read; each is
     * handed to [visit] with its offset, its full chunk size and its decoded bytes.
     */
    fun eachChunk(
        path: String,
        want: (row0: Long, col0: Long, rows: Int, cols: Int) -> Boolean,
        visit: (row0: Long, col0: Long, cdims: IntArray, bytes: ByteArray) -> Unit,
    ) {
        val (dims, t, filters, lay) = header(path)
        require(dims.size == 2) { "not a 2-D dataset" }
        val node: Long; val nd: Int; val cdims: IntArray
        if (lay[0].toInt() == 3) {
            require(lay[1].toInt() == 2) { "not chunked" }
            nd = lay[2].toInt(); node = le(lay, 3, so)
            cdims = IntArray(nd - 1) { le(lay, 3 + so + 4 * it, 4).toInt() }
        } else {
            require(lay[2].toInt() == 2) { "not chunked" }
            nd = lay[1].toInt(); node = le(lay, 8, so)
            cdims = IntArray(nd) { le(lay, 8 + so + 4 * it, 4).toInt() }
        }
        if (node == UNDEF) return
        chunks(node, nd, cdims, dims, t.size, filters, { o -> want(o[0], o[1], cdims[0], cdims[1]) }) { o, cd, b -> visit(o[0], o[1], cd, b) }
    }

    private fun filterIds(d: ByteArray): List<Int> {
        val v = d[0].toInt(); val n = d[1].toInt()
        var o = if (v == 1) 8 else 2
        val ids = ArrayList<Int>()
        repeat(n) {
            val fid = le(d, o, 2).toInt()
            val nc: Int
            if (v == 1 || fid >= 256) {
                val nl = le(d, o + 2, 2).toInt(); nc = le(d, o + 6, 2).toInt(); o += 8
                o += if (v == 1) (nl + 7) / 8 * 8 else nl
            } else {
                nc = le(d, o + 4, 2).toInt(); o += 6
            }
            o += 4 * nc
            if (v == 1 && nc % 2 == 1) o += 4
            ids += fid
        }
        return ids
    }

    private class Leaf(val offs: LongArray, val addr: Long, val size: Int, val mask: Int)

    /**
     * Walks a version 1 chunk B-tree and hands each chunk that passes [want] (decoded) to [sink].
     * Level by level, so each level's nodes, and then all the wanted chunks, can be fetched at once.
     */
    private fun chunks(
        node: Long, ndp1: Int, cdims: IntArray, dims: LongArray, es: Int, filters: List<Int>,
        want: ((LongArray) -> Boolean)?, sink: (LongArray, IntArray, ByteArray) -> Unit,
    ) {
        val rank = dims.size
        val keySize = 8 + 8 * ndp1
        val leaves = ArrayList<Leaf>()
        var nodes = listOf(node)
        while (nodes.isNotEmpty()) {
            // A node is a short header plus at most a few KB of keys and child addresses.
            if (nodes.size > 1) src.prefetch(nodes.map { it to 4096 })
            val next = ArrayList<Long>()
            for (n in nodes) {
                val hd = src.read(n, 8 + 2 * so)
                require(String(hd, 0, 4, Charsets.US_ASCII) == "TREE") { "bad chunk B-tree" }
                val level = hd[5].toInt()
                val entries = le(hd, 6, 2).toInt()
                val body = src.read(n + 8 + 2 * so, entries * (keySize + so) + keySize)
                for (i in 0 until entries) {
                    val k = i * (keySize + so)
                    val child = le(body, k + keySize, so)
                    if (level > 0) { next += child; continue }
                    val offs = LongArray(rank) { le(body, k + 8 + 8 * it, 8) }
                    if (want != null && !want(offs)) continue
                    leaves += Leaf(offs, child, le(body, k, 4).toInt(), le(body, k + 4, 4).toInt())
                }
            }
            nodes = next
        }
        src.prefetch(leaves.map { it.addr to it.size })
        val chunkElems = cdims.take(rank).fold(1) { a, b -> a * b }
        fun decode(l: Leaf): ByteArray {
            var data = src.read(l.addr, l.size)
            for ((fi, f) in filters.withIndex().reversed()) {
                if (l.mask and (1 shl fi) != 0) continue
                data = when (f) {
                    1 -> inflate(data, chunkElems * es)
                    2 -> unshuffle(data, es)
                    3 -> data.copyOf(maxOf(0, data.size - 4)) // fletcher32 checksum
                    else -> error("HDF5 filter $f")
                }
            }
            return data
        }
        if (leaves.size < 2) { for (l in leaves) sink(l.offs, cdims, decode(l)); return }
        // Decompress on several cores, a few chunks ahead of the (single-threaded) sink, which keeps
        // memory bounded: radar composite chunks run to megabytes each once inflated.
        val ahead = ArrayDeque<java.util.concurrent.Future<ByteArray>>()
        var next = 0
        fun submit() { while (ahead.size < DECODE_AHEAD && next < leaves.size) { val l = leaves[next++]; ahead += decodePool.submit<ByteArray> { decode(l) } } }
        try {
            for (l in leaves) {
                submit()
                val data = try { ahead.removeFirst().get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                sink(l.offs, cdims, data)
            }
        } finally {
            ahead.forEach { it.cancel(true) }
        }
    }

    /** Copies one chunk (row-major, full chunk size) into the dataset buffer, clipping edges. */
    private fun place(chunk: ByteArray, offs: LongArray, cdims: IntArray, dims: LongArray, es: Int, out: ByteArray) {
        val rank = dims.size
        if (rank == 1) {
            val start = (offs[0] * es).toInt()
            val n = minOf(chunk.size, out.size - start)
            if (n > 0) System.arraycopy(chunk, 0, out, start, n)
            return
        }
        // Treat everything after the first dimension as one row of the inner dimensions (2-D is what ODIM uses).
        require(rank == 2) { "rank $rank dataset" }
        val rows = minOf(cdims[0].toLong(), dims[0] - offs[0]).toInt()
        val cols = minOf(cdims[1].toLong(), dims[1] - offs[1]).toInt()
        for (r in 0 until rows) {
            val src = r * cdims[1] * es
            val dst = (((offs[0] + r) * dims[1] + offs[1]) * es).toInt()
            if (src + cols * es <= chunk.size) System.arraycopy(chunk, src, out, dst, cols * es)
        }
    }

    private fun inflate(d: ByteArray, expect: Int): ByteArray {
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

    private fun unshuffle(d: ByteArray, es: Int): ByteArray {
        if (es <= 1) return d
        val m = d.size / es
        val o = ByteArray(d.size)
        for (i in 0 until m) for (j in 0 until es) o[i * es + j] = d[j * m + i]
        return o
    }

    companion object {
        private const val UNDEF = -1L
        /** Chunks decompressed ahead of the one being used. */
        private const val DECODE_AHEAD = 4
        private val decodePool: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newFixedThreadPool(
            maxOf(2, minOf(4, Runtime.getRuntime().availableProcessors() - 1)),
        ) { r -> Thread(r, "hdf5-decode").apply { isDaemon = true } }

        fun le(b: ByteArray, o: Int, n: Int): Long {
            var v = 0L
            for (i in n - 1 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
            return v
        }

        fun be(b: ByteArray, o: Int, n: Int): Long {
            var v = 0L
            for (i in 0 until n) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
            return v
        }
    }
}
