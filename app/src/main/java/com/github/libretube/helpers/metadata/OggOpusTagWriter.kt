package com.github.libretube.helpers.metadata

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/**
 * Writes Vorbis comments into the `OpusTags` header of Ogg Opus files (RFC 7845), the standard
 * way to tag .opus files. The cover art is stored as `METADATA_BLOCK_PICTURE`.
 *
 * The audio pages are copied unchanged, except for their sequence numbers and checksums, which
 * have to be updated if the new tags need a different number of pages.
 */
object OggOpusTagWriter {
    private const val PAGE_HEADER_SIZE = 27
    private const val MAX_SEGMENTS_PER_PAGE = 255
    private const val MAX_SEGMENT_SIZE = 255

    private const val FLAG_CONTINUED_PACKET = 0x01

    private val OPUS_HEAD = "OpusHead".toByteArray(Charsets.US_ASCII)
    private val OPUS_TAGS = "OpusTags".toByteArray(Charsets.US_ASCII)

    // comments that are replaced by the new tags
    private val REPLACED_FIELDS = setOf(
        "TITLE", "ARTIST", "ALBUMARTIST", "DATE", "COMMENT", "DESCRIPTION", "PURL", "ENCODER",
        "METADATA_BLOCK_PICTURE"
    )

    // FLAC picture type of a front cover
    private const val PICTURE_TYPE_FRONT_COVER = 3

    private class Page(
        val headerType: Int,
        val granulePosition: Long,
        val serialNumber: Int,
        val segments: IntArray,
        val data: ByteArray
    )

    /**
     * Writes [input] with the given [tags] to [output].
     *
     * @throws IOException if [input] isn't a valid Ogg Opus file
     */
    fun write(input: Path, output: Path, tags: MediaTags) {
        BufferedInputStream(Files.newInputStream(input)).use { inputStream ->
            BufferedOutputStream(Files.newOutputStream(output)).use { outputStream ->
                write(inputStream, outputStream, tags)
            }
        }
    }

    private fun write(input: InputStream, output: OutputStream, tags: MediaTags) {
        val dataInput = DataInputStream(input)

        // the first page contains the OpusHead packet only
        val headPage = readPage(dataInput) ?: throw IOException("Empty file")
        if (!headPage.data.startsWithBytes(OPUS_HEAD)) throw IOException("Not an Ogg Opus file")
        val serialNumber = headPage.serialNumber

        // the OpusTags packet might span multiple pages, the first audio data starts on a new page
        val tagsPacket = ByteArrayOutputStream()
        var pagesRead = 1
        while (true) {
            val page = readPage(dataInput) ?: throw IOException("Missing OpusTags header")
            pagesRead++
            if (page.serialNumber != serialNumber) throw IOException("Multiplexed streams are not supported")
            tagsPacket.write(page.data)
            val lastSegment = page.segments.lastOrNull() ?: throw IOException("Empty page")
            if (lastSegment < MAX_SEGMENT_SIZE) {
                // the packet ends on this page, the OpusTags packet must be the only packet on it
                if (page.segments.dropLast(1).any { it < MAX_SEGMENT_SIZE }) {
                    throw IOException("Unexpected packet after OpusTags")
                }
                break
            }
        }
        val oldTags = tagsPacket.toByteArray()
        if (!oldTags.startsWithBytes(OPUS_TAGS)) throw IOException("Missing OpusTags header")

        val newTags = buildTagsPacket(oldTags, tags)

        var sequenceNumber = 0
        writePage(output, headPage, sequenceNumber++)
        for (page in paginate(newTags, serialNumber)) {
            writePage(output, page, sequenceNumber++)
        }

        // copy the audio pages with updated sequence numbers
        while (true) {
            val page = readPage(dataInput) ?: break
            writePage(output, page, if (page.serialNumber == serialNumber) sequenceNumber++ else 0)
        }
    }

    private fun buildTagsPacket(oldPacket: ByteArray, tags: MediaTags): ByteArray {
        val buffer = ByteBuffer.wrap(oldPacket).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(OPUS_TAGS.size)
        val vendor = ByteArray(buffer.int).also { buffer.get(it) }

        // keep existing comments that aren't replaced by the new tags
        val comments = mutableListOf<ByteArray>()
        val count = buffer.int
        repeat(count) {
            val comment = ByteArray(buffer.int).also { buffer.get(it) }
            val field = String(comment, Charsets.UTF_8).substringBefore('=').uppercase()
            if (field !in REPLACED_FIELDS) comments.add(comment)
        }

        fun add(field: String, value: String?) {
            if (value.isNullOrBlank()) return
            comments.add("$field=$value".toByteArray(Charsets.UTF_8))
        }
        add("TITLE", tags.title)
        add("ARTIST", tags.artist)
        add("ALBUMARTIST", tags.artist)
        add("DATE", tags.date)
        add("COMMENT", tags.url)
        add("PURL", tags.url)
        add("DESCRIPTION", tags.description)
        add("ENCODER", tags.encoder)
        tags.coverJpeg?.let {
            add("METADATA_BLOCK_PICTURE", Base64.getEncoder().encodeToString(buildPictureBlock(it)))
        }

        val output = ByteArrayOutputStream()
        output.write(OPUS_TAGS)
        output.write(int32LittleEndian(vendor.size))
        output.write(vendor)
        output.write(int32LittleEndian(comments.size))
        for (comment in comments) {
            output.write(int32LittleEndian(comment.size))
            output.write(comment)
        }
        return output.toByteArray()
    }

