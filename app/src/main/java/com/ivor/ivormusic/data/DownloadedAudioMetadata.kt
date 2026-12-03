package com.ivor.ivormusic.data

import android.os.ParcelFileDescriptor
import com.kyant.taglib.Picture
import com.kyant.taglib.TagLib
import java.io.IOException
import java.io.File
import java.util.Locale

/**
 * Writes portable metadata into a completed M4A before it is published.
 *
 * Koda's private downloads JSON is an index, not a substitute for file tags:
 * files in public storage must retain their identity when opened in another
 * player or after Koda is uninstalled. Artwork and lyrics therefore live in
 * the M4A itself as well as in the optional companion files Koda keeps for
 * fast offline display.
 */
internal object DownloadedAudioMetadata {

    /**
     * Add portable tags to a copy, never to the only downloaded audio file.
     *
     * TagLib writes MP4/M4A artwork through the container's native picture
     * metadata instead of asking jaudiotagger to rewrite MP4 atom offsets.
     * The result is read back before it is accepted, so a failed or incomplete
     * tag write falls back to the untouched download in DownloadRepository.
     */
    fun writeCopy(
        sourceAudio: File,
        tempDirectory: File,
        song: Song,
        artworkFile: File?,
        lyrics: String?
    ): Result<File> = createMetadataCopy(sourceAudio, tempDirectory) { taggedCopy ->
        write(
            audioFile = taggedCopy,
            song = song,
            artworkFile = artworkFile,
            lyrics = lyrics
        )
    }

    private fun write(
        audioFile: File,
        song: Song,
        artworkFile: File?,
        lyrics: String?
    ) {
        if (!audioFile.isFile || audioFile.length() <= 0L) {
            throw IOException("Downloaded audio is empty")
        }

        ParcelFileDescriptor.open(
            audioFile,
            ParcelFileDescriptor.MODE_READ_WRITE
        ).use { descriptor ->
            val currentMetadata = TagLib.getMetadata(
                fd = duplicateFd(descriptor),
                readPictures = false
            ) ?: throw IOException("TagLib could not read ${audioFile.name}")

            // Start with the existing map so unrelated container metadata is
            // retained instead of being erased by a download enrichment pass.
            val properties = currentMetadata.propertyMap.toMutableMap()
            properties["TITLE"] = arrayOf(
                song.title.ifBlank { audioFile.nameWithoutExtension }
            )
            song.artist.takeIf(String::isNotBlank)?.let { artist ->
                properties["ARTIST"] = arrayOf(artist)
                properties["ALBUMARTIST"] = arrayOf(artist)
            }
            song.album.takeIf(String::isNotBlank)?.let { album ->
                properties["ALBUM"] = arrayOf(album)
            }
            lyrics?.takeIf(String::isNotBlank)?.let { text ->
                properties["LYRICS"] = arrayOf(text)
            }

            if (!TagLib.savePropertyMap(duplicateFd(descriptor), properties)) {
                throw IOException("TagLib could not save audio metadata")
            }

            artworkFile?.takeIf { it.isFile && it.length() > 0L }?.let { cover ->
                val coverBytes = cover.readBytes()
                if (coverBytes.isEmpty()) {
                    throw IOException("Album artwork file is empty")
                }

                val picture = Picture(
                    data = coverBytes,
                    description = "Cover",
                    pictureType = "Front Cover",
                    mimeType = "image/jpeg"
                )
                if (!TagLib.savePictures(duplicateFd(descriptor), arrayOf(picture))) {
                    throw IOException("TagLib could not embed album artwork")
                }

                // Verify the actual bytes stored in the audio container. This
                // catches formats/builds where a native writer silently skips
                // artwork even though the metadata write itself succeeded.
                val embeddedPictures = TagLib.getPictures(duplicateFd(descriptor))
                if (embeddedPictures.none { it.data.contentEquals(coverBytes) }) {
                    throw IOException("Embedded album artwork verification failed")
                }
            }

            val verifiedMetadata = TagLib.getMetadata(
                fd = duplicateFd(descriptor),
                readPictures = false
            ) ?: throw IOException("TagLib could not verify saved metadata")
            val expectedTitle = song.title.ifBlank { audioFile.nameWithoutExtension }
            if (verifiedMetadata.propertyMap["TITLE"]?.firstOrNull() != expectedTitle) {
                throw IOException("Saved audio title metadata did not verify")
            }
        }
    }

    /**
     * TagLib takes ownership of the supplied descriptor. Duplicate the
     * ParcelFileDescriptor each time so the surrounding use block retains its
     * own descriptor while the native library reads or writes the file.
     */
    private fun duplicateFd(descriptor: ParcelFileDescriptor): Int =
        descriptor.dup().detachFd()
}

/**
 * Copy first, enrich second, and remove a rejected copy. Kept independent of
 * TagLib so the non-destructive fallback contract has a JVM unit test.
 */
internal fun createMetadataCopy(
    sourceAudio: File,
    tempDirectory: File,
    writer: (File) -> Unit
): Result<File> {
    var taggedCopy: File? = null
    return runCatching {
        File.createTempFile("koda_tagged_", ".m4a", tempDirectory).also { copy ->
            taggedCopy = copy
            sourceAudio.copyTo(copy, overwrite = true)
            writer(copy)
        }
    }.onFailure {
        taggedCopy?.delete()
    }
}

/**
 * Serialize the exact lyric fidelity the player chose into a portable LRC
 * payload. Word timings use Enhanced LRC tags, line timings use ordinary LRC,
 * and unsynchronised lyrics remain plain text. [LyricsParser] reads all three,
 * so a downloaded track does not lose word highlighting when played offline.
 */
internal fun LyricsResult.Success.toDownloadLyrics(): String = when (syncType) {
    // LRC permits untimed lyric lines. Keep the text untimed rather than
    // inventing timestamps, but always store it in the .lrc companion file.
    LyricsSyncType.PLAIN -> lines
        .asSequence()
        .map { it.text.singleLine() }
        .filter(String::isNotBlank)
        .joinToString("\n")

    LyricsSyncType.LINE -> lines
        .asSequence()
        .filter { it.timeMs >= 0L && it.text.isNotBlank() }
        .joinToString("\n") { line ->
            "[${line.timeMs.toLrcTimestamp()}]${line.text.singleLine()}"
        }

    LyricsSyncType.WORD -> lines
        .asSequence()
        .filter { it.timeMs >= 0L && it.text.isNotBlank() }
        .joinToString("\n") { line ->
            buildString {
                append('[')
                append(line.timeMs.toLrcTimestamp())
                append(']')
                if (line.contentSpans.isEmpty()) {
                    append(line.text.singleLine())
                } else {
                    line.contentSpans.forEach { span ->
                        append('<')
                        append(span.timeMs.coerceAtLeast(0L).toLrcTimestamp())
                        append('>')
                        append(span.text.singleLine(preserveEdgeSpaces = true))
                    }
                }
            }
        }
}

private fun Long.toLrcTimestamp(): String {
    val safe = coerceAtLeast(0L)
    val minutes = safe / 60_000L
    val seconds = (safe % 60_000L) / 1_000L
    val centiseconds = (safe % 1_000L) / 10L
    return String.format(Locale.US, "%02d:%02d.%02d", minutes, seconds, centiseconds)
}

private fun String.singleLine(preserveEdgeSpaces: Boolean = false): String {
    val collapsed = replace(Regex("[\\r\\n]+"), " ")
    return if (preserveEdgeSpaces) collapsed else collapsed.trim()
}
