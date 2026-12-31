package com.propcam.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records low-bitrate HEVC MP4 chunks directly into DCIM/PropCam via MediaStore.
 * shortcut: chunk rollover stops & recreates MediaRecorder (~300ms gap every 10/15/20m);
 * upgrade to MediaCodec+MediaMuxer ring buffer only if frame-exact gapless cuts are needed.
 */
class ChunkRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var currentUri: Uri? = null
    private var currentPfd: ParcelFileDescriptor? = null

    fun startChunk(width: Int, height: Int, videoBitrateBps: Int): Surface {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "PropCam_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/PropCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore insert failed")
        val pfd = context.contentResolver.openFileDescriptor(uri, "w")
            ?: error("Cannot open MediaStore descriptor")

        currentUri = uri
        currentPfd = pfd

        val mr = createRecorder(pfd, width, height, videoBitrateBps, useHevc = true)
            ?: createRecorder(pfd, width, height, videoBitrateBps, useHevc = false)
            ?: error("MediaRecorder prepare failed")

        recorder = mr
        val surface = mr.surface
        mr.start()
        return surface
    }

    private fun createRecorder(
        pfd: ParcelFileDescriptor,
        width: Int,
        height: Int,
        bitrateBps: Int,
        useHevc: Boolean
    ): MediaRecorder? {
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        return try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setOutputFile(pfd.fileDescriptor)
            mr.setVideoEncodingBitRate(bitrateBps)
            mr.setVideoFrameRate(30)
            mr.setVideoSize(width, height)
            mr.setVideoEncoder(
                if (useHevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264
            )
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioEncodingBitRate(96_000)
            mr.setAudioSamplingRate(44_100)
            mr.prepare()
            mr
        } catch (_: Exception) {
            runCatching { mr.release() }
            null
        }
    }

    fun stopChunk(): Boolean {
        var saved = false
        try {
            recorder?.stop()
            saved = true
        } catch (_: Exception) {
            // Very short clip (<1s) can throw on stop(); delete empty entry
            currentUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        } finally {
            runCatching { recorder?.release() }
            runCatching { currentPfd?.close() }
            recorder = null
            currentPfd = null
            if (saved) {
                currentUri?.let { uri ->
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    runCatching { context.contentResolver.update(uri, done, null, null) }
                }
            }
            currentUri = null
        }
        return saved
    }
}
