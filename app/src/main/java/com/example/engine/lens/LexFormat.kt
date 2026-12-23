package com.example.engine.lens

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Direct port of com.glass.keyboard.lex.LexReader, LexBuilder, and LexPack from LexFormat.kt.
 * Uses this app's [Norm] port so prebuilt and on-device built lexicons are byte-for-byte compatible.
 */
class LexReader(buf: ByteBuffer) {
    private val b: ByteBuffer = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    private val h = IntArray(HEADER_INTS) { b.getInt(it * 4) }

    init {
        require(h[0] == MAGIC && h[1] == VERSION) { "not a lexicon file (or an older version)" }
    }

    val size = h[2]
    val normCount = h[3]
    private val lowCount = h[4]
    private val prefCount = h[5]
    private val bcCount = h[6]
    private val tcCount = h[8]

    private fun ints(sec: Int, n: Int): IntBuffer = slice(h[16 + sec], n * 4).asIntBuffer()
    private fun chars(sec: Int, n: Int): ByteBuffer = slice(h[16 + sec], n)
    private val alpha = CharArray(256).also { a ->
        val c = slice(h[16 + S_ALPHABET], 512).asCharBuffer()
        for (k in 0 until 256) a[k] = c.get(k)
    }
    private val code = IntArray(65536) { -1 }.also { m ->
        for (k in 255 downTo 1) if (alpha[k] != '\u0000') m[alpha[k].code] = k
    }
    private fun ch(buf: ByteBuffer, at: Int): Int = buf.get(at).toInt() and 0xff
    private fun key(c: Char): Int = code[c.code].let { if (it >= 0) it else 256 + c.code }
    private fun bytes(sec: Int, n: Int): ByteBuffer = slice(h[16 + sec], n)
    private fun slice(at: Int, len: Int): ByteBuffer {
        val d = b.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        d.position(at)
        d.limit(at + len)
        return d.slice().order(ByteOrder.LITTLE_ENDIAN)
    }

    private val wordOff = ints(S_WORD_OFF, size + 1)
    private val wordChars = chars(S_WORD_CHARS, wordOff.get(size))
    private val freqB = bytes(S_FREQ, size)
    private val tierB = bytes(S_TIER, size)
    private val normU = ints(S_NORM_U, size)
    private val normOff = ints(S_NORM_OFF, normCount + 1)
    private val normChars = chars(S_NORM_CHARS, normOff.get(normCount))
    private val grpStart = ints(S_GRP_START, normCount + 1)
    private val grpIdx = ints(S_GRP_IDX, size)
    private val lowIdx = ints(S_LOW_IDX, lowCount)
    private val prefOff = ints(S_PREF_OFF, prefCount + 1)
    private val prefChars = chars(S_PREF_CHARS, prefOff.get(prefCount))
    private val topStart = ints(S_TOP_START, prefCount + 1)
    private val topIdx = ints(S_TOP_IDX, topStart.get(prefCount))
    private val bcU = ints(S_BC_U, bcCount)
    private val bcStart = ints(S_BC_START, bcCount + 1)
    private val bfIdx = ints(S_BF_IDX, bcStart.get(bcCount))
    private val bfVal = bytes(S_BF_VAL, bcStart.get(bcCount))
    private val tcU1 = ints(S_TC_U1, tcCount)
    private val tcU2 = ints(S_TC_U2, tcCount)
    private val tcStart = ints(S_TC_START, tcCount + 1)
    private val tfIdx = ints(S_TF_IDX, tcStart.get(tcCount))
    private val tfVal = bytes(S_TF_VAL, tcStart.get(tcCount))

    val pairCount get() = bcStart.get(bcCount)
    val tripleCount get() = tcStart.get(tcCount)

    fun word(i: Int): String {
        val a = wordOff.get(i)
        val e = wordOff.get(i + 1)
        return String(CharArray(e - a) { alpha[ch(wordChars, a + it)] })
    }

