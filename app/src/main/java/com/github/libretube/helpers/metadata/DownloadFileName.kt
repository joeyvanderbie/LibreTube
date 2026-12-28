package com.github.libretube.helpers.metadata

object DownloadFileName {
    // characters that are not allowed in file names on Android's file systems (incl. FAT/exFAT
    // formatted SD cards)
    private val ILLEGAL_CHARACTERS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
    private val WHITESPACE = Regex("\\s+")

    // keep enough room for a " (n)" suffix and the extension within the 255 bytes limit of
    // most file systems
    private const val MAX_BASE_NAME_BYTES = 200

    /**
     * Base name (without extension) of a download in the format `Author - Title`.
     */
    fun baseName(author: String, title: String, fallback: String): String {
        val name = listOf(author, title)
            .map { sanitize(it) }
            .filter { it.isNotEmpty() }
            .joinToString(" - ")
            .ifEmpty { sanitize(fallback) }
        return truncateToBytes(name, MAX_BASE_NAME_BYTES).trimEnd(' ', '.')
    }

    /**
     * Full file name, e.g. `Author - Title.m4a`, or `Author - Title (2).m4a` for [counter] 2.
     *
     * @param extension extension without the leading dot, may contain dots itself (e.g. `en.srt`)
     */
    fun fileName(baseName: String, extension: String?, counter: Int = 1): String {
        val name = if (counter > 1) "$baseName ($counter)" else baseName
        return if (extension.isNullOrEmpty()) name else "$name.$extension"
    }

    /**
     * Splits a file name into its base name and its extension.
     *
     * @param extensionParts number of dot separated parts of the extension, e.g. 2 for `en.srt`
     */
    fun split(fileName: String, extensionParts: Int): Pair<String, String?> {
        var index = fileName.length
        repeat(extensionParts) {
            index = fileName.lastIndexOf('.', index - 1)
            if (index <= 0) return fileName to null
        }
        return fileName.substring(0, index) to fileName.substring(index + 1)
    }

    private fun sanitize(value: String): String {
        return value.replace(ILLEGAL_CHARACTERS, " ")
            .replace(WHITESPACE, " ")
            .trim()
            // file names starting with a dot are hidden
            .trimStart('.')
            .trim()
    }

    private fun truncateToBytes(value: String, maxBytes: Int): String {
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value

        val builder = StringBuilder()
        var bytes = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            val char = String(Character.toChars(codePoint))
            val charBytes = char.toByteArray(Charsets.UTF_8).size
            if (bytes + charBytes > maxBytes) break
            builder.append(char)
            bytes += charBytes
            index += Character.charCount(codePoint)
        }
        return builder.toString().trimEnd()
    }
}
