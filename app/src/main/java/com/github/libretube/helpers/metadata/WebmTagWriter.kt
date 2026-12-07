package com.github.libretube.helpers.metadata

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.random.Random

/**
 * Writes Matroska tags into WebM files: the title of the segment, `Tags` with the
 * official Matroska tag names and the cover art as `cover.jpg` attachment.
 *
 * The clusters (i.e. the media data) are copied unchanged. All elements in front of the first
 * cluster are rewritten, which moves the clusters, so the positions in the `SeekHead` and `Cues`
 * are updated accordingly.
 */
object WebmTagWriter {
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_SEEK_HEAD = 0x114D9B74L
    private const val ID_SEEK = 0x4DBBL
    private const val ID_SEEK_ID = 0x53ABL
    private const val ID_SEEK_POSITION = 0x53ACL
    private const val ID_VOID = 0xECL
    private const val ID_INFO = 0x1549A966L
    private const val ID_TITLE = 0x7BA9L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_CUES = 0x1C53BB6BL
    private const val ID_CUE_POINT = 0xBBL
    private const val ID_CUE_TRACK_POSITIONS = 0xB7L
    private const val ID_CUE_CLUSTER_POSITION = 0xF1L
    private const val ID_CUE_CODEC_STATE = 0xEAL
    private const val ID_CUE_REFERENCE = 0xDBL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_TAGS = 0x1254C367L
    private const val ID_TAG = 0x7373L
    private const val ID_TARGETS = 0x63C0L
    private const val ID_SIMPLE_TAG = 0x67C8L
    private const val ID_TAG_NAME = 0x45A3L
    private const val ID_TAG_STRING = 0x4487L
    private const val ID_ATTACHMENTS = 0x1941A469L
    private const val ID_ATTACHED_FILE = 0x61A7L
    private const val ID_FILE_NAME = 0x466EL
    private const val ID_FILE_MEDIA_TYPE = 0x4660L
    private const val ID_FILE_DATA = 0x465CL
    private const val ID_FILE_UID = 0x46AEL

    // elements that are replaced by the new metadata
    private val REPLACED_ELEMENTS = setOf(ID_SEEK_HEAD, ID_VOID, ID_TAGS, ID_ATTACHMENTS)

    private const val POSITION_SIZE = 8

    private class Element(val id: Long, val start: Long, val dataStart: Long, val end: Long) {
        val dataSize get() = end - dataStart
    }

    /**
     * Writes [input] with the given [tags] to [output].
     *
     * @throws IOException if [input] isn't a valid WebM file
     */
    fun write(input: Path, output: Path, tags: MediaTags) {
        RandomAccessFile(input.toFile(), "r").use { file ->
            val channel = file.channel
            val topLevel = readElements(channel, 0, channel.size(), allowUnknownSize = true)
            val ebmlHeader = topLevel.firstOrNull()?.takeIf { it.id == ID_EBML }
                ?: throw IOException("Not a WebM file")
            val segment = topLevel.singleOrNull { it.id == ID_SEGMENT }
                ?: throw IOException("Not a WebM file: no or multiple segments")

            val children = readElements(channel, segment.dataStart, segment.end, allowUnknownSize = false)
            val firstCluster = children.indexOfFirst { it.id == ID_CLUSTER }
            if (firstCluster < 0) throw IOException("No clusters found")

            // elements in front of the first cluster are rebuilt, everything else is copied
            val headElements = children.subList(0, firstCluster)
                .filter { it.id !in REPLACED_ELEMENTS }
                .map { element ->
                    val bytes = readBytes(channel, element.start, element.end - element.start)
                    if (element.id == ID_INFO) element to buildInfo(bytes, element, tags) else element to bytes
                }
            val tailElements = children.subList(firstCluster, children.size)
                .filter { it.id !in REPLACED_ELEMENTS }

            val newTags = buildTags(tags)
            val attachments = tags.coverJpeg?.let { buildAttachments(it) }

            // the size of rewritten cues doesn't depend on the positions, as all positions are
            // written with a fixed size
            val placeholderPositions = { _: Long -> 0L }
            fun cuesBytes(element: Element, mapPosition: (Long) -> Long) =
                rewritePositions(readBytes(channel, element.start, element.end - element.start), mapPosition)

            // layout of the new segment: SeekHead, previous head elements, Tags, Attachments, rest
            val seekEntryIds = (headElements.map { it.first.id } + tailElements.map { it.id })
                .filter { it != ID_CLUSTER }
                .distinct() + listOfNotNull(ID_TAGS, attachments?.let { ID_ATTACHMENTS })
            val seekHeadSize = buildSeekHead(seekEntryIds.associateWith { 0L }).size.toLong()

            val newStarts = mutableMapOf<Long, Long>() // old start -> new start (segment relative)
            val newIdPositions = mutableMapOf<Long, Long>() // first new position of element ids
            var position = seekHeadSize
            for ((element, bytes) in headElements) {
                newStarts[element.start] = position
                newIdPositions.putIfAbsent(element.id, position)
                position += if (element.id == ID_CUES) {
                    cuesBytes(element, placeholderPositions).size
                } else {
                    bytes.size
                }
            }
            newIdPositions[ID_TAGS] = position
            position += newTags.size
            if (attachments != null) {
                newIdPositions[ID_ATTACHMENTS] = position
                position += attachments.size
            }
            for (element in tailElements) {
                newStarts[element.start] = position
                newIdPositions.putIfAbsent(element.id, position)
                position += if (element.id == ID_CUES) {
                    cuesBytes(element, placeholderPositions).size.toLong()
                } else {
                    element.end - element.start
                }
            }
            val newSegmentSize = position

            val oldStarts = newStarts.keys.sorted()
            val mapPosition = { oldRelative: Long ->
                val oldAbsolute = segment.dataStart + oldRelative
                val containing = oldStarts.lastOrNull { it <= oldAbsolute }
                    ?: throw IOException("Invalid position $oldRelative")
                newStarts.getValue(containing) + (oldAbsolute - containing)
            }

            Files.newByteChannel(
                output,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            ).use { out ->
                copyRange(channel, ebmlHeader.start, ebmlHeader.end - ebmlHeader.start, out)
                writeFully(out, encodeId(ID_SEGMENT) + encodeSize(newSegmentSize, 8))
                writeFully(out, buildSeekHead(seekEntryIds.associateWith { newIdPositions.getValue(it) }))
                for ((element, bytes) in headElements) {
                    writeFully(out, if (element.id == ID_CUES) cuesBytes(element, mapPosition) else bytes)
                }
                writeFully(out, newTags)
                attachments?.let { writeFully(out, it) }
                for (element in tailElements) {
                    if (element.id == ID_CUES) {
                        writeFully(out, cuesBytes(element, mapPosition))
                    } else {
                        copyRange(channel, element.start, element.end - element.start, out)
                    }
                }
            }
        }
    }

