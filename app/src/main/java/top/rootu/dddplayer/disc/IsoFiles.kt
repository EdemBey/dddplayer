package top.rootu.dddplayer.disc

import java.io.IOException
import java.util.Arrays

private const val BLOCK = 2048

private fun u16le(b: ByteArray, o: Int): Int =
    (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)

private fun u32le(b: ByteArray, o: Int): Long =
    (b[o].toLong() and 0xff) or
        ((b[o + 1].toLong() and 0xff) shl 8) or
        ((b[o + 2].toLong() and 0xff) shl 16) or
        ((b[o + 3].toLong() and 0xff) shl 24)

private fun u64le(b: ByteArray, o: Int): Long {
    val lo = u32le(b, o)
    val hi = u32le(b, o + 4)
    if (hi < 0 || hi > 0x7fffffffL) return -1
    return (hi shl 32) or lo
}

private fun ascii(b: ByteArray, o: Int, len: Int): String =
    String(b, o, len, Charsets.ISO_8859_1).trimEnd('\u0000')

private interface ByteSource {
    val size: Long
    /** Reads up to [length] bytes, fills 0 on short data, never returns -1. */
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

private class ImageSource(val image: DiscBytes) : ByteSource {
    override val size: Long = image.size

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (position < 0 || length <= 0 || position >= size) return 0
        val want = minOf(length.toLong(), size - position).toInt()
        var done = 0
        while (done < want) {
            val n = image.read(position + done, buffer, offset + done, want - done)
            if (n <= 0) throw IOException("The image ends too early")
            done += n
        }
        return done
    }
}

private class SliceSource(
    private val base: ByteSource,
    private val baseOffset: Long,
    override val size: Long
) : ByteSource {
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (position < 0 || length <= 0 || position >= size) return 0
        val want = minOf(length.toLong(), size - position).toInt()
        return base.read(baseOffset + position, buffer, offset, want)
    }
}

private sealed class Span(val start: Long, val length: Long) {
    /** How many bytes from the start are there: an image may be cut short. */
    abstract val available: Long
    abstract fun readInto(offset: Long, dst: ByteArray, dstOff: Int, len: Int)
}

private class SourceSpan(
    start: Long,
    length: Long,
    private val source: ByteSource,
    private val sourceOffset: Long
) : Span(start, length) {
    override val available: Long get() = (source.size - sourceOffset).coerceIn(0L, length)

    override fun readInto(offset: Long, dst: ByteArray, dstOff: Int, len: Int) {
        if (len <= 0 || offset < 0 || offset >= length) return
        val n = minOf(len.toLong(), length - offset).toInt()
        if (sourceOffset + offset < 0) return
        source.read(sourceOffset + offset, dst, dstOff, n)
    }
}

private class MemorySpan(
    start: Long,
    length: Long,
    private val data: ByteArray,
    private val dataOffset: Int
) : Span(start, length) {
    override val available: Long get() = (data.size - dataOffset).toLong().coerceIn(0L, length)

    override fun readInto(offset: Long, dst: ByteArray, dstOff: Int, len: Int) {
        if (len <= 0 || offset < 0 || offset >= length) return
        val n = minOf(len.toLong(), length - offset).toInt()
        val from = dataOffset + offset.toInt()
        if (from < 0 || from + n > data.size) return
        System.arraycopy(data, from, dst, dstOff, n)
    }
}

private class ExtentList(override val size: Long, spans: List<Span>) : ByteSource {
    private val spans: List<Span> = spans.sortedBy { it.start }

    /** The size without what a cut image has lost. The end of a film is read first, for its duration, and must be there. */
    val availableSize: Long
        get() = this.spans.firstOrNull { it.available < it.length }?.let { minOf(size, it.start + it.available) } ?: size

    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (position < 0 || length <= 0 || position >= size) return 0
        val total = minOf(length.toLong(), size - position).toInt()
        Arrays.fill(buffer, offset, offset + total, 0)
        var index = lowerBound(position)
        var filePos = position
        var remaining = total
        var outPos = offset
        while (remaining > 0 && index < spans.size) {
            val span = spans[index]
            if (span.start >= filePos + remaining) break
            val spanEnd = span.start + span.length
            if (spanEnd <= filePos) {
                index++
                continue
            }
            val from = maxOf(filePos, span.start)
            val to = minOf(filePos + remaining, spanEnd)
            val count = (to - from).toInt()
            if (count > 0) {
                span.readInto(from - span.start, buffer, outPos + (from - filePos).toInt(), count)
            }
            index++
        }
        return total
    }

    private fun lowerBound(position: Long): Int {
        var lo = 0
        var hi = spans.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val s = spans[mid]
            if (s.start + s.length <= position) lo = mid + 1 else hi = mid
        }
        return lo
    }
}