    fun wordLength(i: Int) = wordOff.get(i + 1) - wordOff.get(i)
    fun freq(i: Int) = freqB.get(i).toInt() and 0xff
    fun tier(i: Int) = tierB.get(i).toInt()
    fun normOf(i: Int) = normU.get(i)
    fun normLength(u: Int) = normOff.get(u + 1) - normOff.get(u)
    fun norm(u: Int): String {
        val a = normOff.get(u)
        val e = normOff.get(u + 1)
        return String(CharArray(e - a) { alpha[ch(normChars, a + it)] })
    }

    fun group(u: Int): IntArray {
        val a = grpStart.get(u)
        val e = grpStart.get(u + 1)
        return IntArray(e - a) { grpIdx.get(a + it) }
    }

    fun groupSize(u: Int) = grpStart.get(u + 1) - grpStart.get(u)
    fun groupFirst(u: Int) = grpIdx.get(grpStart.get(u))
    fun wordsIn(lo: Int, hi: Int) = grpStart.get(hi) - grpStart.get(lo)

    private fun cmpNorm(u: Int, p: CharSequence): Int {
        val a = normOff.get(u)
        val n = normOff.get(u + 1) - a
        val m = minOf(n, p.length)
        for (k in 0 until m) {
            val c = ch(normChars, a + k)
            val d = key(p[k])
            if (c != d) return c - d
        }
        return n - p.length
    }

    fun lowerBound(p: CharSequence): Int {
        var lo = 0
        var hi = normCount
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (cmpNorm(m, p) < 0) lo = m + 1 else hi = m
        }
        return lo
    }

    fun prefixRange(p: String): IntArray {
        val lo = lowerBound(p)
        var a = lo
        var b = normCount
        while (a < b) {
            val m = (a + b) ushr 1
            if (startsWith(m, p)) a = m + 1 else b = m
        }
        return intArrayOf(lo, a)
    }

    fun startsWith(u: Int, p: CharSequence): Boolean {
        val a = normOff.get(u)
        if (normOff.get(u + 1) - a < p.length) return false
        for (k in p.indices) if (ch(normChars, a + k) != key(p[k])) return false
        return true
    }

    fun find(n: CharSequence): Int {
        val u = lowerBound(n)
        return if (u < normCount && cmpNorm(u, n) == 0) u else -1
    }

    private fun cmpLow(i: Int, w: CharSequence): Int {
        val a = wordOff.get(i)
        val n = wordOff.get(i + 1) - a
        val m = minOf(n, w.length)
        for (k in 0 until m) {
            val c = key(Character.toLowerCase(alpha[ch(wordChars, a + k)]))
            val d = key(w[k])
            if (c != d) return c - d
        }
        return n - w.length
    }

    fun exact(lower: String): Int {
        var lo = 0
        var hi = lowCount
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (cmpLow(lowIdx.get(m), lower) < 0) lo = m + 1 else hi = m
        }
        return if (lo < lowCount && cmpLow(lowIdx.get(lo), lower) == 0) lowIdx.get(lo) else -1
    }

    fun prefixTop(p: String): IntArray? {
        var lo = 0
        var hi = prefCount
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            val a = prefOff.get(m)
            val n = prefOff.get(m + 1) - a
            var c = 0
            val k = minOf(n, p.length)
            var j = 0
            while (j < k && c == 0) {
                c = ch(prefChars, a + j) - key(p[j])
                j++
            }
            if (c == 0) c = n - p.length
            if (c < 0) lo = m + 1 else if (c > 0) hi = m else {
                val s = topStart.get(m)
                val e = topStart.get(m + 1)
                return IntArray(e - s) { topIdx.get(s + it) }
            }
        }
        return null
    }

    fun pairs(u: Int, out: (Int, Int) -> Unit) {
        var lo = 0
        var hi = bcCount
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (bcU.get(m) < u) lo = m + 1 else hi = m
        }
        if (lo >= bcCount || bcU.get(lo) != u) return
        for (k in bcStart.get(lo) until bcStart.get(lo + 1)) {
            out(bfIdx.get(k), bfVal.get(k).toInt() and 0xff)
        }
    }

    fun triples(u1: Int, u2: Int, out: (Int, Int) -> Unit) {
        var lo = 0
        var hi = tcCount
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            val c = tcU1.get(m).compareTo(u1).let { if (it != 0) it else tcU2.get(m).compareTo(u2) }
            if (c < 0) lo = m + 1 else hi = m
        }
        if (lo >= tcCount || tcU1.get(lo) != u1 || tcU2.get(lo) != u2) return
        for (k in tcStart.get(lo) until tcStart.get(lo + 1)) {
            out(tfIdx.get(k), tfVal.get(k).toInt() and 0xff)
        }
    }

    companion object {
        const val MAGIC = 0x31584c47 // "GLX1"
        const val VERSION = 2
        const val HEADER_INTS = 48
        const val BIG_PREFIX = 3000
        const val TOP_PER_PREFIX = 80

        internal const val S_WORD_OFF = 0
        internal const val S_WORD_CHARS = 1
        internal const val S_FREQ = 2
        internal const val S_TIER = 3
        internal const val S_NORM_U = 4
        internal const val S_NORM_OFF = 5
        internal const val S_NORM_CHARS = 6
        internal const val S_GRP_START = 7
        internal const val S_GRP_IDX = 8
        internal const val S_LOW_IDX = 9
        internal const val S_PREF_OFF = 10
        internal const val S_PREF_CHARS = 11
        internal const val S_TOP_START = 12
        internal const val S_TOP_IDX = 13
        internal const val S_BC_U = 14
        internal const val S_BC_START = 15
        internal const val S_BF_IDX = 16
        internal const val S_BF_VAL = 17
        internal const val S_TC_U1 = 18
        internal const val S_TC_U2 = 19
        internal const val S_TC_START = 20
        internal const val S_TF_IDX = 21
        internal const val S_TF_VAL = 22
        internal const val S_ALPHABET = 23
        internal const val SECTIONS = 24

        fun wordCount(input: InputStream): Int {
            val h = ByteArray(12)
            var n = 0
            while (n < 12) {
                val r = input.read(h, n, 12 - n)
                if (r < 0) break
                n += r
            }
            val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
            require(n == 12 && bb.getInt(0) == MAGIC) { "not a lexicon file" }
            return bb.getInt(8)
        }

        fun map(f: File): LexReader = RandomAccessFile(f, "r").use { r ->
            LexReader(r.channel.map(FileChannel.MapMode.READ_ONLY, 0, r.length()))
        }
    }
}

