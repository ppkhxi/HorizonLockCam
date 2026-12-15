package com.horizonlock.cam.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records the rotated frames that the GL renderer pushes into [prepare]'s
 * Surface together with microphone audio, into Movies/HorizonLockCam.
 */
class VideoRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: Uri? = null
    private var savedName: String? = null

    var isRecording: Boolean = false
        private set

    fun prepare(width: Int, height: Int, fps: Int = 30, bitrate: Int = 20_000_000): Surface {
        teardownRecorder()
        val name = "HLC_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setVideoSize(width, height)
        r.setVideoFrameRate(fps)
        r.setVideoEncodingBitRate(bitrate)
        r.setAudioSamplingRate(48_000)
        r.setAudioEncodingBitRate(128_000)
        r.setOrientationHint(0)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/HorizonLockCam"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = resolver.insert(collection, values)
                    ?: throw IllegalStateException("Gagal membuat file video")
                pendingUri = uri
                val descriptor = resolver.openFileDescriptor(uri, "w")
                    ?: throw IllegalStateException("Gagal membuka file video")
                pfd = descriptor
                r.setOutputFile(descriptor.fileDescriptor)
                r.prepare()
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "HorizonLockCam"
                )
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, name)
                r.setOutputFile(file.absolutePath)
                r.prepare()
                savedName = file.absolutePath
            }
            savedName = "Movies/HorizonLockCam/$name"
            recorder = r
            return r.surface
        } catch (t: Throwable) {
            runCatching { r.release() }
            cleanupPending(keep = false)
            throw t
        }
    }

    fun start() {
        val r = recorder ?: throw IllegalStateException("Perekam belum siap")
        r.start()
        isRecording = true
    }

    /** Stops recording and returns a description of the saved location (or null). */
    fun stop(): String? {
        val r = recorder
        try {
            if (r != null && isRecording) {
                runCatching { r.stop() }
            }
        } finally {
            isRecording = false
            teardownRecorder()
        }
        return cleanupPending(keep = true)
    }

    private fun teardownRecorder() {
        val r = recorder
        recorder = null
        if (r != null) {
            runCatching { r.reset() }
            runCatching { r.release() }
        }
        runCatching { pfd?.close() }
        pfd = null
    }

    private fun cleanupPending(keep: Boolean): String? {
        val uri = pendingUri
        pendingUri = null
        if (uri != null) {
            if (keep) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                runCatching { context.contentResolver.update(uri, values, null, null) }
            } else {
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
        }
        if (!keep) savedName = null
        return savedName
    }
}
