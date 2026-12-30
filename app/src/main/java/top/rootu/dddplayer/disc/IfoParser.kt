package top.rootu.dddplayer.disc

/** One title of a VIDEO_TS.IFO table. */
data class DvdTitleTableEntry(
    val titleNumber: Int,
    val titleSetNr: Int,
    val vtsTitleNr: Int,
    val chapters: Int,
    val angles: Int
)

/** One VTS title (VTS_PTT_SRPT title number) resolved to its PGC. */
data class DvdVtsTitle(
    val vtsTitleNr: Int,
    val pgcNumber: Int,
    val title: DiscTitle
)

/** Parsers for DVD VIDEO_TS.IFO and VTS_xx_0.IFO files. */
object IfoParser {
    private fun u16be(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)

    private fun u32be(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xff) shl 24) or
            ((b[o + 1].toLong() and 0xff) shl 16) or
            ((b[o + 2].toLong() and 0xff) shl 8) or
            (b[o + 3].toLong() and 0xff)

    private fun bcd(v: Int): Int {
        val hi = (v ushr 4) and 0xf
        val lo = v and 0xf
        if (hi > 9 || lo > 9) return 0
        return hi * 10 + lo
    }

    private fun dvdTimeUs(hour: Int, minute: Int, second: Int, frameU: Int): Long {
        val h = bcd(hour)
        val m = bcd(minute)
        val s = bcd(second)
        val frames = bcd(frameU and 0x3f)
        val rate = when ((frameU ushr 6) and 3) {
            1 -> 25L
            3 -> 30L
            else -> if (h == 0 && m == 0 && s == 0 && frames == 0) return 0L else 25L
        }
        val totalFrames = ((h * 60L + m) * 60L + s) * rate + frames
        return totalFrames * 1_000_000L / rate
    }

    private fun audioBase(format: Int): Int = when (format) {
        0 -> 0x80 // AC-3
        4 -> 0xA0 // LPCM
        6 -> 0x88 // DTS
        1, 2, 3, 5, 7 -> 0xC0 // MPEG / unknown
        else -> 0x80
    }

    private fun decodeLang(b: ByteArray, o: Int): String? {
        val a = b[o].toInt() and 0xff
        val c = b[o + 1].toInt() and 0xff
        if (a == 0 || c == 0) return null
        val ca = a.toChar()
        val cc = c.toChar()
        if (!(ca in 'a'..'z' || ca in 'A'..'Z') || !(cc in 'a'..'z' || cc in 'A'..'Z')) return null
        return "${ca.lowercaseChar()}${cc.lowercaseChar()}"
    }

    private fun yCbCrToRgb(y: Int, cr: Int, cb: Int): Int {
        val c = y - 16
        val d = cb - 128
        val e = cr - 128
        val r = ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255)
        val g = ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255)
        val bl = ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or bl
    }

    /** Parses VIDEO_TS.IFO's TT_SRPT table. */
    fun parseTitleTable(data: ByteArray): List<DvdTitleTableEntry>? {
        if (data.size < 2048) return null
        val ident = String(data, 0, 12, Charsets.ISO_8859_1)
        if (!ident.startsWith("DVDVIDEO-VMG")) return null
        val sector = u32be(data, 196)
        val baseLong = sector * 2048L
        if (baseLong < 0 || baseLong + 8 > data.size) return null
        val base = baseLong.toInt()
        val nr = u16be(data, base)
        val lastByte = u32be(data, base + 4)
        var maxByLast = nr
        if (lastByte >= 7) {
            val n = ((lastByte + 1 - 8) / 12).toInt()
            if (n in 0 until maxByLast) maxByLast = n
        }
        val maxBySize = (data.size - base - 8) / 12
        val count = minOf(nr, maxByLast, maxBySize, 1024)
        val result = ArrayList<DvdTitleTableEntry>(count)
        for (i in 0 until count) {
            val e = base + 8 + i * 12
            val angles = data[e + 1].toInt() and 0xff
            val chapters = u16be(data, e + 2)
            val vts = data[e + 6].toInt() and 0xff
            val ttn = data[e + 7].toInt() and 0xff
            if (vts in 1..99 && ttn >= 1) {
                result.add(DvdTitleTableEntry(i + 1, vts, ttn, chapters, angles))
            }
        }
        return result
    }

    /**
     * Parses VTS_xx_0.IFO. [vobPaths] are the joined VOB files of the title set;
     * by default VTS_xx_1.VOB .. VTS_xx_9.VOB under VIDEO_TS/.
     */
    fun parseVts(
        data: ByteArray,
        vtsNumber: Int,
        vobPaths: List<String>? = null
    ): List<DvdVtsTitle>? {
        if (data.size < 2048) return null
        val ident = String(data, 0, 12, Charsets.ISO_8859_1)
        if (!ident.startsWith("DVDVIDEO-VTS")) return null
        val pttSector = u32be(data, 200)
        val pgcitSector = u32be(data, 204)
        val paths = vobPaths ?: (1..9).map {
            "VIDEO_TS/VTS_${vtsNumber.toString().padStart(2, '0')}_$it.VOB"
        }
        val aspect16x9 = data.size > 512 && (((data[512].toInt() and 0xff) ushr 2) and 3) == 3
        val nrAudio = if (data.size > 515) minOf(data[515].toInt() and 0xff, 8) else 0
        val nrSubp = if (data.size > 597) minOf(data[597].toInt() and 0xff, 32) else 0
        val audioAttrBase = 516
        val subpAttrBase = 598
        if (data.size < subpAttrBase + nrSubp * 6) return null

        val pgcitBaseLong = pgcitSector * 2048L
        if (pgcitBaseLong < 0 || pgcitBaseLong + 8 > data.size) return null
        val pgcitBase = pgcitBaseLong.toInt()
        val pgcCount = u16be(data, pgcitBase)
        if (pgcCount > 4096) return null
        if (pgcitBaseLong + 8 + pgcCount.toLong() * 8 > data.size) return null

        val titles = ArrayList<DvdVtsTitle>()
        val pttBaseLong = pttSector * 2048L
        if (pttBaseLong < 0 || pttBaseLong + 8 > data.size) return null
        val pttBase = pttBaseLong.toInt()
        val srptCount = u16be(data, pttBase)
        val lastByte = u32be(data, pttBase + 4)
        if (srptCount > 1024) return null
        if (pttBaseLong + 8 + srptCount.toLong() * 4 > data.size) return null

        for (i in 0 until srptCount) {
            val start = u32be(data, pttBase + 8 + i * 4)
            val next = if (i + 1 < srptCount) {
                u32be(data, pttBase + 8 + (i + 1) * 4)
            } else {
                lastByte + 1
            }
            if (start < 8 || start > data.size || next < start) continue
            val firstEntry = pttBaseLong + start
            if (firstEntry + 4 > data.size) continue
            val pgcn = u16be(data, firstEntry.toInt())
            if (pgcn <= 0 || pgcn > pgcCount) continue
            val srpOffset = pgcitBase + 8 + (pgcn - 1) * 8
            val pgcStart = u32be(data, srpOffset + 4)
            val pgcAbs = pgcitBaseLong + pgcStart
            if (pgcAbs < 0 || pgcAbs + 236 > data.size) continue
            val pgc = parsePgc(data, pgcAbs.toInt(), paths, aspect16x9, nrAudio, nrSubp, audioAttrBase, subpAttrBase)
                ?: continue
            titles.add(DvdVtsTitle(i + 1, pgcn, pgc))
        }
        return titles
    }

    private class Cell(
        val origNumber: Int,
        val firstSector: Long,
        val lastSector: Long,
        val durationUs: Long,
        val stcDiscontinuity: Boolean
    )

    private const val MIN_PIECE_SECTORS = 16L

    private class SegmentBuilder(
        val paths: List<String>,
        val ranges: MutableList<LongRange>,
        val cells: MutableList<Cell>
    )

    private fun parsePgc(
        data: ByteArray,
        pgc: Int,
        paths: List<String>,
        aspect16x9: Boolean,
        nrAudio: Int,
        nrSubp: Int,
        audioAttrBase: Int,
        subpAttrBase: Int
    ): DiscTitle? {
        val nrPrograms = data[pgc + 2].toInt() and 0xff
        val nrCells = data[pgc + 3].toInt() and 0xff
        if (nrCells == 0) return null
        val programMapOffset = u16be(data, pgc + 230)
        val cellPlaybackOffset = u16be(data, pgc + 232)
        val kept = ArrayList<Cell>(nrCells)
        if (cellPlaybackOffset > 0) {
            val cellsStart = pgc.toLong() + cellPlaybackOffset
            if (cellsStart >= 0 && cellsStart + nrCells.toLong() * 24 <= data.size) {
                for (i in 0 until nrCells) {
                    val o = cellsStart.toInt() + i * 24
                    val flags0 = data[o].toInt() and 0xff
                    val blockMode = (flags0 ushr 6) and 3
                    val blockType = (flags0 ushr 4) and 3
                    val stcDiscontinuity = (flags0 and 0x02) != 0
                    if (blockType == 1 && blockMode != 1) continue
                    val duration = dvdTimeUs(
                        data[o + 4].toInt() and 0xff,
                        data[o + 5].toInt() and 0xff,
                        data[o + 6].toInt() and 0xff,
                        data[o + 7].toInt() and 0xff
                    )
                    val first = u32be(data, o + 8)
                    val last = u32be(data, o + 20)
                    if (last < first) continue
                    kept.add(Cell(i + 1, first, last, duration, stcDiscontinuity))
                }
            }
        }
        if (kept.isEmpty()) return null

        val segments = ArrayList<SegmentBuilder>()
        for (cell in kept) {
            val startByte = cell.firstSector * 2048L
            val endByte = (cell.lastSector + 1) * 2048L - 1
            if (endByte < startByte) continue
            val last = segments.lastOrNull()
            if (last != null && !cell.stcDiscontinuity && last.cells.last().lastSector + 1 == cell.firstSector) {
                last.ranges.add(startByte..endByte)
                last.cells.add(cell)
            } else {
                segments.add(
                    SegmentBuilder(paths, mutableListOf(startByte..endByte), mutableListOf(cell))
                )
            }
        }
        if (segments.isEmpty()) return null
        // A piece of a few sectors has no picture to play, and it would stop the film or its seeking
        val (tiny, whole) = segments.partition { s -> s.cells.sumOf { it.lastSector - it.firstSector + 1 } < MIN_PIECE_SECTORS }
        if (whole.isNotEmpty()) {
            segments.removeAll(tiny)
            tiny.forEach { kept.removeAll(it.cells) }
        }
        val discSegments = segments.map { s ->
            DiscSegment(s.paths, s.ranges, null, s.cells.sumOf { it.durationUs })
        }

        val chapters = ArrayList<Long>()
        if (nrPrograms > 0 && programMapOffset > 0) {
            val pmStart = pgc.toLong() + programMapOffset
            if (pmStart >= 0 && pmStart + nrPrograms <= data.size) {
                val prefixByOrig = LongArray(nrCells + 2)
                for (cell in kept) {
                    prefixByOrig[cell.origNumber] += cell.durationUs
                }
                var running = 0L
                val startForCell = HashMap<Int, Long>()
                for (i in 1..nrCells) {
                    startForCell[i] = running
                    running += prefixByOrig[i]
                }
                for (k in 0 until nrPrograms) {
                    val cellNum = data[pmStart.toInt() + k].toInt() and 0xff
                    val t = startForCell[cellNum] ?: running
                    chapters.add(t)
                }
            }
        }

        val audio = ArrayList<DiscTrack>()
        for (i in 0 until nrAudio) {
            val ctrl = u16be(data, pgc + 12 + i * 2)
            if ((ctrl and 0x8000) == 0) continue
            val attr = audioAttrBase + i * 8
            if (attr + 8 > data.size) continue
            val format = (data[attr].toInt() and 0xff) ushr 5
            val n = (ctrl ushr 8) and 7
            val id = audioBase(format) + n
            val lang = decodeLang(data, attr + 2)
            if (audio.none { it.streamId == id }) audio.add(DiscTrack(id, lang))
        }

        val subtitles = ArrayList<DiscTrack>()
        for (i in 0 until nrSubp) {
            val ctrl = u32be(data, pgc + 28 + i * 4)
            if ((ctrl and 0x80000000L) == 0L) continue
            val attr = subpAttrBase + i * 6
            if (attr + 6 > data.size) continue
            val n = if (aspect16x9) {
                ((ctrl ushr 16) and 0x1f).toInt()
            } else {
                ((ctrl ushr 24) and 0x1f).toInt()
            }
            val id = 0x20 + n
            val lang = decodeLang(data, attr + 2)
            if (subtitles.none { it.streamId == id }) subtitles.add(DiscTrack(id, lang))
        }

        val palette = ArrayList<Int>(16)
        for (i in 0 until 16) {
            val v = u32be(data, pgc + 164 + i * 4)
            val y = ((v ushr 16) and 0xff).toInt()
            val cr = ((v ushr 8) and 0xff).toInt()
            val cb = (v and 0xff).toInt()
            palette.add(yCbCrToRgb(y, cr, cb))
        }
        return DiscTitle(DiscKind.DVD, discSegments, audio, subtitles, chapters, palette)
    }
}