    private fun readElements(
        channel: FileChannel,
        start: Long,
        end: Long,
        allowUnknownSize: Boolean
    ): List<Element> {
        val elements = mutableListOf<Element>()
        var position = start
        while (position < end) {
            val header = readBytes(channel, position, minOf(12L, end - position))
            val (id, idLength) = readVint(header, 0, keepMarker = true)
            val (size, sizeLength) = readVint(header, idLength, keepMarker = false)
            val dataStart = position + idLength + sizeLength
            val isUnknownSize = size == (1L shl (7 * sizeLength)) - 1
            val elementEnd = if (isUnknownSize) {
                if (!allowUnknownSize) throw IOException("Elements with unknown size are not supported")
                end
            } else {
                dataStart + size
            }
            if (elementEnd > end) throw IOException("Truncated element ${id.toString(16)}")
            elements.add(Element(id, position, dataStart, elementEnd))
            position = elementEnd
        }
        return elements
    }

    private fun buildInfo(infoBytes: ByteArray, info: Element, tags: MediaTags): ByteArray {
        val dataOffset = (info.dataStart - info.start).toInt()
        val content = ByteArrayOutputStream()
        for ((id, bytes) in splitElements(infoBytes, dataOffset, infoBytes.size)) {
            if (id != ID_TITLE) content.write(bytes)
        }
        content.write(element(ID_TITLE, tags.title.toByteArray(Charsets.UTF_8)))
        return element(ID_INFO, content.toByteArray())
    }

    private fun buildTags(tags: MediaTags): ByteArray {
        val simpleTags = ByteArrayOutputStream()
        fun add(name: String, value: String?) {
            if (value.isNullOrBlank()) return
            simpleTags.write(
                element(
                    ID_SIMPLE_TAG,
                    element(ID_TAG_NAME, name.toByteArray(Charsets.UTF_8)) +
                        element(ID_TAG_STRING, value.toByteArray(Charsets.UTF_8))
                )
            )
        }
        add("TITLE", tags.title)
        add("ARTIST", tags.artist)
        add("DATE_RELEASED", tags.date)
        add("COMMENT", tags.url)
        add("URL", tags.url)
        add("DESCRIPTION", tags.description)
        add("ENCODER", tags.encoder)

        // empty targets: the tags apply to the whole segment
        val tag = element(ID_TAG, element(ID_TARGETS, ByteArray(0)) + simpleTags.toByteArray())
        return element(ID_TAGS, tag)
    }

    private fun buildAttachments(coverJpeg: ByteArray): ByteArray {
        val file = element(ID_FILE_NAME, "cover.jpg".toByteArray(Charsets.UTF_8)) +
            element(ID_FILE_MEDIA_TYPE, "image/jpeg".toByteArray(Charsets.US_ASCII)) +
            element(ID_FILE_DATA, coverJpeg) +
            element(ID_FILE_UID, uint(Random.nextLong(1, Long.MAX_VALUE), 8))
        return element(ID_ATTACHMENTS, element(ID_ATTACHED_FILE, file))
    }