    /**
     * Picture block as defined by the FLAC format, which is also used for Vorbis comments.
     */
    private fun buildPictureBlock(jpeg: ByteArray): ByteArray {
        val (width, height) = jpegDimensions(jpeg) ?: (0 to 0)
        val mimeType = "image/jpeg".toByteArray(Charsets.US_ASCII)
        val buffer = ByteBuffer.allocate(32 + mimeType.size + jpeg.size) // big endian
        buffer.putInt(PICTURE_TYPE_FRONT_COVER)
        buffer.putInt(mimeType.size)
        buffer.put(mimeType)
        buffer.putInt(0) // description length
        buffer.putInt(width)
        buffer.putInt(height)
        buffer.putInt(24) // color depth
        buffer.putInt(0) // number of colors, 0 for non indexed images
        buffer.putInt(jpeg.size)
        buffer.put(jpeg)
        return buffer.array()
    }

    /**
     * Reads the width and height from the start of frame marker of a JPEG image.
     */
    internal fun jpegDimensions(jpeg: ByteArray): Pair<Int, Int>? {
        var index = 2
        while (index + 9 < jpeg.size) {
            if (jpeg[index].toInt() and 0xFF != 0xFF) return null
            val marker = jpeg[index + 1].toInt() and 0xFF
            val length = ((jpeg[index + 2].toInt() and 0xFF) shl 8) or (jpeg[index + 3].toInt() and 0xFF)
            // SOF0 - SOF15, except DHT (C4), JPG (C8) and DAC (CC)
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                val height = ((jpeg[index + 5].toInt() and 0xFF) shl 8) or (jpeg[index + 6].toInt() and 0xFF)
                val width = ((jpeg[index + 7].toInt() and 0xFF) shl 8) or (jpeg[index + 8].toInt() and 0xFF)
                return width to height
            }
            index += 2 + length
        }
        return null
    }

    /**
     * Splits a header packet into pages. Header pages have a granule position of 0 on the page on
     * which the packet ends, and -1 on pages on which no packet ends.
     */
    private fun paginate(packet: ByteArray, serialNumber: Int): List<Page> {
        // lacing values: n segments of 255 bytes and a final segment with the remaining bytes
        val lacing = IntArray(packet.size / MAX_SEGMENT_SIZE + 1) { MAX_SEGMENT_SIZE }
        lacing[lacing.lastIndex] = packet.size % MAX_SEGMENT_SIZE

        val pages = mutableListOf<Page>()
        var segmentIndex = 0
        var dataOffset = 0
        while (segmentIndex < lacing.size) {
            val segments = lacing.copyOfRange(
                segmentIndex,
                minOf(segmentIndex + MAX_SEGMENTS_PER_PAGE, lacing.size)
            )
            val dataSize = segments.sum()
            val isLastPage = segmentIndex + segments.size == lacing.size
            pages.add(
                Page(
                    headerType = if (segmentIndex > 0) FLAG_CONTINUED_PACKET else 0,
                    granulePosition = if (isLastPage) 0L else -1L,
                    serialNumber = serialNumber,
                    segments = segments,
                    data = packet.copyOfRange(dataOffset, dataOffset + dataSize)
                )
            )
            segmentIndex += segments.size
            dataOffset += dataSize
        }
        return pages
    }

    private fun readPage(input: DataInputStream): Page? {
        val header = ByteArray(PAGE_HEADER_SIZE)
        try {
            input.readFully(header)
        } catch (_: EOFException) {
            return null
        }
        if (!header.startsWithBytes("OggS".toByteArray(Charsets.US_ASCII))) {
            throw IOException("Invalid Ogg page")
        }
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val headerType = header[5].toInt() and 0xFF
        val granulePosition = buffer.getLong(6)
        val serialNumber = buffer.getInt(14)
        val segmentCount = header[26].toInt() and 0xFF
        val segments = IntArray(segmentCount)
        for (i in 0 until segmentCount) segments[i] = input.readUnsignedByte()
        val data = ByteArray(segments.sum())
        input.readFully(data)
        return Page(headerType, granulePosition, serialNumber, segments, data)
    }

    private fun writePage(output: OutputStream, page: Page, sequenceNumber: Int) {
        val header = ByteBuffer.allocate(PAGE_HEADER_SIZE + page.segments.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        header.put("OggS".toByteArray(Charsets.US_ASCII))
        header.put(0) // version
        header.put(page.headerType.toByte())
        header.putLong(page.granulePosition)
        header.putInt(page.serialNumber)
        header.putInt(sequenceNumber)
        header.putInt(0) // checksum, calculated below
        header.put(page.segments.size.toByte())
        page.segments.forEach { header.put(it.toByte()) }

        val headerBytes = header.array()
        var crc = OggCrc.update(0, headerBytes)
        crc = OggCrc.update(crc, page.data)
        ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN).putInt(22, crc)

        output.write(headerBytes)
        output.write(page.data)
    }

    private fun int32LittleEndian(value: Int) =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun ByteArray.startsWithBytes(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        return prefix.indices.all { this[it] == prefix[it] }
    }

    /**
     * CRC-32 as used by Ogg: polynomial 0x04c11db7, initial value 0, no reflection.
     */
    private object OggCrc {
        private val TABLE = IntArray(256) { index ->
            var crc = index shl 24
            repeat(8) {
                crc = if (crc and 0x80000000.toInt() != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
            crc
        }

        fun update(crc: Int, data: ByteArray): Int {
            var result = crc
            for (byte in data) {
                result = (result shl 8) xor TABLE[((result ushr 24) xor (byte.toInt() and 0xFF)) and 0xFF]
            }
            return result
        }
    }
}
