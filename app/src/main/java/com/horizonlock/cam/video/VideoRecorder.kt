package com.horizonlock.cam.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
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

    sealed class StopResult {
        /** [uri] is the MediaStore entry on Android 10+, null on older versions. */
        data class Saved(val location: String, val uri: Uri?) : StopResult()
        data class Failed(val reason: String) : StopResult()
    }

    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: Uri? = null
    private var savedLocation: String? = null
    private var savedFilePath: String? = null

    var isRecording: Boolean = false
        private set

    fun prepare(width: Int, height: Int, fps: Int = 30, bitrate: Int = 20_000_000): Surface {
        teardownRecorder()
        pendingUri = null
        savedLocation = null
        savedFilePath = null
        val name = "HLC_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        // MIC is the reliable source for MediaRecorder with a Surface input;
        // CAMCORDER can make the video track freeze on some devices.
        r.setAudioSource(MediaRecorder.AudioSource.MIC)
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
                    put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = resolver.insert(collection, values)
                    ?: throw IllegalStateException("Gagal membuat file video")
                pendingUri = uri
                val descriptor = resolver.openFileDescriptor(uri, "rw")
                    ?: throw IllegalStateException("Gagal membuka file video")
                pfd = descriptor
                r.setOutputFile(descriptor.fileDescriptor)
                r.prepare()
                savedLocation = "Movies/HorizonLockCam/$name"
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "HorizonLockCam"
                )
                if (!dir.exists() && !dir.mkdirs()) {
                    throw IllegalStateException("Gagal membuat folder video")
                }
                val file = File(dir, name)
                r.setOutputFile(file.absolutePath)
                r.prepare()
                savedFilePath = file.absolutePath
                savedLocation = file.absolutePath
            }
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

    /** Cancels a prepared or failed recording and deletes the empty MediaStore entry. */
    fun abort() {
        isRecording = false
        teardownRecorder()
        cleanupPending(keep = false)
    }

    /** Stops recording and reports whether a non-empty video was saved. */
    fun stop(): StopResult {
        val r = recorder
        var error: String? = null
        if (r == null) {
            error = "Perekam belum siap"
        } else if (!isRecording) {
            error = "Perekam belum berjalan"
        } else {
            try {
                r.stop()
            } catch (t: Throwable) {
                error = t.message ?: t.javaClass.simpleName
            }
        }
        isRecording = false
        teardownRecorder()
        if (error != null) {
            cleanupPending(keep = false)
            return StopResult.Failed(error)
        }

        val uri = pendingUri
        val filePath = savedFilePath
        val size = when {
            uri != null -> runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            }.getOrNull() ?: -1L
            filePath != null -> File(filePath).length()
            else -> -1L
        }
        if (size == 0L) {
            cleanupPending(keep = false)
            return StopResult.Failed("File video kosong")
        }

        val location = savedLocation ?: "Movies/HorizonLockCam"
        cleanupPending(keep = true)
        if (filePath != null) {
            runCatching {
                MediaScannerConnection.scanFile(
                    context, arrayOf(filePath), arrayOf("video/mp4"), null
                )
            }
        }
        return StopResult.Saved(location, uri)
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

    private fun cleanupPending(keep: Boolean) {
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
        if (!keep) {
            savedLocation = null
            savedFilePath = null
        }
    }
}