private interface Fs {
    fun list(path: String): List<DiscEntry>?
    fun open(path: String): ExtentList?
}

private data class IcbKey(val part: Int, val block: Long)

private class UdfFs(
    private val sources: List<ByteSource?>,
    private val rootKey: IcbKey,
    private val blockSize: Int
) : Fs {
    private val feCache = HashMap<IcbKey, Fe?>()
    private val dirCache = HashMap<IcbKey, List<DirEntry>>()

    private class DirEntry(val entry: DiscEntry, val key: IcbKey)

    private class Fe(val infoLength: Long, val fileType: Int, val data: ExtentList) {
        val isDirectory: Boolean get() = fileType == 4
    }

    private class AdChunk(
        val data: ByteArray,
        val start: Int,
        val end: Int,
        val source: ByteSource
    )

    private fun source(key: IcbKey): ByteSource? = sources.getOrNull(key.part)

    private fun readFeRaw(src: ByteSource, block: Long): ByteArray? {
        val offset = block * blockSize
        if (offset < 0 || offset >= src.size) return null
        val firstLen = minOf(blockSize.toLong(), src.size - offset).toInt()
        val first = ByteArray(firstLen)
        if (src.read(offset, first, 0, firstLen) < firstLen || firstLen < 16) return null
        val tag = u16le(first, 0)
        if (tag == 259) return first // indirect entry, resolved by caller
        if (tag != 261 && tag != 266) return null
        val efe = tag == 266
        val header = if (efe) 216 else 176
        val leaOff = if (efe) 208 else 168
        val ladOff = if (efe) 212 else 172
        if (firstLen < header) return null
        val lea = u32le(first, leaOff)
        val lad = u32le(first, ladOff)
        if (lea < 0 || lad < 0 || lea > 1024 * 1024 || lad > 1024 * 1024) return null
        val total = header.toLong() + lea + lad
        if (total > 64 * 1024) return null
        if (total <= firstLen) return first
        val full = ByteArray(total.toInt())
        System.arraycopy(first, 0, full, 0, firstLen)
        val need = total.toInt() - firstLen
        if (src.read(offset + firstLen, full, firstLen, need) < need) return null
        return full
    }

    private fun rememberNull(key: IcbKey): Fe? {
        feCache[key] = null
        return null
    }

    private fun readFe(key: IcbKey, depth: Int = 0): Fe? {
        if (depth > 4) return null
        if (feCache.containsKey(key)) return feCache[key]
        val src = source(key) ?: return rememberNull(key)
        val raw = readFeRaw(src, key.block) ?: return rememberNull(key)
        val tag = u16le(raw, 0)
        if (tag == 259) {
            if (raw.size < 52) return rememberNull(key)
            val block = u32le(raw, 40)
            val part = u16le(raw, 44)
            val next = IcbKey(part, block)
            if (next == key) return rememberNull(key)
            val fe = readFe(next, depth + 1)
            feCache[key] = fe
            return fe
        }
        val efe = tag == 266
        val header = if (efe) 216 else 176
        val leaOff = if (efe) 208 else 168
        val ladOff = if (efe) 212 else 172
        val infoLength = u64le(raw, 56)
        if (infoLength < 0) return rememberNull(key)
        val fileType = raw[27].toInt() and 0xff
        val flags = u16le(raw, 34)
        val allocType = flags and 7
        val lea = u32le(raw, leaOff).toInt()
        val lad = u32le(raw, ladOff).toInt()
        val adPos = header + lea
        val adEnd = adPos + lad
        if (adPos < 0 || adEnd < adPos || adEnd > raw.size) {
            return rememberNull(key)
        }
        val defaultSrc = src
        val spans = parseAllocation(
            raw, adPos, adEnd, allocType, defaultSrc, infoLength, key.part
        )
        if (spans == null) return rememberNull(key)
        val fe = Fe(infoLength, fileType, ExtentList(infoLength, spans))
        feCache[key] = fe
        return fe
    }

    private fun resolveRef(ref: Int): ByteSource? = sources.getOrNull(ref)

    private fun parseAllocation(
        raw: ByteArray,
        adPos: Int,
        adEnd: Int,
        allocType: Int,
        defaultSrc: ByteSource,
        infoLength: Long,
        defaultPart: Int
    ): List<Span>? {
        if (allocType == 3) {
            val avail = minOf((adEnd - adPos).toLong(), infoLength)
            if (avail <= 0) return emptyList()
            val copy = raw.copyOfRange(adPos, adPos + avail.toInt())
            return listOf(MemorySpan(0, avail, copy, 0))
        }
        if (allocType !in 0..2) return null
        val step = when (allocType) {
            0 -> 8
            1 -> 16
            else -> 20
        }
        val spans = ArrayList<Span>()
        val pending = ArrayDeque<AdChunk>()
        pending.addLast(AdChunk(raw, adPos, adEnd, defaultSrc))
        val visited = HashSet<Pair<Int, Long>>()
        var filePos = 0L
        var follows = 0
        var totalAedBytes = 0
        var descriptors = 0
        while (pending.isNotEmpty() && filePos < infoLength) {
            val chunk = pending.removeFirst()
            var p = chunk.start
            while (p + step <= chunk.end && filePos < infoLength) {
                if (++descriptors > 500_000) return null
                val rawLen: Long
                val flags: Int
                val block: Long
                val partRef: Int?
                val len: Long
                when (allocType) {
                    0 -> {
                        rawLen = u32le(chunk.data, p)
                        flags = (rawLen ushr 30).toInt()
                        len = rawLen and 0x3fffffffL
                        block = u32le(chunk.data, p + 4)
                        partRef = null
                    }
                    1 -> {
                        rawLen = u32le(chunk.data, p)
                        flags = (rawLen ushr 30).toInt()
                        len = rawLen and 0x3fffffffL
                        block = u32le(chunk.data, p + 4)
                        partRef = u16le(chunk.data, p + 8)
                    }
                    else -> {
                        rawLen = u32le(chunk.data, p)
                        flags = (rawLen ushr 30).toInt()
                        val recorded = u32le(chunk.data, p + 4)
                        val info = u32le(chunk.data, p + 8)
                        len = if (info > 0) info else if (recorded > 0) recorded else rawLen and 0x3fffffffL
                        block = u32le(chunk.data, p + 12)
                        partRef = u16le(chunk.data, p + 16)
                    }
                }
                p += step
                if (flags == 3) {
                    if (++follows > 1024) return null
                    val aedSrc = if (allocType == 0) {
                        chunk.source
                    } else {
                        resolveRef(partRef ?: defaultPart) ?: return null
                    }
                    val aedKey = aedSrc.hashCode() to block
                    if (!visited.add(aedKey)) return null
                    val offset = block * blockSize
                    if (offset < 0 || offset + 24 > aedSrc.size) return null
                    val head = ByteArray(24)
                    if (aedSrc.read(offset, head, 0, 24) < 24) return null
                    if (u16le(head, 0) != 258) return null
                    val aedLen = u32le(head, 20)
                    if (aedLen <= 0 || aedLen > 8L * 1024 * 1024) return null
                    totalAedBytes += aedLen.toInt()
                    if (totalAedBytes > 32 * 1024 * 1024) return null
                    val totalLen = 24 + aedLen.toInt()
                    if (offset + totalLen > aedSrc.size) return null
                    val aed = ByteArray(totalLen)
                    if (aedSrc.read(offset, aed, 0, totalLen) < totalLen) return null
                    pending.addLast(AdChunk(aed, 24, totalLen, aedSrc))
                    break
                }
                if (len <= 0) continue
                if (flags == 0) {
                    val targetSrc = if (allocType == 0) {
                        chunk.source
                    } else {
                        resolveRef(partRef ?: defaultPart) ?: defaultSrc
                    }
                    val take = minOf(len, infoLength - filePos)
                    if (take > 0) {
                        val sourceOffset = block * blockSize
                        if (sourceOffset >= 0) {
                            spans.add(SourceSpan(filePos, take, targetSrc, sourceOffset))
                        }
                        filePos += take
                    }
                } else {
                    filePos += minOf(len, infoLength - filePos)
                }
                if (spans.size > 500_000) return null
            }
        }
        return spans
    }

    private fun listEntries(key: IcbKey): List<DirEntry>? {
        dirCache[key]?.let { return it }
        val fe = readFe(key) ?: return null
        if (!fe.isDirectory) return null
        val rawSize = minOf(fe.infoLength, 16L * 1024 * 1024).toInt()
        if (rawSize <= 0) {
            dirCache[key] = emptyList()
            return emptyList()
        }
        val data = ByteArray(rawSize)
        fe.data.read(0, data, 0, rawSize)
        val entries = ArrayList<DirEntry>()
        var p = 0
        while (p + 38 <= rawSize) {
            val tag = u16le(data, p)
            if (tag != 257) {
                if (tag == 0) {
                    val next = ((p / blockSize) + 1) * blockSize
                    p = if (next > p) next else p + 4
                    continue
                }
                p += 4
                continue
            }
            val ch = data[p + 18].toInt() and 0xff
            val lfi = data[p + 19].toInt() and 0xff
            val liu = u16le(data, p + 36)
            val length = 38 + liu + lfi
            val rounded = (length + 3) and -4
            if (rounded < 38 || p + rounded > rawSize) break
            if (lfi > 0) {
                val isDeleted = (ch and 0x04) != 0
                if (!isDeleted) {
                    val name = decodeOsta(data, p + 38 + liu, lfi)
                    val block = u32le(data, p + 24)
                    val part = u16le(data, p + 28)
                    val childKey = IcbKey(part, block)
                    val childFe = readFe(childKey)
                    if (name.isNotEmpty() && childFe != null) {
                        val isDir = (ch and 0x02) != 0 || childFe.isDirectory
                        entries.add(
                            DirEntry(
                                DiscEntry(name, isDir, if (isDir) 0L else childFe.infoLength),
                                childKey
                            )
                        )
                    }
                }
            }
            p += rounded
            if (entries.size > 200_000) break
        }
        dirCache[key] = entries
        return entries
    }

    private fun resolveDir(parts: List<String>): IcbKey? {
        var current = rootKey
        for (part in parts) {
            val entries = listEntries(current) ?: return null
            val found = entries.firstOrNull {
                it.entry.name.equals(part, ignoreCase = true) && it.entry.isDirectory
            } ?: return null
            current = found.key
        }
        return current
    }

    override fun list(path: String): List<DiscEntry>? {
        val parts = splitDiscPath(path) ?: return null
        val key = resolveDir(parts) ?: return null
        val entries = listEntries(key) ?: return null
        return entries.map { it.entry }
    }

    override fun open(path: String): ExtentList? {
        val parts = splitDiscPath(path) ?: return null
        if (parts.isEmpty()) return null
        var current = rootKey
        for (i in 0 until parts.size - 1) {
            val entries = listEntries(current) ?: return null
            val found = entries.firstOrNull {
                it.entry.name.equals(parts[i], ignoreCase = true) && it.entry.isDirectory
            } ?: return null
            current = found.key
        }
        val entries = listEntries(current) ?: return null
        val found = entries.firstOrNull {
            it.entry.name.equals(parts.last(), ignoreCase = true) && !it.entry.isDirectory
        } ?: return null
        val fe = readFe(found.key) ?: return null
        if (fe.isDirectory) return null
        return fe.data
    }
}

