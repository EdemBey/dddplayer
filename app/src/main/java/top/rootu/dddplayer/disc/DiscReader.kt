package top.rootu.dddplayer.disc

import java.io.IOException

/** Reads the main title and basic encryption state of a Blu-ray or DVD (folder or image). */
object DiscReader {
    private const val MAX_TABLE_BYTES = 4L * 1024 * 1024
    private const val AACS_UNIT = 32 * 192

    private fun readSmall(files: DiscFiles, path: String, maxBytes: Long): ByteArray? = files.open(path)?.use { file ->
        if (file.size !in 0..maxBytes) return null
        ByteArray(file.size.toInt()).takeIf { readUpTo(file, 0, it) == it.size }
    }

    private fun fileSize(files: DiscFiles, path: String): Long? = files.open(path)?.use { it.size }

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

    private fun readBd(files: DiscFiles, playlistDir: String, streamPrefix: String, wanted: Int?): DiscTitle? {
        val entries = files.list(playlistDir) ?: return null
        val mpls = entries.filter {
            !it.isDirectory && it.name.lowercase().endsWith(".mpls") && (wanted == null || it.name.substringBefore('.').toIntOrNull() == wanted)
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
        return DiscTitle(DiscKind.BLURAY, segments, audio, subtitles, chapters, null, chosen.number.takeIf { it <= Int.MAX_VALUE }?.toInt())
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
        val dirEntries = files.list(dirPath).orEmpty()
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

    /**
     * The film of the disc, null if there is none. A failed read is thrown: the disc itself may be fine.
     * @param playlist the Blu-ray playlist to take instead of the main film
     */
    @Throws(IOException::class)
    fun readMainTitle(files: DiscFiles, playlist: Int? = null): DiscTitle? = try {
        listOf("BDMV/PLAYLIST" to "BDMV/STREAM", "PLAYLIST" to "STREAM")
            .firstNotNullOfOrNull { (playlists, streams) -> readBd(files, playlists, streams, playlist) }
            ?: readDvd(files)
    } catch (e: RuntimeException) {
        // Tables that make no sense
        null
    }

    /** Whether the film of [title] is protected: AACS on a Blu-ray, CSS on a DVD. */
    @Throws(IOException::class)
    fun isEncrypted(files: DiscFiles, title: DiscTitle): Boolean {
        val path = title.segments.firstOrNull()?.paths?.firstOrNull() ?: return false
        val file = files.open(path) ?: return false
        return file.use {
            when (title.kind) {
                // The beginning alone may be open
                DiscKind.BLURAY -> listOf(0L, file.size / 3, file.size / 2).any { at -> isAacsUnit(file, at / AACS_UNIT * AACS_UNIT) }
                DiscKind.DVD -> hasCssSector(file)
            }
        }
    }

    /**
     * In a protected unit of 32 packets only the first 16 bytes are readable, so the other packets have no sync byte.
     * The copy permission bits alone tell nothing: they often stay after the protection has been removed.
     */
    private fun isAacsUnit(clip: DiscBytes, position: Long): Boolean {
        val unit = ByteArray(AACS_UNIT)
        if (readUpTo(clip, position, unit) < unit.size) return false
        val synced = (1 until AACS_UNIT / 192).count { unit[it * 192 + 4] == 0x47.toByte() }
        return unit[0].toInt() and 0xC0 != 0 && unit[4] == 0x47.toByte() && synced < 16
    }

    private fun hasCssSector(vob: DiscBytes): Boolean {
        val sectors = ByteArray(300 * 2048)
        val size = readUpTo(vob, 0, sectors)
        return (0 until size / 2048).any { i ->
            val at = i * 2048
            val streamId = sectors[at + 17].toInt() and 0xFF
            // Only audio, video and subtitles carry the scrambling bits; other packets have data or filling there
            (streamId == 0xBD || streamId in 0xC0..0xEF) && sectors[at + 20].toInt() and 0xF0 in 0x90..0xB0
        }
    }

    private fun readUpTo(file: DiscBytes, position: Long, buffer: ByteArray): Int {
        var done = 0
        while (done < buffer.size) {
            val n = file.read(position + done, buffer, done, buffer.size - done)
            if (n <= 0) break
            done += n
        }
        return done
    }
}