    private fun buildSeekHead(positions: Map<Long, Long>): ByteArray {
        val content = ByteArrayOutputStream()
        for ((id, position) in positions) {
            content.write(
                element(
                    ID_SEEK,
                    element(ID_SEEK_ID, encodeId(id)) +
                        element(ID_SEEK_POSITION, uint(position, POSITION_SIZE))
                )
            )
        }
        return element(ID_SEEK_HEAD, content.toByteArray())
    }

    /**
     * Rewrites a `Cues` element with all cluster positions mapped by [mapPosition] and written
     * with a fixed size.
     */
    private fun rewritePositions(bytes: ByteArray, mapPosition: (Long) -> Long): ByteArray {
        fun rewrite(start: Int, end: Int): ByteArray {
            val output = ByteArrayOutputStream()
            var position = start
            while (position < end) {
                val (id, idLength) = readVint(bytes, position, keepMarker = true)
                val (size, sizeLength) = readVint(bytes, position + idLength, keepMarker = false)
                val dataStart = position + idLength + sizeLength
                val elementEnd = dataStart + size.toInt()
                if (elementEnd > end) throw IOException("Truncated element ${id.toString(16)}")

                when (id) {
                    ID_CUE_POINT, ID_CUE_TRACK_POSITIONS, ID_CUE_REFERENCE -> {
                        output.write(element(id, rewrite(dataStart, elementEnd)))
                    }
                    ID_CUE_CLUSTER_POSITION, ID_CUE_CODEC_STATE -> {
                        val value = (dataStart until elementEnd)
                            .fold(0L) { acc, index -> (acc shl 8) or (bytes[index].toLong() and 0xFF) }
                        // a codec state of 0 means that the codec state of the track is used
                        val newValue = if (id == ID_CUE_CODEC_STATE && value == 0L) 0L else mapPosition(value)
                        output.write(element(id, uint(newValue, POSITION_SIZE)))
                    }
                    else -> output.write(bytes, position, elementEnd - position)
                }
                position = elementEnd
            }
            return output.toByteArray()
        }

        val (id, idLength) = readVint(bytes, 0, keepMarker = true)
        val (_, sizeLength) = readVint(bytes, idLength, keepMarker = false)
        return element(id, rewrite(idLength + sizeLength, bytes.size))
    }

    /**
     * Splits the data between [start] and [end] into elements, returns pairs of the element id
     * and the raw element bytes.
     */
    private fun splitElements(data: ByteArray, start: Int, end: Int): List<Pair<Long, ByteArray>> {
        val result = mutableListOf<Pair<Long, ByteArray>>()
        var position = start
        while (position < end) {
            val (id, idLength) = readVint(data, position, keepMarker = true)
            val (size, sizeLength) = readVint(data, position + idLength, keepMarker = false)
            val elementEnd = position + idLength + sizeLength + size
            if (elementEnd > end) throw IOException("Truncated element ${id.toString(16)}")
            result.add(id to data.copyOfRange(position, elementEnd.toInt()))
            position = elementEnd.toInt()
        }
        return result
    }

    private fun readVint(data: ByteArray, offset: Int, keepMarker: Boolean): Pair<Long, Int> {
        if (offset >= data.size) throw IOException("Unexpected end of data")
        val first = data[offset].toInt() and 0xFF
        if (first == 0) throw IOException("Invalid variable size integer")
        val length = Integer.numberOfLeadingZeros(first) - 23
        if (offset + length > data.size) throw IOException("Unexpected end of data")
        var value = if (keepMarker) first.toLong() else (first and (0xFF shr length)).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value to length
    }

    private fun encodeId(id: Long): ByteArray {
        val length = (64 - java.lang.Long.numberOfLeadingZeros(id) + 7) / 8
        return ByteArray(length) { (id shr (8 * (length - 1 - it))).toByte() }
    }

    private fun encodeSize(size: Long, minLength: Int = 1): ByteArray {
        var length = minLength
        // the value with all bits set is reserved for unknown sizes
        while (size >= (1L shl (7 * length)) - 1) length++
        val value = size or (1L shl (7 * length))
        return ByteArray(length) { (value shr (8 * (length - 1 - it))).toByte() }
    }

    private fun uint(value: Long, length: Int) =
        ByteArray(length) { (value shr (8 * (length - 1 - it))).toByte() }

    private fun element(id: Long, data: ByteArray) = encodeId(id) + encodeSize(data.size.toLong()) + data

    private fun readBytes(channel: FileChannel, position: Long, length: Long): ByteArray {
        if (length > Int.MAX_VALUE) throw IOException("Element too large")
        val buffer = ByteBuffer.allocate(length.toInt())
        var read = 0
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, position + read)
            if (count < 0) throw IOException("Unexpected end of file")
            read += count
        }
        return buffer.array()
    }

    private fun copyRange(channel: FileChannel, position: Long, length: Long, out: WritableByteChannel) {
        var transferred = 0L
        while (transferred < length) {
            val count = channel.transferTo(position + transferred, length - transferred, out)
            if (count <= 0) throw IOException("Failed to copy media data")
            transferred += count
        }
    }

    private fun writeFully(out: WritableByteChannel, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) out.write(buffer)
    }
}