private fun decodeOsta(data: ByteArray, start: Int, len: Int): String {
    if (len <= 0 || start < 0 || start + len > data.size) return ""
    val comp = data[start].toInt() and 0xff
    return when (comp) {
        8 -> String(data, start + 1, len - 1, Charsets.ISO_8859_1).trimEnd('\u0000')
        16 -> {
            val bytes = data.copyOfRange(start + 1, start + len)
            String(bytes, Charsets.UTF_16BE).trimEnd('\u0000')
        }
        else -> String(data, start, len, Charsets.ISO_8859_1).trimEnd('\u0000')
    }
}

private class UdfReader(private val imageSource: ImageSource) {
    private class Partition(val start: Long, val length: Long)
    private sealed class MapDesc {
        class Phys(val partitionNumber: Int) : MapDesc()
        class Meta(
            val partitionNumber: Int,
            val fileLocation: Long,
            val mirrorLocation: Long
        ) : MapDesc()
    }

    private data class Parsed(
        val partitions: Map<Int, Partition>,
        val maps: List<MapDesc>,
        val fsdLocation: Long,
        val fsdPart: Int,
        val fsdLength: Long
    )

    private fun sector(sector: Long): ByteArray? {
        if (sector < 0 || sector > (imageSource.size / BLOCK) - 1) return null
        val offset = sector * BLOCK
        if (offset + BLOCK > imageSource.size) return null
        val buf = ByteArray(BLOCK)
        if (imageSource.read(offset, buf, 0, BLOCK) < BLOCK) return null
        return buf
    }

