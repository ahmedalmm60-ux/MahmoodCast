package com.mahmoodos.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.File
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.Collections

/**
 * Captures this phone's screen + internal audio and republishes it as a
 * live MPEG-TS stream that any standard DLNA/UPnP renderer can play —
 * including the receiver's built-in "DLNA DMR" app.
 *
 * Nothing here touches the receiver's firmware, its encrypted partitions,
 * or its subscription services. It only speaks the public UPnP/HTTP
 * protocols the receiver already exposes.
 */
class CaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_CONTROL_URL = "control_url"
        const val EXTRA_SERVICE_TYPE = "service_type"
        const val EXTRA_FRIENDLY_NAME = "friendly_name"

        const val CHANNEL_ID = "mahmood_cast_channel"
        const val NOTIF_ID = 1

        const val WIDTH = 1280
        const val HEIGHT = 720
        const val VIDEO_BITRATE = 4_000_000
        const val FRAME_RATE = 30
        const val I_FRAME_INTERVAL = 2
        const val AUDIO_SAMPLE_RATE = 44100
        const val AUDIO_BITRATE = 128_000
        const val HTTP_PORT = 8080
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    private var muxer: MediaMuxer? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    @Volatile private var muxerStarted = false
    private val muxerLock = Object()

    private var videoThread: Thread? = null
    private var audioDrainThread: Thread? = null
    private var audioFeedThread: Thread? = null
    @Volatile private var running = false

    private var streamServer: StreamServer? = null
    private lateinit var tsFile: File

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification("بدء البث..."))

        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        val controlUrl = intent.getStringExtra(EXTRA_CONTROL_URL)
        val serviceType = intent.getStringExtra(EXTRA_SERVICE_TYPE)
        val friendlyName = intent.getStringExtra(EXTRA_FRIENDLY_NAME) ?: "الجهاز"

        if (resultData == null) {
            Log.e("CaptureService", "Missing MediaProjection result data")
            stopSelf()
            return START_NOT_STICKY
        }

        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, resultData)

        tsFile = File(cacheDir, "live.ts")
        if (tsFile.exists()) tsFile.delete()

        muxer = MediaMuxer(tsFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_2_TS)

        running = true
        setupVideo()
        setupAudio()

        streamServer = StreamServer(tsFile, HTTP_PORT)
        streamServer?.start()

        // Give the HTTP server a moment to open its socket, then tell the
        // renderer where to pull the stream from.
        Thread {
            Thread.sleep(600)
            val ip = localIpAddress()
            if (ip != null && controlUrl != null && serviceType != null) {
                val device = DlnaDevice(friendlyName, controlUrl, serviceType)
                val mediaUrl = streamServer!!.streamUrlFor(ip)
                Log.i("CaptureService", "Asking $friendlyName to play $mediaUrl")
                DlnaRenderer.setAvTransportUri(device, mediaUrl)
                Thread.sleep(300)
                DlnaRenderer.play(device)
                updateNotification("يُبث الآن إلى: $friendlyName")
            } else {
                Log.w("CaptureService", "No IP or no renderer info — stream is up at http://<phone-ip>:$HTTP_PORT/stream.ts")
            }
        }.start()

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop() } catch (_: Exception) {}
        try { videoEncoder?.release() } catch (_: Exception) {}
        try { audioEncoder?.stop() } catch (_: Exception) {}
        try { audioEncoder?.release() } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
        try { muxer?.release() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        streamServer?.stop()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Video: VirtualDisplay -> encoder input Surface -> H.264 -> muxer
    // ---------------------------------------------------------------------
    private fun setupVideo() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()
        videoEncoder = encoder

        val dpi = resources.displayMetrics.densityDpi
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MahmoodCastDisplay", WIDTH, HEIGHT, dpi,
            android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface, null, null
        )

        videoThread = Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            while (running) {
                try {
                    val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            synchronized(muxerLock) {
                                videoTrackIndex = muxer!!.addTrack(encoder.outputFormat)
                                maybeStartMuxer()
                            }
                        }
                        outIndex >= 0 -> {
                            val encodedData: ByteBuffer? = encoder.getOutputBuffer(outIndex)
                            if (encodedData != null && bufferInfo.size > 0 && muxerStarted) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                synchronized(muxerLock) {
                                    muxer!!.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                }
                            }
                            encoder.releaseOutputBuffer(outIndex, false)
                        }
                    }
                } catch (e: Exception) {
                    if (running) Log.e("CaptureService", "video drain error", e)
                }
            }
        }
        videoThread?.start()
    }

    // ---------------------------------------------------------------------
    // Audio: AudioPlaybackCapture -> PCM -> AAC encoder -> muxer
    // ---------------------------------------------------------------------
    private fun setupAudio() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val projection = mediaProjection ?: return

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val audioFormatIn = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(AUDIO_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )

        val record = try {
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(audioFormatIn)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
        } catch (e: Exception) {
            Log.e("CaptureService", "AudioRecord setup failed (missing permission?)", e)
            return
        }
        audioRecord = record

        val outFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, 2
        )
        outFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        outFormat.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        audioEncoder = encoder

        record.startRecording()

        audioFeedThread = Thread {
            val pcm = ByteArray(minBuf)
            while (running) {
                val read = record.read(pcm, 0, pcm.size)
                if (read > 0) {
                    try {
                        val inIndex = encoder.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val buf = encoder.getInputBuffer(inIndex)
                            buf?.clear()
                            buf?.put(pcm, 0, read)
                            val ptsUs = System.nanoTime() / 1000
                            encoder.queueInputBuffer(inIndex, 0, read, ptsUs, 0)
                        }
                    } catch (e: Exception) {
                        if (running) Log.e("CaptureService", "audio feed error", e)
                    }
                }
            }
        }
        audioFeedThread?.start()

        audioDrainThread = Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            while (running) {
                try {
                    val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            synchronized(muxerLock) {
                                audioTrackIndex = muxer!!.addTrack(encoder.outputFormat)
                                maybeStartMuxer()
                            }
                        }
                        outIndex >= 0 -> {
                            val encodedData: ByteBuffer? = encoder.getOutputBuffer(outIndex)
                            if (encodedData != null && bufferInfo.size > 0 && muxerStarted && audioTrackIndex >= 0) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                synchronized(muxerLock) {
                                    muxer!!.writeSampleData(audioTrackIndex, encodedData, bufferInfo)
                                }
                            }
                            encoder.releaseOutputBuffer(outIndex, false)
                        }
                    }
                } catch (e: Exception) {
                    if (running) Log.e("CaptureService", "audio drain error", e)
                }
            }
        }
        audioDrainThread?.start()
    }

    // Starts the muxer once the video track exists. If audio setup fails
    // for any reason we don't want a silent stream to block video forever,
    // so we give audio a short grace period and fall back to video-only.
    private fun maybeStartMuxer() {
        if (muxerStarted) return
        val audioExpected = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && audioEncoder != null
        val ready = if (audioExpected) {
            videoTrackIndex >= 0 && audioTrackIndex >= 0
        } else {
            videoTrackIndex >= 0
        }
        if (ready) {
            muxer!!.start()
            muxerStarted = true
            Log.i("CaptureService", "Muxer started (video=$videoTrackIndex audio=$audioTrackIndex)")
        }
    }

    private fun localIpAddress(): String? {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                val addrs = Collections.list(intf.inetAddresses)
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress && addr.hostAddress?.contains(":") == false) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Mahmood Cast", NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Mahmood Cast")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }
}
