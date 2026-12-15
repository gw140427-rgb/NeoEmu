/* NeoEmu, 2026-12-15: I/O helpers the importer's hot paths share, in one place so that a unit test can measure them.
 * GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.importer

import app.aemu.archive.ArcStreams
import app.aemu.archive.NativeArc
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.zip.ZipEntry

/**
 * The stream shapes a firmware import reads millions of bytes through.
 *
 * Both of them were paying a per-call cost the buffering hides:
 *
 *  - a tar is read in 512-byte records ([org.apache.commons.compress.archivers.tar.TarArchiveInputStream] asks its source
 *    for one record at a time), and a tar that came out of a zip entry or out of another archive was handed over with no
 *    buffer of its own, so every record was an inflate call on a 512-byte buffer;
 *  - a zip entry stream from [org.apache.commons.compress.archivers.zip.ZipFile] inflates through a small internal buffer
 *    as well, so [Importer.spillEntry] copied gigabytes through it in small steps.
 *
 * [BUFFER] is 1 MiB: big enough that the syscall / inflate call is a rounding error, small enough to stay off the heap
 * pressure of a phone with 4-6 GB.
 */
internal object ImportIo {
    const val BUFFER = 1 shl 20

    /**
     * [src] as a stream, buffered: the shape a tar, a cpio or a decompressor reads a firmware file through. A tar skips the
     * data of the members it does not read, so a [RandomSource] is asked for a seek instead of every byte being pumped.
     */
    fun stream(src: RandomSource): InputStream = object : InputStream() {
        var pos = 0L
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= src.size) return -1
            val k = minOf(len.toLong(), src.size - pos).toInt()
            src.read(pos, java.nio.ByteBuffer.wrap(b, off, k))
            pos += k
            return k
        }
        override fun skip(n: Long): Long {
            val k = minOf(maxOf(n, 0L), maxOf(src.size - pos, 0L))
            pos += k
            return k
        }
    }.let { BufferedInputStream(it, BUFFER) }

    /**
     * The member a [org.apache.commons.compress.archivers.tar.TarArchiveInputStream] is standing on, as a random-access
     * source over the tar file itself: an Odin tar holds its partition images as they are, so the image is read where it
     * lies instead of being copied out of the tar first (a 4 GiB system.img in a 4 GiB tar, copied a second time).
     * [start] is the reader's byte count when the entry began (`tar.getBytesRead()`), [length] its size.
     */
    fun tarMember(under: RandomSource, start: Long, length: Long): RandomSource = ExtentSource(under, start, length)

    /** [s] itself when it is already buffered (no second copy of every byte), else a buffered view of it. */
    fun buffered(s: InputStream, size: Int = BUFFER): InputStream =
        if (s is BufferedInputStream) s else BufferedInputStream(s, size)

    /**
     * The decoded bytes of one zip entry, read through a raw copy of its compressed data: [method] is the entry's
     * compression method. Null for a method this build cannot decode (an encrypted or an exotic entry), and then the
     * caller has to take the ordinary [org.apache.commons.compress.archivers.zip.ZipFile] path.
     *
     * The raw route exists because it can be read at a byte range of the archive (see [Importer.zipEntryData]): several
     * entries can then be unpacked at the same time, which a [org.apache.commons.compress.archivers.zip.ZipFile]'s own
     * entry streams cannot (one of them seeks the shared channel under a lock).
     */
    fun entryDecoded(method: Int, raw: InputStream): InputStream? = when (method) {
        ZipEntry.STORED -> raw
        ZipEntry.DEFLATED -> ArcStreams.open(NativeArc.DEFLATE, buffered(raw, 1 shl 16))
        BZIP2_METHOD -> ArcStreams.open(NativeArc.BZIP2, buffered(raw, 1 shl 16))
        LZMA_METHOD -> ArcStreams.open(NativeArc.LZMA, buffered(raw, 1 shl 16))
        ZSTD_METHOD -> ArcStreams.open(NativeArc.ZSTD, buffered(raw, 1 shl 16))
        XZ_METHOD -> ArcStreams.open(NativeArc.XZ, buffered(raw, 1 shl 16))
        else -> null
    }

    /** Zip compression method 12 (bzip2), which [ZipEntry] has no constant for. */
    const val BZIP2_METHOD = 12

    /** Zip compression method 14 (LZMA), which [ZipEntry] has no constant for. */
    const val LZMA_METHOD = 14

    /** Zip compression method 93 (Zstandard). */
    const val ZSTD_METHOD = 93

    /** Zip compression method 95 (XZ). */
    const val XZ_METHOD = 95

    /** The methods [entryDecoded] can take; anything else keeps the ordinary zip reader. */
    fun canDecode(method: Int) = method == ZipEntry.STORED || method == ZipEntry.DEFLATED ||
        method == BZIP2_METHOD || method == LZMA_METHOD || method == ZSTD_METHOD || method == XZ_METHOD
}
