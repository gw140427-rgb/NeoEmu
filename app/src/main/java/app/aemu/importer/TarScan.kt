/* NeoEmu, 2026-12-16: list a tar by its headers alone. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.importer

import java.nio.ByteBuffer

/**
 * The members of a tar that can be read in place, found by seeking from header to header.
 *
 * A Samsung AP_*.tar.md5 is several gigabytes of `.img.lz4` members. Listing it through a
 * [org.apache.commons.compress.archivers.tar.TarArchiveInputStream] makes the reader walk past every
 * member's data to reach the next header: on a seekable source that walk is only as cheap as the
 * stream's skip, and a buffered stream answers a skip smaller than its buffer by discarding bytes it
 * already read - so the "scan" of an AP tar could pump gigabytes with no progress shown and no cancel
 * check inside it, twice (once for the partition-choice plan, once for the decode-ahead), before the
 * import loop itself started. The screen sat on the AP file name and the log on "import: opening ...",
 * which read as a hang.
 *
 * Here each 512-byte header is read at its offset and the next header is one seek away, so listing an
 * AP tar is a few dozen small reads however large its members are. Anything this does not understand
 * (a header that is not ustar/GNU, a size it cannot parse, a member running past the end) returns
 * null and the caller falls back to the stream listing, which then says what is wrong with the file.
 */
internal object TarScan {

    /** One member: its name as the tar spells it, where its data starts, and what kind of entry it is. */
    class Entry(
        val name: String,
        val size: Long,
        val dataOffset: Long,
        val typeFlag: Byte,
    ) {
        /** A regular file ('0' or the pre-POSIX '\0'). */
        val isFile: Boolean get() = typeFlag == '0'.code.toByte() || typeFlag == 0.toByte()
        val isDirectory: Boolean get() = typeFlag == '5'.code.toByte()
        val isSymbolicLink: Boolean get() = typeFlag == '2'.code.toByte()
        val isLink: Boolean get() = typeFlag == '1'.code.toByte()
    }

    private const val BLOCK = 512L

    /**
     * Every member of the tar behind [src], or null when a header is not understood. [onEntry] is
     * called for each member found (progress / cancel polling); throwing from it stops the scan.
     * A trailing md5 line (Odin's `.tar.md5`) after the end-of-archive blocks is ignored, as is
     * padding: the scan stops at the first all-zero header, like every tar reader.
     */
    fun scan(src: RandomSource, onEntry: (Entry) -> Unit = {}): List<Entry>? {
        val out = ArrayList<Entry>()
        var pos = 0L
        var longName: String? = null
        var paxPath: String? = null
        while (pos + BLOCK <= src.size) {
            val header = ByteArray(BLOCK.toInt())
            src.read(pos, ByteBuffer.wrap(header))
            if (header.all { it == 0.toByte() }) break
            // ustar magic at 257 ("ustar\0" POSIX, "ustar " GNU); a pre-POSIX v7 tar has none and is
            // left to the stream reader, whose idea of it is older than this scan
            if (!header.copyOfRange(257, 262).contentEquals("ustar".toByteArray(Charsets.US_ASCII))) return null
            val size = parseSize(header) ?: return null
            val dataOffset = pos + BLOCK
            if (size < 0 || dataOffset + size > src.size) return null
            val type = header[156]
            val name = longName ?: paxPath ?: headerName(header)
            longName = null
            paxPath = null
            when (type) {
                // GNU long name / long link: the member's data is the next member's name
                'L'.code.toByte(), 'K'.code.toByte() -> {
                    if (size > (1L shl 20)) return null
                    val raw = ByteArray(size.toInt())
                    src.read(dataOffset, ByteBuffer.wrap(raw))
                    if (type == 'L'.code.toByte()) longName = raw.toString(Charsets.UTF_8).trimEnd('\u0000')
                }
                // pax extended header: "path=" renames the next member, the rest is metadata
                'x'.code.toByte(), 'g'.code.toByte() -> {
                    if (size > (1L shl 20)) return null
                    val raw = ByteArray(size.toInt())
                    src.read(dataOffset, ByteBuffer.wrap(raw))
                    if (type == 'x'.code.toByte()) paxPath = paxValue(raw, "path")
                }
                else -> {
                    if (name.isEmpty()) return null
                    val entry = Entry(name, size, dataOffset, type)
                    out.add(entry)
                    onEntry(entry)
                }
            }
            pos = dataOffset + ((size + BLOCK - 1) / BLOCK) * BLOCK
        }
        return out
    }

    /** The ustar name: the prefix field (345..500) joined to the name field (0..100) when present. */
    private fun headerName(header: ByteArray): String {
        val name = field(header, 0, 100)
        val prefix = field(header, 345, 155)
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    private fun field(header: ByteArray, at: Int, len: Int): String {
        var end = at
        while (end < at + len && header[end] != 0.toByte()) end++
        return header.copyOfRange(at, end).toString(Charsets.UTF_8)
    }

    /**
     * The size field (124..136): octal, space/NUL padded, or base-256 (first byte's high bit set)
     * for members past 8 GiB. Null when neither parses.
     */
    private fun parseSize(header: ByteArray): Long? {
        if (header[124].toInt() and 0x80 != 0) {
            var value = (header[124].toInt() and 0x7f).toLong()
            for (i in 125 until 136) {
                value = (value shl 8) or (header[i].toInt() and 0xff).toLong()
                if (value < 0) return null
            }
            return value
        }
        val text = field(header, 124, 12).trim()
        if (text.isEmpty()) return 0L
        return text.toLongOrNull(8)
    }

    /** One "key=value" of a pax header body ("<len> key=value\n" records), or null. */
    private fun paxValue(raw: ByteArray, key: String): String? {
        var at = 0
        while (at < raw.size) {
            var space = -1
            for (i in at until raw.size) if (raw[i] == ' '.code.toByte()) { space = i; break }
            if (space < 0) return null
            val len = raw.copyOfRange(at, space).toString(Charsets.US_ASCII).toIntOrNull() ?: return null
            if (len <= 0 || at + len > raw.size) return null
            val record = raw.copyOfRange(space + 1, at + len).toString(Charsets.UTF_8).trimEnd('\n')
            if (record.startsWith("$key=")) return record.substring(key.length + 1)
            at += len
        }
        return null
    }
}
