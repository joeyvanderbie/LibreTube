package com.github.libretube.helpers.metadata

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.deleteIfExists
import kotlin.io.path.extension

/**
 * Writes [MediaTags] into downloaded media files, using the tag format that matches the
 * container of the file.
 */
object MediaTagWriter {
    /**
     * Whether tags can be written into files with the extension of [path].
     */
    fun isSupported(path: Path) = writerFor(path) != null

    /**
     * Writes the [tags] into the file at [path]. The file is only replaced if writing the tags
     * succeeded, otherwise it's kept unchanged.
     *
     * @return whether the tags have been written
     */
    fun write(path: Path, tags: MediaTags): Boolean {
        val writer = writerFor(path) ?: return false
        val tempFile = path.resolveSibling("${path.fileName}.tagging")
        return try {
            writer(path, tempFile, tags)
            try {
                Files.move(tempFile, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, path, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (e: Exception) {
            runCatching { tempFile.deleteIfExists() }
            throw e
        }
    }

    private fun writerFor(path: Path): ((Path, Path, MediaTags) -> Unit)? {
        return when (path.extension.lowercase()) {
            "m4a", "mp4" -> Mp4TagWriter::write
            "opus", "ogg" -> OggOpusTagWriter::write
            "webm" -> WebmTagWriter::write
            else -> null
        }
    }
}