class LexBuilder(private val lang: String) {
    class Entry(val word: String, val freq: Int, val tier: Int = 0)

    private val entries = ArrayList<Entry>()
    private val pairs = ArrayList<Triple<String, String, Int>>()
    private val triples = ArrayList<Pair<Triple<String, String, String>, Int>>()

    fun word(w: String, freq: Int, tier: Int = 0) = apply { entries += Entry(w, freq, tier) }
    fun pair(prev: String, next: String, strength: Int) = apply { pairs += Triple(prev, next, strength) }
    fun triple(prev2: String, prev: String, next: String, strength: Int) = apply {
        triples += Triple(prev2, prev, next) to strength
    }

    fun build(): ByteArray {
        val seen = HashSet<String>()
        val list = entries.filter { it.word.isNotEmpty() && seen.add(it.word) }.withIndex()
            .sortedWith(compareByDescending<IndexedValue<Entry>> { it.value.freq }.thenBy { it.index })
            .map { it.value }
        val n = list.size
        val words = Array(n) { list[it].word }
        val index = HashMap<String, Int>(n * 2).also { m -> words.forEachIndexed { i, w -> m[w] = i } }

        val norms = Array(n) { Norm.of(lang, words[it]) }
        fun lowKey(s: String) = String(CharArray(s.length) { Character.toLowerCase(s[it]) })
        val letters = sortedSetOf<Char>().also { set ->
            for (i in 0 until n) {
                set.addAll(words[i].asIterable())
                set.addAll(lowKey(words[i]).asIterable())
                set.addAll(norms[i].asIterable())
            }
        }
        require(letters.size <= 255) { "$lang: ${letters.size} different letters, at most 255 fit" }
        val alpha = CharArray(256)
        letters.forEachIndexed { k, c -> alpha[k + 1] = c }
        val code = HashMap<Char, Int>().also { m -> letters.forEachIndexed { k, c -> m[c] = k + 1 } }
        val uniq = norms.toSortedSet().toTypedArray()
        val uOf = HashMap<String, Int>(uniq.size * 2).also { m -> uniq.forEachIndexed { u, s -> m[s] = u } }
        val normU = IntArray(n) { uOf[norms[it]]!! }
        val groups = Array(uniq.size) { ArrayList<Int>(1) }
        for (i in 0 until n) groups[normU[i]] += i
        val grpStart = IntArray(uniq.size + 1)
        for (u in uniq.indices) grpStart[u + 1] = grpStart[u] + groups[u].size

        val lows = Array(n) { lowKey(words[it]) }
        val lowOrder = (0 until n).sortedWith(compareBy<Int> { lows[it] }.thenBy { it })
        val lowIdx = lowOrder.filterIndexed { k, i -> k == 0 || lows[lowOrder[k - 1]] != lows[i] }

        val prefTop = sortedMapOf<String, IntArray>()
        val counts = HashMap<String, Int>()
        for (u in uniq.indices) {
            for (l in 1..minOf(4, uniq[u].length)) {
                counts.merge(uniq[u].substring(0, l), groups[u].size, Int::plus)
            }
        }
        for ((p, c) in counts) if (c > LexReader.BIG_PREFIX) {
            val lo = uniq.binarySearch(p).let { if (it < 0) -it - 1 else it }
            var hi = lo
            while (hi < uniq.size && uniq[hi].startsWith(p)) hi++
            val all = ArrayList<Int>(c)
            for (u in lo until hi) all.addAll(groups[u])
            all.sort()
            prefTop[p] = all.take(LexReader.TOP_PER_PREFIX).toIntArray()
        }

        val pm = HashMap<Int, HashMap<Int, Int>>()
        for ((a, w, s) in pairs) {
            val u = if (a == "^") -1 else uOf[Norm.of(lang, a)] ?: continue
            val i = index[w] ?: continue
            pm.getOrPut(u) { HashMap() }.merge(i, s.coerceIn(1, 255)) { x, y -> maxOf(x, y) }
        }
        val tm = HashMap<Long, HashMap<Int, Int>>()
        for ((k, s) in triples) {
            val u1 = uOf[Norm.of(lang, k.first)] ?: continue
            val u2 = uOf[Norm.of(lang, k.second)] ?: continue
            val i = index[k.third] ?: continue
            tm.getOrPut((u1.toLong() shl 32) or u2.toLong()) { HashMap() }
                .merge(i, s.coerceIn(1, 255)) { x, y -> maxOf(x, y) }
        }
        fun ordered(m: Map<Int, Int>) =
            m.entries.sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { it.key })
        val bcKeys = pm.keys.sorted()
        val tcKeys = tm.keys.sorted()

