package top.rootu.dddplayer.disc

import java.io.ByteArrayOutputStream

internal object TestDiscs {
    private const val B = 2048

    fun le16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
    }

    fun le32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v and 0xff).toByte()
        b[o + 1] = ((v ushr 8) and 0xff).toByte()
        b[o + 2] = ((v ushr 16) and 0xff).toByte()
        b[o + 3] = ((v ushr 24) and 0xff).toByte()
    }

    fun le64(b: ByteArray, o: Int, v: Long) {
        le32(b, o, v)
        le32(b, o + 4, v ushr 32)
    }

    fun be16(b: ByteArray, o: Int, v: Int) {
        b[o] = ((v ushr 8) and 0xff).toByte()
        b[o + 1] = (v and 0xff).toByte()
    }

    fun be32(b: ByteArray, o: Int, v: Long) {
        b[o] = ((v ushr 24) and 0xff).toByte()
        b[o + 1] = ((v ushr 16) and 0xff).toByte()
        b[o + 2] = ((v ushr 8) and 0xff).toByte()
        b[o + 3] = (v and 0xff).toByte()
    }

    private fun tag(img: ByteArray, off: Int, id: Int) {
        le16(img, off, id)
    }

    private fun shortAd(b: ByteArray, o: Int, rawLen: Long, block: Long) {
        le32(b, o, rawLen)
        le32(b, o + 4, block)
    }

    private fun longAd(b: ByteArray, o: Int, len: Long, block: Long, part: Int) {
        le32(b, o, len)
        le32(b, o + 4, block)
        le16(b, o + 8, part)
    }

    private fun writeFe261(
        img: ByteArray,
        absSector: Int,
        fileType: Int,
        infoLen: Long,
        adType: Int,
        adBytes: ByteArray
    ) {
        val o = absSector * B
        tag(img, o, 261)
        img[o + 27] = fileType.toByte()
        le16(img, o + 34, adType)
        le64(img, o + 56, infoLen)
        le32(img, o + 168, 0)
        le32(img, o + 172, adBytes.size.toLong())
        adBytes.copyInto(img, o + 176)
    }

    private fun writeFe266(
        img: ByteArray,
        absSector: Int,
        fileType: Int,
        infoLen: Long,
        adType: Int,
        adBytes: ByteArray
    ) {
        val o = absSector * B
        tag(img, o, 266)
        img[o + 27] = fileType.toByte()
        le16(img, o + 34, adType)
        le64(img, o + 56, infoLen)
        le32(img, o + 208, 0)
        le32(img, o + 212, adBytes.size.toLong())
        adBytes.copyInto(img, o + 216)
    }

    private fun writeFid(
        img: ByteArray,
        absOff: Int,
        name: String,
        isDir: Boolean,
        block: Long,
        part: Int,
        multi: Boolean = false
    ): Int {
        tag(img, absOff, 257)
        var ch = 0
        if (isDir) ch = ch or 0x02
        if (multi) ch = ch or 0x80
        img[absOff + 18] = ch.toByte()
        val nameBytes = byteArrayOf(8) + name.toByteArray(Charsets.ISO_8859_1)
        img[absOff + 19] = nameBytes.size.toByte()
        longAd(img, absOff + 20, 2048, block, part)
        le16(img, absOff + 36, 0)
        nameBytes.copyInto(img, absOff + 38)
        return (38 + nameBytes.size + 3) and -4
    }

    fun buildUdf(metadata: Boolean, brokenPrimary: Boolean = false): ByteArray {
        val img = ByteArray(320 * B)
        // Main volume descriptor sequence at sector 32.
        tag(img, 32 * B, 1)
        tag(img, 33 * B, 5)
        le16(img, 33 * B + 22, 0)
        le32(img, 33 * B + 188, 64)
        le32(img, 33 * B + 192, 100)
        val lvd = 34 * B
        tag(img, lvd, 6)
        le32(img, lvd + 212, B.toLong())
        val domain = "*OSTA UDF Compliant".toByteArray(Charsets.ISO_8859_1)
        domain.copyInto(img, lvd + 216)
        le32(img, lvd + 248, B.toLong())
        le32(img, lvd + 252, 0)
        if (!metadata) {
            le16(img, lvd + 256, 0)
            le32(img, lvd + 264, 6)
            le32(img, lvd + 268, 1)
            img[lvd + 440] = 1
            img[lvd + 441] = 6
            le16(img, lvd + 442, 1)
            le16(img, lvd + 444, 0)
        } else {
            le16(img, lvd + 256, 1)
            le32(img, lvd + 264, 70)
            le32(img, lvd + 268, 2)
            img[lvd + 440] = 1
            img[lvd + 441] = 6
            le16(img, lvd + 442, 1)
            le16(img, lvd + 444, 0)
            val m = lvd + 446
            img[m] = 2
            img[m + 1] = 64
            val ident = "*UDF Metadata Partition".toByteArray(Charsets.ISO_8859_1)
            ident.copyInto(img, m + 5)
            le16(img, m + 36, 1)
            le16(img, m + 38, 0)
            le32(img, m + 40, if (brokenPrimary) 21L else 0L)
            le32(img, m + 44, 20L)
            le32(img, m + 48, 0xffffffffL)
            le32(img, m + 52, 32)
            le16(img, m + 56, 32)
            img[m + 58] = 1
        }
        tag(img, 35 * B, 8)
        tag(img, 256 * B, 2)
        le32(img, 256 * B + 16, 4L * B)
        le32(img, 256 * B + 20, 32)

        if (!metadata) {
            val base = 64
            // FSD -> root FE -> directory, files in the physical partition.
            tag(img, (base + 0) * B, 256)
            longAd(img, (base + 0) * B + 400, B.toLong(), 1, 0)
            val dirOff = (base + 2) * B
            var p = dirOff
            p += writeFid(img, p, "HELLO.TXT", false, 3, 0)
            p += writeFid(img, p, "LONG.BIN", false, 5, 0)
            p += writeFid(img, p, "SPARSE.BIN", false, 8, 0)
            p += writeFid(img, p, "EMBED.TXT", false, 10, 0)
            val dirLen = (p - dirOff).toLong()
            writeFe261(img, base + 1, 4, dirLen, 0, ByteArray(8).also { shortAd(it, 0, dirLen, 2) })
            val hello = "Hello UDF!".toByteArray(Charsets.ISO_8859_1)
            writeFe261(
                img, base + 3, 5, hello.size.toLong(), 0,
                ByteArray(8).also { shortAd(it, 0, hello.size.toLong(), 4) }
            )
            hello.copyInto(img, (base + 4) * B)
            val longAdBytes = ByteArray(16)
            shortAd(longAdBytes, 0, 4, 6)
            shortAd(longAdBytes, 8, 4, 7)
            writeFe261(img, base + 5, 5, 8, 0, longAdBytes)
            "AAAA".toByteArray(Charsets.ISO_8859_1).copyInto(img, (base + 6) * B)
            "BBBB".toByteArray(Charsets.ISO_8859_1).copyInto(img, (base + 7) * B)
            val sparseAd = ByteArray(16)
            shortAd(sparseAd, 0, 4, 9)
            shortAd(sparseAd, 8, (1L shl 30) or 4L, 10)
            writeFe261(img, base + 8, 5, 8, 0, sparseAd)
            "WXYZ".toByteArray(Charsets.ISO_8859_1).copyInto(img, (base + 9) * B)
            val embedded = "EMBEDDED".toByteArray(Charsets.ISO_8859_1)
            writeFe261(img, base + 10, 5, embedded.size.toLong(), 3, embedded)
        } else {
            val content = "META OK!".toByteArray(Charsets.ISO_8859_1)
            fun writeMetaTree(feBlock: Int, base: Int, dataBlock: Int) {
                val abs = 64
                // Metadata file FE in the physical partition.
                val metaFeAd = ByteArray(8).also { shortAd(it, 0, 4L * B, base.toLong()) }
                writeFe266(img, abs + feBlock, 5, 4L * B, 0, metaFeAd)
                tag(img, (abs + base) * B, 256)
                longAd(img, (abs + base) * B + 400, B.toLong(), 1, 1)
                val dirOff = (abs + base + 2) * B
                val fidLen = writeFid(img, dirOff, "DATA.BIN", false, 3, 1)
                writeFe261(
                    img, abs + base + 1, 4, fidLen.toLong(), 0,
                    ByteArray(8).also { shortAd(it, 0, fidLen.toLong(), 2) }
                )
                val fileAd = ByteArray(16)
                longAd(fileAd, 0, content.size.toLong(), dataBlock.toLong(), 0)
                writeFe266(img, abs + base + 3, 5, content.size.toLong(), 1, fileAd)
                content.copyInto(img, (abs + dataBlock) * B)
            }
            writeMetaTree(0, 1, 10)
            writeMetaTree(20, 11, 30)
        }
        return img
    }

    fun buildIso(content: ByteArray): ByteArray {
        val img = ByteArray(64 * B)
        val pvd = 16 * B
        img[pvd] = 1
        "CD001".toByteArray(Charsets.ISO_8859_1).copyInto(img, pvd + 1)
        le16(img, pvd + 128, B)

        fun dirRecord(name: ByteArray, lba: Long, len: Long, isDir: Boolean): ByteArray {
            val size = (33 + name.size + 1) and 1.inv()
            val rec = ByteArray(size)
            rec[0] = size.toByte()
            le32(rec, 2, lba)
            le32(rec, 10, len)
            rec[25] = if (isDir) 0x02 else 0
            le16(rec, 28, 1)
            rec[32] = name.size.toByte()
            name.copyInto(rec, 33)
            return rec
        }

        val dot = dirRecord(byteArrayOf(0), 20, 0, true)
        val dotdot = dirRecord(byteArrayOf(1), 20, 0, true)
        val fileName = "FILE.TXT;1".toByteArray(Charsets.ISO_8859_1)
        val fileRec = dirRecord(fileName, 21, content.size.toLong(), false)
        val dirBytes = dot + dotdot + fileRec
        val dirLen = dirBytes.size.toLong()
        // Patch root directory record with real size.
        val rootRec = dirRecord(byteArrayOf(0), 20, dirLen, true)
        System.arraycopy(rootRec, 0, img, pvd + 156, rootRec.size)
        dirBytes.copyInto(img, 20 * B)
        content.copyInto(img, 21 * B)
        return img
    }

    private fun streamEntry(pid: Int, coding: Int, lang: String): ByteArray {
        val e = ByteArray(16)
        e[0] = 9
        e[1] = 1
        be16(e, 2, pid)
        e[10] = 5
        e[11] = coding.toByte()
        if (coding in 0x90..0x91) {
            lang.toByteArray(Charsets.ISO_8859_1).copyInto(e, 12, 0, 3)
        } else {
            e[12] = 0x61
            lang.toByteArray(Charsets.ISO_8859_1).copyInto(e, 13, 0, 3)
        }
        return e
    }

    fun buildMpls(
        items: List<Triple<String, Long, Long>>,
        audio: List<Pair<Int, String>> = emptyList(),
        pg: List<Pair<Int, String>> = emptyList(),
        marks: List<Pair<Int, Long>> = emptyList()
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteArray(0x28)
        "MPLS".toByteArray().copyInto(header, 0)
        "0200".toByteArray().copyInto(header, 4)
        val listPos = 0x28
        be32(header, 8, listPos.toLong())

        val audioEntries = audio.map { streamEntry(it.first, 0x81, it.second) }
        val pgEntries = pg.map { streamEntry(it.first, 0x90, it.second) }
        val stnLen = 16 + audioEntries.size * 16 + pgEntries.size * 16
        val stn = ByteArray(stnLen)
        be16(stn, 0, stnLen - 2)
        stn[5] = audio.size.toByte()
        stn[6] = pg.size.toByte()
        var sp = 16
        for (e in audioEntries + pgEntries) {
            e.copyInto(stn, sp)
            sp += 16
        }

        val itemBytes = ByteArrayOutputStream()
        for ((clip, inT, outT) in items) {
            val body = ByteArray(32 + stn.size)
            clip.padEnd(5, '\u0000').toByteArray(Charsets.ISO_8859_1).copyInto(body, 0, 0, 5)
            "M2TS".toByteArray(Charsets.ISO_8859_1).copyInto(body, 5)
            be16(body, 9, 1) // connection condition 1, single angle
            body[11] = 0
            be32(body, 12, inT)
            be32(body, 16, outT)
            stn.copyInto(body, 32)
            val len = ByteArray(2)
            be16(len, 0, body.size)
            itemBytes.write(len)
            itemBytes.write(body)
        }
        val itemData = itemBytes.toByteArray()
        val listLen = 6 + itemData.size
        val list = ByteArray(4 + listLen)
        be32(list, 0, listLen.toLong())
        be16(list, 4, 0)
        be16(list, 6, items.size)
        be16(list, 8, 0)
        itemData.copyInto(list, 10)

        val markPos = listPos + list.size
        be32(header, 12, markPos.toLong())
        val markCount = marks.size
        val markLen = 2 + markCount * 14
        val markData = ByteArray(4 + markLen)
        be32(markData, 0, markLen.toLong())
        be16(markData, 4, markCount)
        var mp = 6
        for ((ref, time) in marks) {
            markData[mp + 1] = 1
            be16(markData, mp + 2, ref)
            be32(markData, mp + 4, time)
            be16(markData, mp + 8, 0xffff)
            mp += 14
        }
        out.write(header)
        out.write(list)
        out.write(markData)
        return out.toByteArray()
    }

    fun resource(name: String): ByteArray =
        requireNotNull(TestDiscs::class.java.getResourceAsStream("/disc/$name")) { "missing $name" }
            .use { it.readBytes() }
}
