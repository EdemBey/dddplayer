package top.rootu.dddplayer.disc

import java.io.IOException

/** Reads the main title and basic encryption state of a Blu-ray or DVD (folder or image). */
object DiscReader {
    private const val MAX_TABLE_BYTES = 4L * 1024 * 1024

    private fun readSmall(files: DiscFiles, path: String, maxBytes: Long): ByteArray? {
        val src = files.open(path) ?: return null
        return try {
            val size = src.size
            if (size < 0 || size > maxBytes || size > Int.MAX_VALUE) return null
            val buf = ByteArray(size.toInt())
            var off = 0
            while (off < buf.size) {
                val n = src.read(off.toLong(), buf, off, buf.size - off)
                if (n <= 0) return null
                off += n
            }
            buf
        } catch (e: IOException) {
            null
        } finally {
            try {
                src.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun fileSize(files: DiscFiles, path: String): Long? {
        return try {
            val f = files.open(path) ?: return null
            val size = f.size
            f.close()
            size
        } catch (e: IOException) {
            null
        }
    }

    private class BdCandidate(
        val number: Long,
        val name: String,
        val playlist: MplsPlaylist,
        val streamPrefix: String
    )

    private fun bdScoreDuration(p: MplsPlaylist): Long {
        val seen = HashSet<Triple<String, Long, Long>>()
        var total = 0L
        for (item in p.playItems) {
            if (!seen.add(Triple(item.clip, item.inTime, item.outTime))) continue
            if (item.outTime > item.inTime) {
                total += MplsParser.ticksToUs(item.outTime - item.inTime)
            }
        }
        return total
    }

    private fun betterBd(a: BdCandidate, b: BdCandidate?): Boolean {
        if (b == null) return true
        val da = bdScoreDuration(a.playlist)
        val db = bdScoreDuration(b.playlist)
        if (da != db) return da > db
        val ca = a.playlist.chaptersUs.distinct().size
        val cb = b.playlist.chaptersUs.distinct().size
        if (ca != cb) return ca > cb
        val ta = (a.playlist.audio.map { it.pid } + a.playlist.subtitles.map { it.pid }).distinct().size
        val tb = (b.playlist.audio.map { it.pid } + b.playlist.subtitles.map { it.pid }).distinct().size
        if (ta != tb) return ta > tb
        if (a.number != b.number) return a.number < b.number
        return a.name < b.name
    }

    private fun readBd(files: DiscFiles, playlistDir: String, streamPrefix: String): DiscTitle? {
        val entries = files.list(playlistDir) ?: return null
        val mpls = entries.filter {
            !it.isDirectory && it.name.lowercase().endsWith(".mpls")
        }
        if (mpls.isEmpty()) return null
        var best: BdCandidate? = null
        for (entry in mpls) {
            val bytes = readSmall(files, "$playlistDir/${entry.name}", MAX_TABLE_BYTES) ?: continue
            val playlist = MplsParser.parse(bytes) ?: continue
            if (playlist.playItems.isEmpty()) continue
            val number = entry.name.substringBefore('.').toLongOrNull() ?: Long.MAX_VALUE
            val cand = BdCandidate(number, entry.name, playlist, streamPrefix)
            if (betterBd(cand, best)) best = cand
        }
        val chosen = best ?: return null
        val segments = ArrayList<DiscSegment>(chosen.playlist.playItems.size)
        for (item in chosen.playlist.playItems) {
            val clip = item.clip.trim()
            if (clip.isEmpty()) continue
            val path = if (chosen.streamPrefix.isEmpty()) "$clip.m2ts"
            else "${chosen.streamPrefix}/$clip.m2ts"
            val size = fileSize(files, path)
            val ranges = if (size != null && size > 0) listOf(0L until size) else emptyList()
            val startUs = MplsParser.ticksToUs(item.inTime)
            val durationUs = if (item.outTime > item.inTime) {
                MplsParser.ticksToUs(item.outTime - item.inTime)
            } else 0L
            segments.add(DiscSegment(listOf(path), ranges, startUs, durationUs))
        }
        if (segments.isEmpty()) return null
        val audio = chosen.playlist.audio.map { DiscTrack(it.pid, it.language) }
        val subtitles = chosen.playlist.subtitles.map { DiscTrack(it.pid, it.language) }
        val chapters = chosen.playlist.chaptersUs.filter { it >= 0 }
        return DiscTitle(DiscKind.BLURAY, segments, audio, subtitles, chapters, null)
    }

    private fun readDvd(files: DiscFiles): DiscTitle? {
        var prefix: String? = null
        var vmgData: ByteArray? = null
        for (dir in listOf("VIDEO_TS", "")) {
            val p = if (dir.isEmpty()) "" else "$dir/"
            val bytes = readSmall(files, "${p}VIDEO_TS.IFO", MAX_TABLE_BYTES) ?: continue
            prefix = p
            vmgData = bytes
            break
        }
        val table = IfoParser.parseTitleTable(vmgData ?: return null) ?: return null
        if (table.isEmpty()) return null
        val dirPath = prefix!!.trimEnd('/')
        val dirEntries = try {
            files.list(dirPath) ?: emptyList()
        } catch (e: IOException) {
            emptyList()
        }
        val vtsCache = HashMap<Int, List<DvdVtsTitle>?>()
        var bestTitle: DiscTitle? = null
        var bestChapters = -1
        var bestTracks = -1
        var bestNumber = Int.MAX_VALUE
        for (entry in table) {
            val vtsTitles = vtsCache.getOrPut(entry.titleSetNr) {
                val vtsName = "VTS_${entry.titleSetNr.toString().padStart(2, '0')}_0.IFO"
                val ifo = readSmall(files, "${prefix!!}$vtsName", MAX_TABLE_BYTES) ?: return@getOrPut null
                val vobNames = (1..9).filter { n ->
                    val name = "VTS_${entry.titleSetNr.toString().padStart(2, '0')}_$n.VOB"
                    dirEntries.any { !it.isDirectory && it.name.equals(name, ignoreCase = true) }
                }.ifEmpty { (1..9).toList() }
                val paths = vobNames.map { n ->
                    "${prefix!!}VTS_${entry.titleSetNr.toString().padStart(2, '0')}_$n.VOB"
                }
                try {
                    IfoParser.parseVts(ifo, entry.titleSetNr, paths)
                } catch (e: RuntimeException) {
                    null
                }
            }
            val vtsTitle = vtsTitles?.firstOrNull { it.vtsTitleNr == entry.vtsTitleNr } ?: continue
            val title = vtsTitle.title
            val duration = title.durationUs
            val chapters = title.chaptersUs.size
            val tracks = title.audio.size + title.subtitles.size
            val better = bestTitle == null ||
                duration > bestTitle.durationUs ||
                (duration == bestTitle.durationUs && chapters > bestChapters) ||
                (duration == bestTitle.durationUs && chapters == bestChapters && tracks > bestTracks) ||
                (duration == bestTitle.durationUs && chapters == bestChapters &&
                    tracks == bestTracks && entry.titleNumber < bestNumber)
            if (better) {
                bestTitle = title
                bestChapters = chapters
                bestTracks = tracks
                bestNumber = entry.titleNumber
            }
        }
        return bestTitle
    }

    fun readMainTitle(files: DiscFiles): DiscTitle? {
        try {
            for ((playlistDir, streamPrefix) in listOf(
                "BDMV/PLAYLIST" to "BDMV/STREAM",
                "PLAYLIST" to "STREAM"
            )) {
                if (files.list(playlistDir) != null) {
                    val title = readBd(files, playlistDir, streamPrefix)
                    if (title != null) return title
                }
            }
            return readDvd(files)
        } catch (e: Exception) {
            return null
        }
    }

    fun isEncrypted(files: DiscFiles): Boolean {
        return try {
            val title = readMainTitle(files) ?: return false
            when (title.kind) {
                DiscKind.BLURAY -> {
                    val key = try {
                        files.open("AACS/Unit_Key_RO.inf")
                    } catch (e: IOException) {
                        null
                    } ?: return false
                    try {
                        key.close()
                    } catch (_: IOException) {
                    }
                    val clipPath = title.segments.firstOrNull()?.paths?.firstOrNull() ?: return false
                    val clip = files.open(clipPath) ?: return false
                    try {
                        val first = ByteArray(4)
                        var off = 0
                        while (off < first.size) {
                            val n = clip.read(off.toLong(), first, off, first.size - off)
                            if (n <= 0) break
                            off += n
                        }
                        if (off < 1) return false
                        (first[0].toInt() and 0xC0) != 0
                    } finally {
                        try {
                            clip.close()
                        } catch (_: IOException) {
                        }
                    }
                }
                DiscKind.DVD -> {
                    val vobPath = title.segments.firstOrNull()?.paths?.firstOrNull() ?: return false
                    val vob = files.open(vobPath) ?: return false
                    try {
                        val sectors = minOf(300L, (vob.size + 2047) / 2048).toInt()
                        val buf = ByteArray(2048)
                        for (i in 0 until sectors) {
                            val pos = i * 2048L
                            var off = 0
                            var got = 0
                            while (off < buf.size) {
                                val n = vob.read(pos + off, buf, off, buf.size - off)
                                if (n <= 0) break
                                off += n
                                got += n
                            }
                            if (got <= 20) break
                            if ((buf[20].toInt() and 0x30) != 0) return true
                        }
                        false
                    } finally {
                        try {
                            vob.close()
                        } catch (_: IOException) {
                        }
                    }
                }
            }
        } catch (e: Exception) {
            false
        }
    }
}