    fun open(): Fs? {
        val avdp = findAnchor() ?: return null
        val mainLen = u32le(avdp, 16)
        val mainLoc = u32le(avdp, 20)
        if (mainLen < BLOCK || mainLoc <= 0) return null
        val sectors = minOf(mainLen / BLOCK, 512L).toInt()
        var lvd: ByteArray? = null
        val partitions = HashMap<Int, Partition>()
        for (i in 0 until sectors) {
            val d = sector(mainLoc + i) ?: break
            when (u16le(d, 0)) {
                5 -> {
                    val pn = u16le(d, 22)
                    val start = u32le(d, 188)
                    val length = u32le(d, 192)
                    if (length > 0 && start >= 0) partitions[pn] = Partition(start, length)
                }
                6 -> if (lvd == null) lvd = d
                8 -> break
            }
        }
        val lvdData = lvd ?: return null
        if (u32le(lvdData, 212) != BLOCK.toLong()) return null
        val domain = ascii(lvdData, 216, 32)
        if (!domain.contains("*OSTA UDF Compliant")) return null
        val mapLen = u32le(lvdData, 264)
        val numMaps = u32le(lvdData, 268)
        if (numMaps < 1 || numMaps > 64 || mapLen < 2 || mapLen > (BLOCK - 440).toLong()) return null
        val maps = ArrayList<MapDesc>()
        val mapBytes = ByteArray(mapLen.toInt())
        System.arraycopy(lvdData, 440, mapBytes, 0, mapBytes.size)
        var off = 0
        for (i in 0 until numMaps.toInt()) {
            if (off + 2 > mapBytes.size) return null
            val type = mapBytes[off].toInt() and 0xff
            val mLen = mapBytes[off + 1].toInt() and 0xff
            if (mLen < 2 || off + mLen > mapBytes.size) return null
            when (type) {
                1 -> {
                    if (mLen < 6) return null
                    maps.add(MapDesc.Phys(u16le(mapBytes, off + 4)))
                }
                2 -> {
                    if (mLen < 59) return null
                    val ident = ascii(mapBytes, off + 5, 23)
                    if (ident != "*UDF Metadata Partition") return null
                    maps.add(
                        MapDesc.Meta(
                            u16le(mapBytes, off + 38),
                            u32le(mapBytes, off + 40),
                            u32le(mapBytes, off + 44)
                        )
                    )
                }
                else -> return null
            }
            off += mLen
        }
        val fsdLen = u32le(lvdData, 248)
        val fsdLoc = u32le(lvdData, 252)
        val fsdPart = u16le(lvdData, 256)
        val parsed = Parsed(partitions, maps, fsdLoc, fsdPart, fsdLen)

        val physical = HashMap<Int, ByteSource>()
        for ((pn, p) in partitions) {
            val startBytes = p.start * BLOCK
            if (startBytes < 0 || startBytes >= imageSource.size) continue
            val maxBytes = imageSource.size - startBytes
            val lenBytes = if (p.length > Long.MAX_VALUE / BLOCK) maxBytes
            else minOf(p.length * BLOCK, maxBytes)
            if (lenBytes > 0) {
                physical[pn] = SliceSource(imageSource, startBytes, lenBytes)
            }
        }
        val logicalSources = arrayOfNulls<ByteSource>(maps.size)
        val metaCandidates = HashMap<Int, List<ByteSource>>()
        for ((index, map) in maps.withIndex()) {
            if (map is MapDesc.Phys) {
                logicalSources[index] = physical[map.partitionNumber] ?: return null
            }
        }
        for ((index, map) in maps.withIndex()) {
            if (map is MapDesc.Meta) {
                val phys = physical[map.partitionNumber] ?: continue
                val candidates = ArrayList<ByteSource>()
                val seen = HashSet<Long>()
                for (loc in listOf(map.fileLocation, map.mirrorLocation)) {
                    if (loc == 0xffffffffL || !seen.add(loc)) continue
                    val src = readMetadataSource(phys, loc, logicalSources) ?: continue
                    candidates.add(src)
                }
                metaCandidates[index] = candidates
                if (candidates.isNotEmpty()) logicalSources[index] = candidates[0]
            }
        }
        // Try each metadata candidate (primary, then mirror) until the root loads.
        val metaIndices = maps.indices.filter { maps[it] is MapDesc.Meta }
        val attempts = maxOf(1, metaIndices.maxOfOrNull { metaCandidates[it]?.size ?: 0 } ?: 1)
        for (attempt in 0 until attempts.coerceAtMost(4)) {
            val sources = logicalSources.copyOf()
            var ok = true
            for (mi in metaIndices) {
                val candidates = metaCandidates[mi] ?: emptyList()
                val src = candidates.getOrNull(attempt) ?: candidates.firstOrNull()
                if (src == null) {
                    ok = false
                    break
                }
                sources[mi] = src
            }
            if (!ok) continue
            val fs = loadRoot(parsed, sources) ?: continue
            return fs
        }
        return null
    }

