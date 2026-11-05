package com.emilgigov.threegs

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Records what the look shader draws. The viewfinder renders each graded frame a second time into
 * [inputSurface]; this class encodes it (HEVC, AVC fallback) together with microphone audio (AAC)
 * into an MP4, either in DCIM/3GS or at a caller-supplied uri.
 */
class VideoRecorder(
    private val context: Context,
    val width: Int,
    val height: Int,
    fps: Int,
    private val orientationHint: Int,
    private val withAudio: Boolean,
    private val target: Uri?,
    private val bitrate: Int? = null,
) {
    val inputSurface: Surface
    val uri: Uri

    private val thread = HandlerThread("3gs-video").apply { start() }
    private val handler = Handler(thread.looper)
    private val pfd: ParcelFileDescriptor
    private val muxer: MediaMuxer
    private val video: MediaCodec
    private var audio: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    private var videoTrack = -1
    private var audioTrack = -1
    private var muxing = false
    private val pending = ArrayList<Triple<Int, ByteBuffer, MediaCodec.BufferInfo>>()
    private val done = CountDownLatch(if (withAudio) 2 else 1)
    @Volatile private var stopping = false
    private var audioSamples = 0L
    private var lastVideoPts = -1L
    private var lastAudioPts = -1L

    /** Recording start on the System.nanoTime() clock; frame and audio times are relative to it. */
    val startNs: Long

    init {
        uri = target ?: insert()
        pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: error("cannot open $uri")
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(orientationHint)

        val hevc = hasEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            // Grain is detail the encoder cannot throw away cheaply; give it room.
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate ?: if (hevc) 30_000_000 else 40_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        video = MediaCodec.createEncoderByType(mime)
        video.setCallback(codecCallback(isVideo = true), handler)
        video.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = video.createInputSurface()

        if (withAudio) setupAudio()

        startNs = System.nanoTime()
        video.start()
        audio?.start()
        audioRecord?.startRecording()
    }

    @SuppressLint("MissingPermission")
    private fun setupAudio() {
        val rate = 48_000
        val channels = AudioFormat.CHANNEL_IN_STEREO
        val min = AudioRecord.getMinBufferSize(rate, channels, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, channels, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 16384) * 2)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            done.countDown()
            return
        }
        audioRecord = rec
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            setCallback(codecCallback(isVideo = false), Handler(HandlerThread("3gs-audio").apply { start() }.looper))
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun codecCallback(isVideo: Boolean) = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            if (isVideo) return
            val rec = audioRecord ?: return
            val buf = codec.getInputBuffer(index) ?: return
            val read = rec.read(buf, buf.capacity()).coerceAtLeast(0)
            val pts = audioSamples * 1_000_000L / 48_000
            audioSamples += read / 4 // 16-bit stereo frames
            val flags = if (stopping) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
            codec.queueInputBuffer(index, 0, read, pts, flags)
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            val buf = codec.getOutputBuffer(index)
            if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                write(isVideo, buf, info)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done.countDown()
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "${if (isVideo) "video" else "audio"} codec error", e)
            done.countDown()
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            synchronized(this@VideoRecorder) {
                if (isVideo) videoTrack = muxer.addTrack(format) else audioTrack = muxer.addTrack(format)
                val ready = videoTrack >= 0 && (audioTrack >= 0 || audio == null)
                if (ready && !muxing) {
                    muxer.start()
                    muxing = true
                    for ((track, data, info) in pending) muxer.writeSampleData(track, data, info)
                    pending.clear()
                }
            }
        }
    }

    @Synchronized
    private fun write(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        // MP4 wants strictly increasing timestamps per track.
        if (isVideo) {
            if (info.presentationTimeUs <= lastVideoPts) return
            lastVideoPts = info.presentationTimeUs
        } else {
            if (info.presentationTimeUs <= lastAudioPts) return
            lastAudioPts = info.presentationTimeUs
        }
        val track = if (isVideo) videoTrack else audioTrack
        if (track < 0) return
        if (muxing) {
            muxer.writeSampleData(track, buf, info)
        } else {
            val copy = ByteBuffer.allocateDirect(info.size)
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            copy.put(buf)
            copy.flip()
            pending += Triple(track, copy, MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) })
        }
    }

    /** Finishes the file. Blocks for up to a few seconds; call off the main thread. Returns null on failure. */
    fun stop(): Uri? {
        stopping = true
        try {
            video.signalEndOfInputStream()
        } catch (e: Exception) {
            Log.w(TAG, "signal EOS failed", e)
        }
        val finished = done.await(4, TimeUnit.SECONDS)
        var ok = false
        synchronized(this) {
            try {
                if (muxing) {
                    muxer.stop()
                    ok = finished || lastVideoPts > 0
                }
            } catch (e: Exception) {
                Log.e(TAG, "muxer stop failed", e)
            }
            runCatching { muxer.release() }
        }
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        runCatching { video.stop() }
        runCatching { video.release() }
        runCatching { audio?.stop() }
        runCatching { audio?.release() }
        inputSurface.release()
        runCatching { pfd.close() }
        thread.quitSafely()
        if (target == null) {
            if (ok) {
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            } else {
                context.contentResolver.delete(uri, null, null)
            }
        }
        return if (ok) uri else null
    }

    private fun insert(): Uri {
        val name = "3GS_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/3GS")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore insert failed")
    }

    private fun hasEncoder(mime: String) = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
        info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } &&
            runCatching { info.getCapabilitiesForType(mime).videoCapabilities.isSizeSupported(width, height) }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "3GS"
    }
}
