package com.github.libretube.helpers.metadata

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Writes iTunes style metadata (`moov/udta/meta/ilst`) into MP4/M4A files, the format that is
 * also written by e.g. mp4v2, ffmpeg and iTunes and understood by practically all media players.
 *
 * The media data is copied unchanged. As the `moov` box changes its size, all absolute file
 * offsets that point behind it (chunk offsets of regular MP4 files, base data offsets and
 * random access entries of fragmented MP4 files) are updated accordingly.
 */
object Mp4TagWriter {
    private const val HEADER_SIZE = 8
    private const val LARGE_HEADER_SIZE = 16

    // boxes that only contain other boxes and might contain boxes with absolute file offsets
    private val CONTAINER_BOXES = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "moof", "traf", "mvex", "edts", "dinf", "mfra"
    )

    private const val DATA_TYPE_UTF8 = 1
    private const val DATA_TYPE_JPEG = 13

    // iTunes limits the short description to 255 characters, the full text goes into `ldes`
    private const val SHORT_DESCRIPTION_LENGTH = 255

    private class Box(val type: String, val start: Long, val headerSize: Int, val size: Long) {
        val end get() = start + size
        val contentStart get() = start + headerSize
    }

    /**
     * Writes [input] with the given [tags] to [output].
     *
     * @throws IOException if [input] isn't a valid MP4 file
     */
    fun write(input: Path, output: Path, tags: MediaTags) {
        RandomAccessFile(input.toFile(), "r").use { file ->
            val channel = file.channel
            val topLevelBoxes = readBoxes(channel, 0, channel.size())
            val moov = topLevelBoxes.singleOrNull { it.type == "moov" }
                ?: throw IOException("Not an MP4 file: no or multiple moov boxes")

            val moovContent = readBytes(channel, moov.contentStart, moov.size - moov.headerSize)
            val newMoov = buildMoov(moovContent, tags)
            val delta = newMoov.size - moov.size

            // update absolute offsets that point behind the start of the moov box
            val patchedMoov = patchOffsets(newMoov, 0, newMoov.size, moov.start, delta)

            Files.newByteChannel(
                output,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            ).use { out ->
                for (box in topLevelBoxes) {
                    if (box === moov) {
                        writeFully(out, ByteBuffer.wrap(patchedMoov))
                    } else if (box.type == "moof" || box.type == "mfra") {
                        val content = readBytes(channel, box.start, box.size)
                        writeFully(
                            out,
                            ByteBuffer.wrap(patchOffsets(content, 0, content.size, moov.start, delta))
                        )
                    } else {
                        copyRange(channel, box.start, box.size, out)
                    }
                }
            }
        }
    }

    private fun readBoxes(channel: FileChannel, start: Long, end: Long): List<Box> {
        val boxes = mutableListOf<Box>()
        var position = start
        while (position + HEADER_SIZE <= end) {
            val header = readBytes(channel, position, minOf(LARGE_HEADER_SIZE.toLong(), end - position))
            val buffer = ByteBuffer.wrap(header)
            var size = buffer.int.toLong() and 0xFFFFFFFFL
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            var headerSize = HEADER_SIZE
            when (size) {
                1L -> {
                    if (header.size < LARGE_HEADER_SIZE) throw IOException("Truncated box $type")
                    size = buffer.getLong(HEADER_SIZE)
                    headerSize = LARGE_HEADER_SIZE
                }
                // the box extends to the end of the file
                0L -> size = end - position
            }
            if (size < headerSize || position + size > end) {
                throw IOException("Invalid size of box $type at $position")
            }
            boxes.add(Box(type, position, headerSize, size))
            position += size
        }
        if (position != end) throw IOException("Trailing data after the last box")
        return boxes
    }

    /**
     * Rebuilds the moov box: existing `udta/meta` boxes are replaced by the new metadata, all
     * other boxes are kept unchanged.
     */
    private fun buildMoov(moovContent: ByteArray, tags: MediaTags): ByteArray {
        val children = splitBoxes(moovContent)
        val udtaChildren = children.filter { it.first == "udta" }
            .flatMap { splitBoxes(it.second.copyOfRange(HEADER_SIZE, it.second.size)) }
            .filter { it.first != "meta" }

        val udtaContent = ByteArrayOutputStream()
        udtaChildren.forEach { udtaContent.write(it.second) }
        udtaContent.write(buildMeta(tags))

        val moovBody = ByteArrayOutputStream()
        children.filter { it.first != "udta" }.forEach { moovBody.write(it.second) }
        moovBody.write(box("udta", udtaContent.toByteArray()))

        return box("moov", moovBody.toByteArray())
    }

    /**
     * Splits the given content into its boxes, returns pairs of box type and raw box bytes.
     * Boxes with 64 bit sizes are converted to boxes with 32 bit sizes if possible.
     */
    private fun splitBoxes(content: ByteArray): List<Pair<String, ByteArray>> {
        val result = mutableListOf<Pair<String, ByteArray>>()
        val buffer = ByteBuffer.wrap(content)
        var position = 0
        while (position + HEADER_SIZE <= content.size) {
            var size = buffer.getInt(position).toLong() and 0xFFFFFFFFL
            val type = String(content, position + 4, 4, Charsets.ISO_8859_1)
            var headerSize = HEADER_SIZE
            if (size == 1L) {
                size = buffer.getLong(position + HEADER_SIZE)
                headerSize = LARGE_HEADER_SIZE
            } else if (size == 0L) {
                size = (content.size - position).toLong()
            }
            if (size < headerSize || position + size > content.size) {
                throw IOException("Invalid size of box $type")
            }
            val body = content.copyOfRange(position + headerSize, position + size.toInt())
            result.add(type to box(type, body))
            position += size.toInt()
        }
        return result
    }

    private fun buildMeta(tags: MediaTags): ByteArray {
        val ilst = ByteArrayOutputStream()
        ilst.write(textItem("©nam", tags.title))
        ilst.write(textItem("©ART", tags.artist))
        ilst.write(textItem("aART", tags.artist))
        tags.date?.let { ilst.write(textItem("©day", it)) }
        tags.url?.let { ilst.write(textItem("©cmt", it)) }
        tags.description?.takeIf { it.isNotBlank() }?.let {
            ilst.write(textItem("desc", it.take(SHORT_DESCRIPTION_LENGTH)))
            ilst.write(textItem("ldes", it))
        }
        tags.encoder?.let { ilst.write(textItem("©too", it)) }
        tags.coverJpeg?.let { ilst.write(dataItem("covr", DATA_TYPE_JPEG, it)) }

        val hdlr = ByteArrayOutputStream()
        DataOutputStream(hdlr).apply {
            writeInt(0) // version and flags
            writeInt(0) // pre_defined
            write("mdir".toByteArray(Charsets.ISO_8859_1)) // handler type
            write("appl".toByteArray(Charsets.ISO_8859_1)) // reserved, as written by iTunes
            writeInt(0)
            writeInt(0)
            writeByte(0) // empty name
        }

        val meta = ByteArrayOutputStream()
        DataOutputStream(meta).writeInt(0) // version and flags of the meta full box
        meta.write(box("hdlr", hdlr.toByteArray()))
        meta.write(box("ilst", ilst.toByteArray()))
        return box("meta", meta.toByteArray())
    }

    private fun textItem(type: String, value: String) =
        dataItem(type, DATA_TYPE_UTF8, value.toByteArray(Charsets.UTF_8))

    private fun dataItem(type: String, dataType: Int, value: ByteArray): ByteArray {
        val data = ByteArrayOutputStream()
        DataOutputStream(data).apply {
            writeInt(dataType) // version (0) and data type
            writeInt(0) // locale
            write(value)
        }
        return box(type, box("data", data.toByteArray()))
    }

    private fun box(type: String, body: ByteArray): ByteArray {
        val output = ByteArrayOutputStream(body.size + HEADER_SIZE)
        DataOutputStream(output).apply {
            writeInt(body.size + HEADER_SIZE)
            write(type.toByteArray(Charsets.ISO_8859_1))
            write(body)
        }
        return output.toByteArray()
    }

    /**
     * Adds [delta] to all absolute file offsets within the boxes in [data] between [start] and
     * [end] that point to or behind [threshold].
     */
    private fun patchOffsets(data: ByteArray, start: Int, end: Int, threshold: Long, delta: Long): ByteArray {
        if (delta == 0L) return data
        val buffer = ByteBuffer.wrap(data)
        var position = start
        while (position + HEADER_SIZE <= end) {
            var size = buffer.getInt(position).toLong() and 0xFFFFFFFFL
            val type = String(data, position + 4, 4, Charsets.ISO_8859_1)
            var headerSize = HEADER_SIZE
            if (size == 1L) {
                size = buffer.getLong(position + HEADER_SIZE)
                headerSize = LARGE_HEADER_SIZE
            } else if (size == 0L) {
                size = (end - position).toLong()
            }
            if (size < headerSize || position + size > end) throw IOException("Invalid size of box $type")
            val contentStart = position + headerSize
            val boxEnd = (position + size).toInt()

            when (type) {
                in CONTAINER_BOXES -> patchOffsets(data, contentStart, boxEnd, threshold, delta)
                "stco" -> {
                    val count = buffer.getInt(contentStart + 4)
                    for (i in 0 until count) {
                        val index = contentStart + 8 + i * 4
                        val offset = buffer.getInt(index).toLong() and 0xFFFFFFFFL
                        if (offset >= threshold) {
                            val newOffset = offset + delta
                            if (newOffset > 0xFFFFFFFFL) throw IOException("Chunk offset overflow")
                            buffer.putInt(index, newOffset.toInt())
                        }
                    }
                }
                "co64" -> {
                    val count = buffer.getInt(contentStart + 4)
                    for (i in 0 until count) {
                        val index = contentStart + 8 + i * 8
                        val offset = buffer.getLong(index)
                        if (offset >= threshold) buffer.putLong(index, offset + delta)
                    }
                }
                "tfhd" -> {
                    val flags = buffer.getInt(contentStart) and 0xFFFFFF
                    // base-data-offset-present
                    if (flags and 0x1 != 0) {
                        val index = contentStart + 8
                        val offset = buffer.getLong(index)
                        if (offset >= threshold) buffer.putLong(index, offset + delta)
                    }
                }
                "tfra" -> patchTfra(buffer, contentStart, threshold, delta)
            }
            position = boxEnd
        }
        return data
    }

    private fun patchTfra(buffer: ByteBuffer, contentStart: Int, threshold: Long, delta: Long) {
        val version = buffer.get(contentStart).toInt()
        val lengths = buffer.getInt(contentStart + 8)
        val trafNumberLength = ((lengths shr 4) and 0x3) + 1
        val trunNumberLength = ((lengths shr 2) and 0x3) + 1
        val sampleNumberLength = (lengths and 0x3) + 1
        val count = buffer.getInt(contentStart + 12)

        var index = contentStart + 16
        repeat(count) {
            // skip the time
            index += if (version == 1) 8 else 4
            if (version == 1) {
                val offset = buffer.getLong(index)
                if (offset >= threshold) buffer.putLong(index, offset + delta)
                index += 8
            } else {
                val offset = buffer.getInt(index).toLong() and 0xFFFFFFFFL
                if (offset >= threshold) buffer.putInt(index, (offset + delta).toInt())
                index += 4
            }
            index += trafNumberLength + trunNumberLength + sampleNumberLength
        }
    }

    private fun readBytes(channel: FileChannel, position: Long, length: Long): ByteArray {
        if (length > Int.MAX_VALUE) throw IOException("Box too large")
        val buffer = ByteBuffer.allocate(length.toInt())
        var read = 0
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, position + read)
            if (count < 0) throw IOException("Unexpected end of file")
            read += count
        }
        return buffer.array()
    }

    private fun copyRange(
        channel: FileChannel,
        position: Long,
        length: Long,
        out: java.nio.channels.WritableByteChannel
    ) {
        var transferred = 0L
        while (transferred < length) {
            val count = channel.transferTo(position + transferred, length - transferred, out)
            if (count <= 0) throw IOException("Failed to copy media data")
            transferred += count
        }
    }

    private fun writeFully(out: java.nio.channels.WritableByteChannel, buffer: ByteBuffer) {
        while (buffer.hasRemaining()) out.write(buffer)
    }
}