        val w = Out()
        val sec = IntArray(LexReader.SECTIONS)
        w.ints(IntArray(LexReader.HEADER_INTS))
        fun start(s: Int) {
            w.align()
            sec[s] = w.size
        }

        start(LexReader.S_WORD_OFF); var off = 0; w.int(0); for (x in words) { off += x.length; w.int(off) }
        start(LexReader.S_ALPHABET); w.chars(String(alpha))
        fun lettersOut(x: String) { for (c in x) w.byte(code[c]!!) }
        start(LexReader.S_WORD_CHARS); for (x in words) lettersOut(x)
        start(LexReader.S_FREQ); for (e in list) w.byte(e.freq.coerceIn(0, 255))
        start(LexReader.S_TIER); for (e in list) w.byte(e.tier)
        start(LexReader.S_NORM_U); w.ints(normU)
        start(LexReader.S_NORM_OFF); off = 0; w.int(0); for (x in uniq) { off += x.length; w.int(off) }
        start(LexReader.S_NORM_CHARS); for (x in uniq) lettersOut(x)
        start(LexReader.S_GRP_START); w.ints(grpStart)
        start(LexReader.S_GRP_IDX); for (g in groups) for (i in g) w.int(i)
        start(LexReader.S_LOW_IDX); for (i in lowIdx) w.int(i)
        start(LexReader.S_PREF_OFF); off = 0; w.int(0); for (p in prefTop.keys) { off += p.length; w.int(off) }
        start(LexReader.S_PREF_CHARS); for (p in prefTop.keys) lettersOut(p)
        start(LexReader.S_TOP_START); off = 0; w.int(0); for (t in prefTop.values) { off += t.size; w.int(off) }
        start(LexReader.S_TOP_IDX); for (t in prefTop.values) w.ints(t)
        start(LexReader.S_BC_U); for (u in bcKeys) w.int(u)
        start(LexReader.S_BC_START); off = 0; w.int(0); for (u in bcKeys) { off += pm[u]!!.size; w.int(off) }
        start(LexReader.S_BF_IDX); for (u in bcKeys) for (e in ordered(pm[u]!!)) w.int(e.key)
        start(LexReader.S_BF_VAL); for (u in bcKeys) for (e in ordered(pm[u]!!)) w.byte(e.value)
        start(LexReader.S_TC_U1); for (k in tcKeys) w.int((k shr 32).toInt())
        start(LexReader.S_TC_U2); for (k in tcKeys) w.int(k.toInt())
        start(LexReader.S_TC_START); off = 0; w.int(0); for (k in tcKeys) { off += tm[k]!!.size; w.int(off) }
        start(LexReader.S_TF_IDX); for (k in tcKeys) for (e in ordered(tm[k]!!)) w.int(e.key)
        start(LexReader.S_TF_VAL); for (k in tcKeys) for (e in ordered(tm[k]!!)) w.byte(e.value)
        w.align()

