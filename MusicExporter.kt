/*
 * M3Play — Music, thoughtfully crafted.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Export a downloaded song from the internal ExoPlayer download cache
 * to the public Music/M3Play folder so other players / file managers can use it.
 */

package com.j.m3play.playback

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import com.j.m3play.db.entities.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer

object MusicExporter {
    private const val FOLDER = "M3Play"

    /** Returns the saved file name (e.g. "Artist - Title.ogg") or throws. */
    @OptIn(UnstableApi::class)
    suspend fun export(context: Context, downloadUtil: DownloadUtil, song: Song): String =
        withContext(Dispatchers.IO) {
            val format = song.format ?: downloadUtil.database.format(song.id).first()
            val isWebm = format?.mimeType?.contains("webm") == true

            // 1) Copy the cached stream out of the download cache into a temp file
            val temp = File(context.cacheDir, "export_${song.id}.tmp")
            try {
                val dataSource = CacheDataSource.Factory()
                    .setCache(downloadUtil.downloadCache)
                    .createDataSource() // no upstream: fails if not fully downloaded
                val spec = DataSpec.Builder()
                    .setUri(song.id.toUri())
                    .setKey(song.id)
                    .build()
                DataSourceInputStream(dataSource, spec).use { input ->
                    FileOutputStream(temp).use { out -> input.copyTo(out, 256 * 1024) }
                }
                if (temp.length() == 0L) error("Song download incomplete")
                if (format != null && format.contentLength > 0 && temp.length() < format.contentLength) {
                    error("Song download incomplete")
                }

                // 2) Decide output type
                //    webm/opus -> remux to .ogg (Android 10+), mp4/aac -> .m4a as is
                val remuxToOgg = isWebm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                val ext = when {
                    remuxToOgg -> "ogg"
                    isWebm -> "webm"
                    else -> "m4a"
                }
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: if (isWebm) "audio/ogg" else "audio/mp4"

                val artist = song.artists.joinToString(", ") { it.name }.ifBlank { null }
                val title = song.song.title
                val baseName = sanitize(if (artist != null) "$artist - $title" else title)
                val fileName = "$baseName.$ext"

                // 3) Write it out
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = context.contentResolver
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Audio.Media.MIME_TYPE, mime)
                        put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$FOLDER")
                        put(MediaStore.Audio.Media.TITLE, title)
                        artist?.let { put(MediaStore.Audio.Media.ARTIST, it) }
                        song.album?.title?.let { put(MediaStore.Audio.Media.ALBUM, it) }
                        put(MediaStore.Audio.Media.IS_MUSIC, 1)
                        put(MediaStore.Audio.Media.IS_PENDING, 1)
                    }
                    val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    val uri = resolver.insert(collection, values) ?: error("MediaStore insert failed")
                    try {
                        resolver.openFileDescriptor(uri, "rw")!!.use { pfd ->
                            if (remuxToOgg) {
                                remux(temp, pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                            } else {
                                FileOutputStream(pfd.fileDescriptor).use { out ->
                                    temp.inputStream().use { it.copyTo(out, 256 * 1024) }
                                }
                            }
                        }
                        resolver.update(uri, ContentValues().apply {
                            put(MediaStore.Audio.Media.IS_PENDING, 0)
                        }, null, null)
                    } catch (e: Throwable) {
                        resolver.delete(uri, null, null)
                        throw e
                    }
                    "Music/$FOLDER/$fileName"
                } else {
                    // Android 8/9: no permission-free way into /Music, use app's own Music folder
                    val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), FOLDER)
                    dir.mkdirs()
                    val out = uniqueFile(dir, baseName, ext)
                    temp.copyTo(out, overwrite = false)
                    MediaScannerConnection.scanFile(context, arrayOf(out.absolutePath), arrayOf(mime), null)
                    out.absolutePath
                }
            } finally {
                temp.delete()
            }
        }

    /** Container-only copy (no re-encode): webm -> ogg keeps the original Opus audio. */
    private fun remux(src: File, dst: FileDescriptor, outputFormat: Int) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(src.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)

            muxer = MediaMuxer(dst, outputFormat)
            val outTrack = muxer.addTrack(format)
            muxer.start()

            val maxSize = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else 0
            val buffer = ByteBuffer.allocate(maxOf(maxSize, 512 * 1024))
            val info = MediaCodec.BufferInfo()
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = extractor.sampleTime
                info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                muxer.writeSampleData(outTrack, buffer, info)
                extractor.advance()
            }
            muxer.stop()
        } finally {
            runCatching { muxer?.release() }
            extractor.release()
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').take(120).ifBlank { "song" }

    private fun uniqueFile(dir: File, base: String, ext: String): File {
        var f = File(dir, "$base.$ext")
        var i = 1
        while (f.exists()) f = File(dir, "$base ($i).$ext").also { i++ }
        return f
    }
}
