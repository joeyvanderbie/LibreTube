package com.github.libretube.helpers.metadata

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

class MediaTagWriterTest {
    private val cover = resource("cover.jpg").readBytes()

    private val tags = MediaTags(
        title = "Tëst Title – with ünïcode",
        artist = "Some Author",
        date = "2024-05-17",
        description = "A description\nwith multiple lines",
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        encoder = "SjowieTube",
        coverJpeg = cover
    )

    private fun resource(name: String): File =
        File(javaClass.classLoader!!.getResource("metadata/$name")!!.toURI())

    private fun tagged(name: String, writer: (Path, Path, MediaTags) -> Unit): Pair<ByteArray, ByteArray> {
        val input = resource(name).toPath()
        val output = Files.createTempFile("tagged", name)
        writer(input, output, tags)
        // allows inspecting the files with other tools, e.g. ffprobe
        System.getenv("TAGGED_OUTPUT_DIR")?.let { dir ->
            Files.copy(output, File(dir, name).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        return Files.readAllBytes(input) to Files.readAllBytes(output).also { Files.delete(output) }
    }

    @Test
    fun mp4WithMoovBeforeMediaData() = assertMp4("audio_faststart.m4a")

    @Test
    fun mp4WithMoovAfterMediaData() = assertMp4("audio_moov_at_end.m4a")

    @Test
    fun fragmentedMp4WithRelativeOffsets() = assertMp4("audio_fragmented.m4a")

    @Test
    fun fragmentedMp4WithAbsoluteOffsets() = assertMp4("audio_fragmented_absolute.m4a")

    @Test
    fun fragmentedVideo() = assertMp4("video_fragmented.mp4")

    private fun assertMp4(name: String) {
        val (input, output) = tagged(name, Mp4TagWriter::write)

        val ilst = findBox(output, listOf("moov", "udta", "meta", "ilst"))!!
        val items = childBoxes(output, ilst.first, ilst.second).associate { (start, end) ->
            val type = String(output, start + 4, 4, Charsets.ISO_8859_1)
            // item -> data box -> skip type and locale
            type to output.copyOfRange(start + 8 + 16, end)
        }
        assertEquals(tags.title, String(items.getValue("©nam"), Charsets.UTF_8))
        assertEquals(tags.artist, String(items.getValue("©ART"), Charsets.UTF_8))
        assertEquals(tags.date, String(items.getValue("©day"), Charsets.UTF_8))
        assertEquals(tags.url, String(items.getValue("©cmt"), Charsets.UTF_8))
        assertEquals(tags.description, String(items.getValue("ldes"), Charsets.UTF_8))
        assertArrayEquals(cover, items.getValue("covr"))

        // only one metadata box, the old one written by ffmpeg has been replaced
        assertEquals(1, countOccurrences(output, "ilst".toByteArray()))

        // all offsets must still point to the same media data
        val inputOffsets = mediaOffsets(input)
        val outputOffsets = mediaOffsets(output)
        assertEquals(inputOffsets.size, outputOffsets.size)
        assertTrue(inputOffsets.isNotEmpty())
        for ((inputOffset, outputOffset) in inputOffsets.zip(outputOffsets)) {
            assertArrayEquals(
                input.copyOfRange(inputOffset.toInt(), inputOffset.toInt() + 16),
                output.copyOfRange(outputOffset.toInt(), outputOffset.toInt() + 16)
            )
        }
    }

    @Test
    fun oggOpus() {
        val (input, output) = tagged("audio.opus", OggOpusTagWriter::write)

        val comments = readOpusComments(output)
        assertEquals(tags.title, comments["TITLE"])
        assertEquals(tags.artist, comments["ARTIST"])
        assertEquals(tags.date, comments["DATE"])
        assertEquals(tags.url, comments["COMMENT"])
        assertEquals(tags.description, comments["DESCRIPTION"])

        val picture = Base64.getDecoder().decode(comments.getValue("METADATA_BLOCK_PICTURE"))
        assertArrayEquals(cover, picture.copyOfRange(picture.size - cover.size, picture.size))
        assertEquals(320 to 180, OggOpusTagWriter.jpegDimensions(cover))

        // the audio packets must be unchanged
        assertArrayEquals(oggAudioData(input), oggAudioData(output))
        assertValidOggPages(output)
    }

    @Test
    fun oggOpusWithLargeCoverSpanningMultiplePages() {
        val largeTags = tags.copy(coverJpeg = cover + ByteArray(200_000) { (it % 251).toByte() })
        val input = resource("audio.opus").toPath()
        val output = Files.createTempFile("tagged", ".opus")
        OggOpusTagWriter.write(input, output, largeTags)
        val bytes = Files.readAllBytes(output)
        Files.delete(output)

        assertEquals(tags.title, readOpusComments(bytes)["TITLE"])
        assertArrayEquals(oggAudioData(Files.readAllBytes(input)), oggAudioData(bytes))
        assertValidOggPages(bytes)
    }

    @Test
    fun webmWithCuesAfterClusters() = assertWebm("video.webm")

    @Test
    fun webmWithCuesBeforeClusters() = assertWebm("audio.webm")

    private fun assertWebm(name: String) {
        val (input, output) = tagged(name, WebmTagWriter::write)

        val inputSegment = ebmlChildren(input, 0, input.size).single { it.id == 0x18538067L }
        val outputSegment = ebmlChildren(output, 0, output.size).single { it.id == 0x18538067L }
        assertEquals(output.size, outputSegment.end)
        val inputElements = ebmlChildren(input, inputSegment.dataStart, inputSegment.end)
        val outputElements = ebmlChildren(output, outputSegment.dataStart, outputSegment.end)

        // the clusters must be unchanged
        val clusters = { data: ByteArray, elements: List<EbmlElement> ->
            elements.filter { it.id == 0x1F43B675L }.map { data.copyOfRange(it.start, it.end).toList() }
        }
        assertEquals(clusters(input, inputElements), clusters(output, outputElements))

        val elementsByPosition = outputElements.associateBy { (it.start - outputSegment.dataStart).toLong() }

        // all seek entries must point to the elements with the given ids
        val seekHead = outputElements.first()
        assertEquals(0x114D9B74L, seekHead.id)
        val seeks = ebmlChildren(output, seekHead.dataStart, seekHead.end).map { seek ->
            val entries = ebmlChildren(output, seek.dataStart, seek.end)
            val id = uintValue(output, entries.single { it.id == 0x53ABL })
            val position = uintValue(output, entries.single { it.id == 0x53ACL })
            id to position
        }
        for ((id, position) in seeks) {
            assertEquals(id, elementsByPosition.getValue(position).id)
        }
        assertTrue(seeks.any { it.first == 0x1254C367L }) // Tags
        assertTrue(seeks.any { it.first == 0x1941A469L }) // Attachments

        // all cue positions must point to clusters
        val cues = outputElements.single { it.id == 0x1C53BB6BL }
        val cuePositions = mutableListOf<Long>()
        fun collect(start: Int, end: Int) {
            for (element in ebmlChildren(output, start, end)) {
                when (element.id) {
                    0xBBL, 0xB7L -> collect(element.dataStart, element.end)
                    0xF1L -> cuePositions.add(uintValue(output, element))
                }
            }
        }
        collect(cues.dataStart, cues.end)
        assertTrue(cuePositions.isNotEmpty())
        for (position in cuePositions) {
            assertEquals(0x1F43B675L, elementsByPosition.getValue(position).id)
        }

        val text = String(output, Charsets.UTF_8)
        for (value in listOf(tags.title, tags.artist, tags.date!!, tags.url!!, tags.description!!)) {
            assertTrue(value, text.contains(value))
        }
        assertEquals(1, countOccurrences(output, cover))
        // the old tags written by ffmpeg have been replaced
        assertEquals(1, outputElements.count { it.id == 0x1254C367L })
    }

    @Test
    fun fileNames() {
        assertEquals("Author - Title", DownloadFileName.baseName("Author", "Title", "id"))
        assertEquals(
            "AC DC - What Why",
            DownloadFileName.baseName("AC/DC", "What: *Why?*", "id")
        )
        assertEquals("Title", DownloadFileName.baseName("", "Title", "id"))
        assertEquals("id", DownloadFileName.baseName(" ", "...", "id"))
        assertEquals("Author - Title (2).en.srt", DownloadFileName.fileName("Author - Title", "en.srt", 2))
        assertEquals("Mr. X - feat. Y.m4a", DownloadFileName.fileName("Mr. X - feat. Y", "m4a"))

        assertEquals("Mr. X - feat. Y" to "en.srt", DownloadFileName.split("Mr. X - feat. Y.en.srt", 2))
        assertEquals("Mr. X - feat. Y" to "m4a", DownloadFileName.split("Mr. X - feat. Y.m4a", 1))
        assertEquals("NoExtension" to null, DownloadFileName.split("NoExtension", 1))

        val long = DownloadFileName.baseName("Ä".repeat(150), "Title", "id")
        assertTrue(long.toByteArray().size <= 200)
    }

    // --- MP4 helpers

    private fun boxAt(data: ByteArray, start: Int): Triple<String, Int, Int> {
        val buffer = ByteBuffer.wrap(data)
        var size = buffer.getInt(start).toLong() and 0xFFFFFFFFL
        var header = 8
        if (size == 1L) {
            size = buffer.getLong(start + 8)
            header = 16
        } else if (size == 0L) {
            size = (data.size - start).toLong()
        }
        return Triple(String(data, start + 4, 4, Charsets.ISO_8859_1), header, (start + size).toInt())
    }

    private fun childBoxes(data: ByteArray, start: Int, end: Int): List<Pair<Int, Int>> {
        val result = mutableListOf<Pair<Int, Int>>()
        var position = start
        while (position + 8 <= end) {
            val (_, _, boxEnd) = boxAt(data, position)
            result.add(position to boxEnd)
            position = boxEnd
        }
        return result
    }

    /** Returns content start and end of the box at the given path. */
    private fun findBox(data: ByteArray, path: List<String>): Pair<Int, Int>? {
        var start = 0
        var end = data.size
        for (type in path) {
            val child = childBoxes(data, start, end).firstOrNull { (boxStart, _) ->
                boxAt(data, boxStart).first == type
            } ?: return null
            val (_, header, boxEnd) = boxAt(data, child.first)
            start = child.first + header + if (type == "meta") 4 else 0
            end = boxEnd
        }
        return start to end
    }

    /** All absolute media offsets: chunk offsets, base data offsets and moof offsets. */
    private fun mediaOffsets(data: ByteArray): List<Long> {
        val offsets = mutableListOf<Long>()
        val buffer = ByteBuffer.wrap(data)
        fun walk(start: Int, end: Int) {
            for ((boxStart, boxEnd) in childBoxes(data, start, end)) {
                val (type, header, _) = boxAt(data, boxStart)
                val content = boxStart + header
                when (type) {
                    "moov", "trak", "mdia", "minf", "stbl", "moof", "traf", "mfra" -> walk(content, boxEnd)
                    "stco" -> for (i in 0 until buffer.getInt(content + 4)) {
                        offsets.add(buffer.getInt(content + 8 + i * 4).toLong() and 0xFFFFFFFFL)
                    }
                    "tfhd" -> if (buffer.getInt(content) and 0x1 != 0) offsets.add(buffer.getLong(content + 8))
                    "tfra" -> {
                        val version = data[content].toInt()
                        val lengths = buffer.getInt(content + 8)
                        val entrySize = (if (version == 1) 16 else 8) +
                            ((lengths shr 4) and 3) + ((lengths shr 2) and 3) + (lengths and 3) + 3
                        for (i in 0 until buffer.getInt(content + 12)) {
                            val index = content + 16 + i * entrySize + (if (version == 1) 8 else 4)
                            offsets.add(
                                if (version == 1) buffer.getLong(index)
                                else buffer.getInt(index).toLong() and 0xFFFFFFFFL
                            )
                        }
                    }
                }
            }
        }
        walk(0, data.size)
        return offsets
    }

    private fun countOccurrences(data: ByteArray, pattern: ByteArray): Int {
        return (0..data.size - pattern.size).count { index ->
            pattern.indices.all { data[index + it] == pattern[it] }
        }
    }

    // --- EBML helpers

    private class EbmlElement(val id: Long, val start: Int, val dataStart: Int, val end: Int)

    private fun ebmlVint(data: ByteArray, offset: Int, keepMarker: Boolean): Pair<Long, Int> {
        val first = data[offset].toInt() and 0xFF
        val length = Integer.numberOfLeadingZeros(first) - 23
        var value = if (keepMarker) first.toLong() else (first and (0xFF shr length)).toLong()
        for (i in 1 until length) value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        return value to length
    }

    private fun ebmlChildren(data: ByteArray, start: Int, end: Int): List<EbmlElement> {
        val result = mutableListOf<EbmlElement>()
        var position = start
        while (position < end) {
            val (id, idLength) = ebmlVint(data, position, keepMarker = true)
            val (size, sizeLength) = ebmlVint(data, position + idLength, keepMarker = false)
            val dataStart = position + idLength + sizeLength
            val elementEnd = if (size == (1L shl (7 * sizeLength)) - 1) end else dataStart + size.toInt()
            result.add(EbmlElement(id, position, dataStart, elementEnd))
            position = elementEnd
        }
        assertEquals(end, position)
        return result
    }

    private fun uintValue(data: ByteArray, element: EbmlElement) =
        (element.dataStart until element.end).fold(0L) { acc, i -> (acc shl 8) or (data[i].toLong() and 0xFF) }

    // --- Ogg helpers

    private class OggPage(val sequence: Int, val granule: Long, val segments: IntArray, val data: ByteArray)

    private fun oggPages(data: ByteArray): List<OggPage> {
        val pages = mutableListOf<OggPage>()
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var position = 0
        while (position < data.size) {
            assertEquals("OggS", String(data, position, 4, Charsets.US_ASCII))
            val segmentCount = data[position + 26].toInt() and 0xFF
            val segments = IntArray(segmentCount) { data[position + 27 + it].toInt() and 0xFF }
            val dataStart = position + 27 + segmentCount
            pages.add(
                OggPage(
                    buffer.getInt(position + 18),
                    buffer.getLong(position + 6),
                    segments,
                    data.copyOfRange(dataStart, dataStart + segments.sum())
                )
            )
            position = dataStart + segments.sum()
        }
        return pages
    }

    private fun oggPackets(data: ByteArray): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        var current = java.io.ByteArrayOutputStream()
        for (page in oggPages(data)) {
            var offset = 0
            for (segment in page.segments) {
                current.write(page.data, offset, segment)
                offset += segment
                if (segment < 255) {
                    packets.add(current.toByteArray())
                    current = java.io.ByteArrayOutputStream()
                }
            }
        }
        return packets
    }

    private fun oggAudioData(data: ByteArray) =
        oggPackets(data).drop(2).fold(ByteArray(0)) { acc, packet -> acc + packet }

    private fun readOpusComments(data: ByteArray): Map<String, String> {
        val packet = oggPackets(data)[1]
        assertEquals("OpusTags", String(packet, 0, 8, Charsets.US_ASCII))
        val buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(8)
        val vendorLength = buffer.int
        buffer.position(buffer.position() + vendorLength)
        return (0 until buffer.int).associate {
            val comment = ByteArray(buffer.int).also { buffer.get(it) }.toString(Charsets.UTF_8)
            comment.substringBefore('=') to comment.substringAfter('=')
        }
    }

    private fun assertValidOggPages(data: ByteArray) {
        val pages = oggPages(data)
        pages.forEachIndexed { index, page -> assertEquals(index, page.sequence) }

        // recompute the checksum of every page
        var position = 0
        for (page in pages) {
            val length = 27 + page.segments.size + page.data.size
            val bytes = data.copyOfRange(position, position + length)
            val expected = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(22)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(22, 0)
            var crc = 0
            for (byte in bytes) {
                crc = crc xor ((byte.toInt() and 0xFF) shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            assertEquals(expected, crc)
            position += length
        }
    }
}