    private fun readMetadataSource(
        phys: ByteSource,
        location: Long,
        logical: Array<ByteSource?>
    ): ByteSource? {
        val raw = readFeRawExternal(phys, location, logical) ?: return null
        val tag = u16le(raw, 0)
        if (tag != 261 && tag != 266) return null
        val efe = tag == 266
        val header = if (efe) 216 else 176
        val leaOff = if (efe) 208 else 168
        val ladOff = if (efe) 212 else 172
        if (raw.size < header) return null
        val lea = u32le(raw, leaOff).toInt()
        val lad = u32le(raw, ladOff).toInt()
        val infoLength = u64le(raw, 56)
        if (infoLength <= 0) return null
        val flags = u16le(raw, 34)
        val allocType = flags and 7
        val adPos = header + lea
        val adEnd = adPos + lad
        if (adPos < 0 || adEnd < adPos || adEnd > raw.size) return null
        val resolver: (Int) -> ByteSource? = { ref -> logical.getOrNull(ref) }
        val spans = parseAllocationStatic(
            raw, adPos, adEnd, allocType, phys, infoLength, BLOCK, resolver
        ) ?: return null
        return ExtentList(infoLength, spans)
    }

    private fun readFeRawExternal(
        src: ByteSource,
        block: Long,
        logical: Array<ByteSource?>
    ): ByteArray? {
        val offset = block * BLOCK
        if (offset < 0 || offset >= src.size) return null
        val firstLen = minOf(BLOCK.toLong(), src.size - offset).toInt()
        val first = ByteArray(firstLen)
        if (src.read(offset, first, 0, firstLen) < firstLen || firstLen < 16) return null
        val tag = u16le(first, 0)
        if (tag != 261 && tag != 266) return first
        val efe = tag == 266
        val header = if (efe) 216 else 176
        val leaOff = if (efe) 208 else 168
        val ladOff = if (efe) 212 else 172
        if (firstLen < header) return null
        val lea = u32le(first, leaOff)
        val lad = u32le(first, ladOff)
        if (lea < 0 || lad < 0 || lea > 1024 * 1024 || lad > 1024 * 1024) return null
        val total = header.toLong() + lea + lad
        if (total > 64 * 1024) return null
        if (total <= firstLen) return first
        val full = ByteArray(total.toInt())
        System.arraycopy(first, 0, full, 0, firstLen)
        val need = total.toInt() - firstLen
        if (src.read(offset + firstLen, full, firstLen, need) < need) return null
        return full
    }