        val head = IntArray(LexReader.HEADER_INTS)
        head[10] = w.size
        head[0] = LexReader.MAGIC
        head[1] = LexReader.VERSION
        head[2] = n
        head[3] = uniq.size
        head[4] = lowIdx.size
        head[5] = prefTop.size
        head[6] = bcKeys.size
        head[7] = pm.values.sumOf { it.size }
        head[8] = tcKeys.size
        head[9] = tm.values.sumOf { it.size }
        for (s in 0 until LexReader.SECTIONS) head[16 + s] = sec[s]
        return w.bytes().also { out ->
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).let { bb ->
                head.forEachIndexed { k, v -> bb.putInt(k * 4, v) }
            }
        }
    }

    private class Out {
        private var a = ByteArray(1 shl 16)
        var size = 0; private set
        private fun room(k: Int) { if (size + k > a.size) a = a.copyOf(maxOf(a.size * 2, size + k)) }
        fun byte(v: Int) { room(1); a[size++] = v.toByte() }
        fun int(v: Int) {
            room(4)
            a[size++] = v.toByte()
            a[size++] = (v shr 8).toByte()
            a[size++] = (v shr 16).toByte()
            a[size++] = (v shr 24).toByte()
        }
        fun ints(v: IntArray) { for (x in v) int(x) }
        fun chars(s: String) {
            room(s.length * 2)
            for (c in s) {
                a[size++] = c.code.toByte()
                a[size++] = (c.code shr 8).toByte()
            }
        }
        fun align() { while (size % 4 != 0) byte(0) }
        fun bytes() = a.copyOf(size)
    }

    companion object {
        fun fromText(lang: String, words: Sequence<String>, ngrams: Sequence<String> = emptySequence()): LexBuilder {
            val b = LexBuilder(lang)
            for (l in words) {
                val p = l.split('\t')
                if (p.size < 2 || p[0].isEmpty()) continue
                b.word(p[0], p[1].trim().toIntOrNull() ?: 1, if (p.getOrNull(2)?.trim() == "B") 1 else 0)
            }
            for (l in ngrams) {
                val p = l.split('\t')
                when (p.size) {
                    3 -> b.pair(p[0], p[1], p[2].trim().toIntOrNull() ?: 1)
                    4 -> b.triple(p[0], p[1], p[2], p[3].trim().toIntOrNull() ?: 1)
                }
            }
            return b
        }
    }
}

