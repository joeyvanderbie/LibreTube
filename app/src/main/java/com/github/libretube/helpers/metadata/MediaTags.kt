package com.github.libretube.helpers.metadata

/**
 * Metadata that is written into downloaded media files, so that music and video players can
 * show it.
 *
 * @param date release date in the ISO 8601 format (YYYY-MM-DD)
 * @param coverJpeg cover art as JPEG image
 */
data class MediaTags(
    val title: String,
    val artist: String,
    val date: String? = null,
    val description: String? = null,
    val url: String? = null,
    val encoder: String? = null,
    val coverJpeg: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaTags) return false
        return title == other.title && artist == other.artist && date == other.date &&
            description == other.description && url == other.url && encoder == other.encoder &&
            coverJpeg.contentEquals(other.coverJpeg)
    }

    override fun hashCode(): Int {
        var result = title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + (date?.hashCode() ?: 0)
        result = 31 * result + (description?.hashCode() ?: 0)
        result = 31 * result + (url?.hashCode() ?: 0)
        result = 31 * result + (encoder?.hashCode() ?: 0)
        result = 31 * result + (coverJpeg?.contentHashCode() ?: 0)
        return result
    }
}