    private fun loadRoot(parsed: Parsed, sources: Array<ByteSource?>): Fs? {
        if (parsed.fsdPart < 0 || parsed.fsdPart >= sources.size) return null
        val fsdSource = sources[parsed.fsdPart] ?: return null
        val fsdBlock = parsed.fsdLocation
        val fsdOffset = fsdBlock * BLOCK
        if (fsdOffset < 0 || fsdOffset + 416 > fsdSource.size) return null
        val fsd = ByteArray(512)
        val n = fsdSource.read(fsdOffset, fsd, 0, 512)
        if (n < 416 || u16le(fsd, 0) != 256) return null
        val rootBlock = u32le(fsd, 404)
        val rootPart = u16le(fsd, 408)
        if (rootPart < 0 || rootPart >= sources.size) return null
        val rootKey = IcbKey(rootPart, rootBlock)
        val fs = UdfFs(sources.toList(), rootKey, BLOCK)
        val rootEntries = fs.list("") ?: return null
        if (rootEntries.isEmpty()) {
            // Root directory may legitimately be empty; verify the FE tag instead.
            if (rootFeInvalid(sources, rootKey)) return null
        }
        return fs
    }

    private fun rootFeInvalid(sources: Array<ByteSource?>, key: IcbKey): Boolean {
        val src = sources.getOrNull(key.part) ?: return true
        val raw = readFeRawExternal(src, key.block, sources) ?: return true
        val tag = u16le(raw, 0)
        return tag != 261 && tag != 266
    }

    private fun findAnchor(): ByteArray? {
        val sectors = imageSource.size / BLOCK
        val candidates = listOf(256L, sectors - 256, sectors - 1)
        for (s in candidates) {
            if (s < 0 || s >= sectors) continue
            val d = sector(s) ?: continue
            if (u16le(d, 0) == 2) {
                return d
            }
        }
        return null
    }