object LexPack {
    private val DELTA = intArrayOf(
        LexReader.S_WORD_OFF, LexReader.S_NORM_OFF, LexReader.S_GRP_START, LexReader.S_PREF_OFF,
        LexReader.S_TOP_START, LexReader.S_BC_U, LexReader.S_BC_START, LexReader.S_TC_U1, LexReader.S_TC_START
    )

    private class Layout(head: ByteBuffer) {
        val h = IntArray(LexReader.HEADER_INTS) { head.getInt(it * 4) }
        init {
            require(h[0] == LexReader.MAGIC && h[1] == LexReader.VERSION) {
                "not a lexicon file (or an older version)"
            }
        }
        val total = h[10]
        val starts = IntArray(LexReader.SECTIONS) { h[16 + it] }
        fun end(s: Int): Int = starts[s] + 4 * when (s) {
            LexReader.S_WORD_OFF -> h[2] + 1
            LexReader.S_GRP_IDX -> h[2]
            LexReader.S_NORM_OFF, LexReader.S_GRP_START -> h[3] + 1
            LexReader.S_PREF_OFF, LexReader.S_TOP_START -> h[5] + 1
            LexReader.S_BC_U -> h[6]
            LexReader.S_BC_START -> h[6] + 1
            LexReader.S_TC_U1 -> h[8]
            LexReader.S_TC_START -> h[8] + 1
            else -> error("section $s")
        }
        val skipFrom = starts[LexReader.S_GRP_IDX]
        val skipTo = end(LexReader.S_GRP_IDX)
    }

    private fun delta(b: ByteBuffer, from: Int, to: Int, undo: Boolean) {
        val n = (to - from) / 4
        if (undo) for (k in 1 until n) b.putInt(from + k * 4, b.getInt(from + k * 4) + b.getInt(from + (k - 1) * 4))
        else for (k in n - 1 downTo 1) b.putInt(from + k * 4, b.getInt(from + k * 4) - b.getInt(from + (k - 1) * 4))
    }

    fun pack(file: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(file.copyOf()).order(ByteOrder.LITTLE_ENDIAN)
        val l = Layout(b)
        for (s in DELTA) delta(b, l.starts[s], l.end(s), false)
        val a = b.array()
        return a.copyOfRange(0, l.skipFrom) + a.copyOfRange(l.skipTo, l.total)
    }

    fun unpack(input: InputStream, out: File) {
        val head = ByteArray(LexReader.HEADER_INTS * 4)
        readFully(input, head, 0, head.size)
        val l = Layout(ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN))
        RandomAccessFile(out, "rw").use { f ->
            f.setLength(l.total.toLong())
            val m: MappedByteBuffer = f.channel.map(FileChannel.MapMode.READ_WRITE, 0, l.total.toLong())
            m.order(ByteOrder.LITTLE_ENDIAN)
            m.put(head)
            val buf = ByteArray(1 shl 16)
            fun copy(to: Int) {
                while (m.position() < to) {
                    val k = minOf(buf.size, to - m.position())
                    readFully(input, buf, 0, k)
                    m.put(buf, 0, k)
                }
            }
            copy(l.skipFrom)
            m.position(l.skipTo)
            copy(l.total)
            for (s in DELTA) delta(m, l.starts[s], l.end(s), true)
            val n = l.h[2]
            val normU = l.starts[LexReader.S_NORM_U]
            val grpStart = l.starts[LexReader.S_GRP_START]
            val fill = IntArray(l.h[3]) { m.getInt(grpStart + it * 4) }
            for (i in 0 until n) {
                val u = m.getInt(normU + i * 4)
                m.putInt(l.skipFrom + fill[u]++ * 4, i)
            }
            m.force()
        }
    }

    private fun readFully(i: InputStream, b: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = i.read(b, off + n, len - n)
            if (r < 0) error("lexicon file cut short")
            n += r
        }
    }
}