    private fun parseAllocationStatic(
        raw: ByteArray,
        adPos: Int,
        adEnd: Int,
        allocType: Int,
        defaultSrc: ByteSource,
        infoLength: Long,
        blockSize: Int,
        resolveRef: (Int) -> ByteSource?
    ): List<Span>? {
        if (allocType == 3) {
            val avail = minOf((adEnd - adPos).toLong(), infoLength)
            if (avail <= 0) return emptyList()
            val copy = raw.copyOfRange(adPos, adPos + avail.toInt())
            return listOf(MemorySpan(0, avail, copy, 0))
        }
        if (allocType !in 0..2) return null
        val step = when (allocType) {
            0 -> 8
            1 -> 16
            else -> 20
        }
        val spans = ArrayList<Span>()
        var filePos = 0L
        var p = adPos
        var descriptors = 0
        while (p + step <= adEnd && filePos < infoLength) {
            if (++descriptors > 100_000) return null
            val rawLen = u32le(raw, p)
            val flags = (rawLen ushr 30).toInt()
            val len: Long
            val block: Long
            val partRef: Int?
            when (allocType) {
                0 -> {
                    len = rawLen and 0x3fffffffL
                    block = u32le(raw, p + 4)
                    partRef = null
                }
                1 -> {
                    len = rawLen and 0x3fffffffL
                    block = u32le(raw, p + 4)
                    partRef = u16le(raw, p + 8)
                }
                else -> {
                    val recorded = u32le(raw, p + 4)
                    val info = u32le(raw, p + 8)
                    len = if (info > 0) info else if (recorded > 0) recorded else rawLen and 0x3fffffffL
                    block = u32le(raw, p + 12)
                    partRef = u16le(raw, p + 16)
                }
            }
            p += step
            if (flags == 3) return null
            if (len <= 0) continue
            if (flags == 0) {
                val target = if (allocType == 0) defaultSrc else resolveRef(partRef ?: 0) ?: return null
                val take = minOf(len, infoLength - filePos)
                if (take > 0) {
                    spans.add(SourceSpan(filePos, take, target, block * blockSize))
                    filePos += take
                }
            } else {
                filePos += minOf(len, infoLength - filePos)
            }
        }
        return spans
    }
}

// ---------------- ISO 9660 ----------------

private class IsoFs(private val imageSource: ImageSource) : Fs {
    private class IsoEntry(
        val entry: DiscEntry,
        val extents: List<Pair<Long, Long>>
    )

    private val blockSize = BLOCK
    private val rootEntry: IsoEntry
    private val dirCache = HashMap<Long, List<IsoEntry>>()

    init {
        val pvd = readSector(16) ?: throw IllegalArgumentException("No ISO9660")
        if (pvd[0].toInt() and 0xff != 1 || ascii(pvd, 1, 5) != "CD001") {
            throw IllegalArgumentException("No ISO9660")
        }
        val bs = u16le(pvd, 128)
        if (bs != blockSize) throw IllegalArgumentException("Unsupported ISO block size")
        val rootRecord = pvd.copyOfRange(156, 190)
        rootEntry = IsoEntry(
            DiscEntry("", true, u32le(rootRecord, 10)),
            listOf(u32le(rootRecord, 2) to u32le(rootRecord, 10))
        )
    }

    private fun readSector(sector: Long): ByteArray? {
        if (sector < 0 || sector * blockSize + blockSize > imageSource.size) return null
        val buf = ByteArray(blockSize)
        return if (imageSource.read(sector * blockSize, buf, 0, blockSize) == blockSize) buf else null
    }

    private fun readExact(offset: Long, len: Int): ByteArray? {
        if (offset < 0 || len < 0 || offset + len > imageSource.size) return null
        val buf = ByteArray(len)
        return if (imageSource.read(offset, buf, 0, len) == len) buf else null
    }

    private fun parseDirRecord(rec: ByteArray, multi: BooleanArray? = null): IsoEntry? {
        if (rec.size < 34) return null
        val len = rec[0].toInt() and 0xff
        if (len < 34) return null
        val extAttr = rec[1].toInt() and 0xff
        val lba = u32le(rec, 2) + extAttr
        val dataLen = u32le(rec, 10)
        val flags = rec[25].toInt() and 0xff
        val fiLen = rec[32].toInt() and 0xff
        if (33 + fiLen > rec.size) return null
        if (fiLen == 1 && (rec[33].toInt() and 0xff) <= 1) return null
        val rawName = String(rec, 33, fiLen, Charsets.ISO_8859_1)
        val name = rawName.substringBefore(';').trimEnd('.')
        if (name.isEmpty()) return null
        if (multi != null) multi[0] = (flags and 0x80) != 0
        return IsoEntry(
            DiscEntry(name, (flags and 0x02) != 0, dataLen),
            listOf(lba to dataLen)
        )
    }

    private class RawIso(val entry: IsoEntry, val multi: Boolean)

    private fun listDir(lba: Long, size: Long): List<IsoEntry>? {
        val key = lba
        dirCache[key]?.let { return it }
        val total = minOf(size, 16L * 1024 * 1024)
        if (total <= 0) return emptyList()
        val data = readExact(lba * blockSize, total.toInt()) ?: return null
        val raw = ArrayList<RawIso>()
        var p = 0
        while (p < data.size) {
            val recLen = data[p].toInt() and 0xff
            if (recLen == 0) {
                val next = ((p / blockSize) + 1) * blockSize
                p = if (next > p) next else p + 1
                continue
            }
            if (p + recLen > data.size || recLen < 34) break
            val rec = data.copyOfRange(p, p + recLen)
            val multi = BooleanArray(1)
            val parsed = parseDirRecord(rec, multi)
            if (parsed != null) raw.add(RawIso(parsed, multi[0]))
            p += recLen
        }
        val merged = ArrayList<IsoEntry>()
        var i = 0
        while (i < raw.size) {
            val current = raw[i].entry
            val extents = current.extents.toMutableList()
            var totalSize = current.entry.size
            var expectsMore = raw[i].multi
            var j = i + 1
            while (expectsMore && j < raw.size &&
                raw[j].entry.entry.name.equals(current.entry.name, ignoreCase = true)
            ) {
                extents += raw[j].entry.extents
                totalSize += raw[j].entry.entry.size
                expectsMore = raw[j].multi
                j++
            }
            merged.add(
                IsoEntry(
                    DiscEntry(current.entry.name, current.entry.isDirectory, totalSize),
                    extents
                )
            )
            i = j
        }
        dirCache[key] = merged
        return merged
    }

    private fun resolvePath(parts: List<String>): IsoEntry? {
        var current = rootEntry
        for (part in parts) {
            val lba = current.extents.firstOrNull()?.first ?: return null
            val entries = listDir(lba, current.entry.size) ?: return null
            val next = entries.firstOrNull {
                it.entry.name.equals(part, ignoreCase = true)
            } ?: return null
            current = next
        }
        return current
    }

    override fun list(path: String): List<DiscEntry>? {
        val parts = splitDiscPath(path) ?: return null
        val entry = resolvePath(parts) ?: return null
        if (!entry.entry.isDirectory) return null
        val lba = entry.extents.firstOrNull()?.first ?: return null
        val entries = listDir(lba, entry.entry.size) ?: return null
        return entries.map { it.entry }
    }

    override fun open(path: String): ExtentList? {
        val parts = splitDiscPath(path) ?: return null
        if (parts.isEmpty()) return null
        val entry = resolvePath(parts) ?: return null
        if (entry.entry.isDirectory) return null
        val spans = ArrayList<Span>()
        var offset = 0L
        for ((lba, len) in entry.extents) {
            if (len > 0) {
                spans.add(SourceSpan(offset, len, imageSource, lba * blockSize))
                offset += len
            }
        }
        return ExtentList(offset, spans)
    }
}

/** Disc image access: UDF (DVD, Blu-ray) with an ISO9660 fallback. */
class IsoFiles(private val image: DiscBytes) : DiscFiles {
    private val lock = Any()
    private val imageSource = ImageSource(image)
    @Volatile
    private var closed = false
    private val fs: Fs?

    init {
        // A failed read is thrown, only an image of another kind is not a disc
        fs = parse { UdfReader(imageSource).open() } ?: parse { IsoFs(imageSource) }
    }

    private fun parse(block: () -> Fs?): Fs? = try {
        block()
    } catch (e: RuntimeException) {
        null
    }

    private fun checkOpen() {
        if (closed) throw IOException("Closed")
    }

    @Throws(IOException::class)
    override fun list(path: String): List<DiscEntry>? {
        checkOpen()
        synchronized(lock) {
            checkOpen()
            val f = fs ?: return null
            return try {
                f.list(path)
            } catch (e: IOException) {
                throw e
            } catch (e: RuntimeException) {
                throw IOException("Bad disc", e)
            }
        }
    }

    @Throws(IOException::class)
    override fun open(path: String): DiscBytes? {
        checkOpen()
        synchronized(lock) {
            checkOpen()
            val f = fs ?: return null
            val data = try {
                f.open(path)
            } catch (e: IOException) {
                throw e
            } catch (e: RuntimeException) {
                throw IOException("Bad disc", e)
            } ?: return null
            return IsoFileBytes(data)
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            image.close()
        }
    }

    private inner class IsoFileBytes(private val data: ExtentList) : DiscBytes {
        private val fileLock = Any()
        private var fileClosed = false

        override val size: Long = data.availableSize

        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            synchronized(fileLock) {
                if (fileClosed) throw IOException("Closed")
                if (position < 0) throw IOException("Negative position")
                if (offset < 0 || length < 0 || offset > buffer.size - length) {
                    throw IndexOutOfBoundsException("offset=$offset length=$length size=${buffer.size}")
                }
                if (length == 0) return 0
                synchronized(lock) {
                    if (fileClosed) throw IOException("Closed")
                    if (position >= size) return -1
                    return data.read(position, buffer, offset, minOf(length.toLong(), size - position).toInt())
                }
            }
        }

        override fun close() {
            synchronized(fileLock) {
                fileClosed = true
            }
        }
    }
}
