package com.reellits.app.video

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import com.reellits.app.core.CinemaLookParams
import com.reellits.app.templates.TemplateStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware H.264 MediaCodec + AudioRecord (44.1 kHz mono PCM -> 128 kbps AAC) + MediaMuxer.
 *
 * Waits for BOTH video and audio BUFFER_FLAG_CODEC_CONFIG buffers before calling MediaMuxer.start().
 * Writes atomically via IS_PENDING MediaStore to DCIM/reelLits/reelLits_<ts>.mp4 paired with
 * a matching .json recipe sidecar in Documents/reelLits/.
 */
class FilmVideoRecorder(context: Context) {

    // Audio/muxer pump threads can outlive stop()'s bounded joins; anchoring an
    // application context here keeps a leaked-in-flight thread from stranding
    // the whole MainActivity. MediaStore + FileProvider need no Activity.
    private val context: Context = context.applicationContext

    data class RecordingSession(
        val inputSurface: Surface,
        val width: Int,
        val height: Int,
        val videoUri: Uri
    )

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: Uri? = null
    private var inputSurface: Surface? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var videoConfigReady = false
    private var audioConfigReady = false
    @Volatile private var muxerStarted = false

    private val isRecording = AtomicBoolean(false)
    private var audioThread: Thread? = null
    private var muxerThread: Thread? = null
    private val muxerLock = Any()

    @SuppressLint("MissingPermission")
    fun start(
        width: Int,
        height: Int,
        fps: Int,
        preset: CinemaLookParams,
        recordAudio: Boolean = true,
        orientationHint: Int = 0
    ): RecordingSession? {
        if (isRecording.get()) return null

        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = "reelLits_$ts"
        val videoUri = createPendingVideoUri("$baseName.mp4") ?: return null
        val fd = runCatching { context.contentResolver.openFileDescriptor(videoUri, "rw") }.getOrNull()
            ?: run {
                context.contentResolver.delete(videoUri, null, null)
                return null
            }

        pendingUri = videoUri
        pfd = fd

        val bitrate = computeBitrate(width, height, fps)
        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // Explicit H.264 VUI color metadata. The GLES passes emit full-range
            // BT.709 RGB (0..1). Declaring STANDARD=BT709 + RANGE=LIMITED makes the
            // full-range -> legal-range [16..235] BT.709 matrix that standard players
            // then expand back 1:1 — matching the live viewfinder exactly. Unspecified
            // keys let some chipsets assume legacy BT.601 (saturation shift), and
            // declaring FULL range risks double-expansion on encoders that ignore it
            // (crushed blacks). Explicitly tagging SDR_VIDEO ensures consistent Rec.709
            // transfer interpretation across NLEs and iOS/macOS players.
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        val vCodec: MediaCodec
        val surface: Surface
        try {
            vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            surface = vCodec.createInputSurface()
            vCodec.start()
        } catch (t: Throwable) {
            // Encoder unavailable: never leave the IS_PENDING 0-byte row behind.
            runCatching { context.contentResolver.delete(videoUri, null, null) }
            runCatching { fd.close() }
            pendingUri = null
            pfd = null
            return null
        }
        videoEncoder = vCodec
        inputSurface = surface

        val useAudio = recordAudio && runCatching {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf)
            }
            var aCodec: MediaCodec? = null
            var rec: AudioRecord? = null
            val ok = try {
                aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                rec = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec.startRecording()
                    // Publish fields only after full success: a startRecording()
                    // throw must leave them null so cleanup owns the locals only.
                    audioEncoder = aCodec
                    audioRecord = rec
                    true
                } else false
            } catch (t: Throwable) {
                // Constructor/state/startRecording blowups must NOT strand a
                // live codec instance or an open CAMCORDER capture on the S24:
                // a leaked AudioRecord keeps the mic claimed and the next
                // encoder create dies with ERROR_BUSY.
                false
            }
            if (!ok) {
                runCatching { rec?.release() }
                runCatching { aCodec?.stop() }
                runCatching { aCodec?.release() }
            }
            ok
        }.getOrDefault(false)

        val mux = runCatching {
            MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                setOrientationHint(orientationHint)
            }
        }.getOrElse {
            runCatching { videoEncoder?.stop() }
            runCatching { videoEncoder?.release() }
            videoEncoder = null
            runCatching { inputSurface?.release() }
            inputSurface = null
            // Audio was already fully started at this point: release it here or
            // the CAMCORDER capture + AAC codec leak for the whole process.
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            audioRecord = null
            runCatching { audioEncoder?.stop() }
            runCatching { audioEncoder?.release() }
            audioEncoder = null
            runCatching { context.contentResolver.delete(videoUri, null, null) }
            runCatching { fd.close() }
            pendingUri = null
            pfd = null
            return null
        }
        muxer = mux
        videoTrackIndex = -1
        audioTrackIndex = -1
        videoConfigReady = false
        audioConfigReady = !useAudio // If no audio, proceed once video config arrives
        muxerStarted = false
        isRecording.set(true)

        // Save matching JSON recipe sidecar in Documents/reelLits/
        writeSidecarJson("$baseName.json", preset)

        // Both pump threads outlive stop()'s codec release on slow joins;
        // any codec/Muxer IllegalStateException they then hit must die with
        // the thread, never as an uncaught exception crashing the app.
        if (useAudio) {
            audioThread = Thread({ runCatching { pumpAudioLoop() } }, "reelLits-audio").also { it.start() }
        }
        muxerThread = Thread({ runCatching { drainMuxerLoop(useAudio) } }, "reelLits-muxer").also { it.start() }

        return RecordingSession(surface, width, height, videoUri)
    }

    fun stop(): Uri? {
        if (!isRecording.compareAndSet(true, false)) return null
        runCatching { videoEncoder?.signalEndOfInputStream() }
        runCatching { audioThread?.join(1500) }
        runCatching { muxerThread?.join(3000) }
        audioThread = null
        muxerThread = null

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null

        runCatching {
            if (muxerStarted) muxer?.stop()
            muxer?.release()
        }
        muxer = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { pfd?.close() }
        pfd = null

        val uri = pendingUri
        pendingUri = null
        if (uri == null) return null
        // An aborted / ultra-short clip must NEVER be published: when the muxer
        // never started (or muxer.stop() failed for want of samples) the file
        // is a 0-byte unplayable .mp4 -> delete the row instead of finalizing
        // a corrupt entry into DCIM/reelLits.
        val valid = muxerStarted && runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize >= 1024L } ?: false
        }.getOrDefault(false)
        if (valid) {
            finalizePendingUri(uri)
            return uri
        }
        runCatching { context.contentResolver.delete(uri, null, null) }
        return null
    }

    private fun pumpAudioLoop() {
        val rec = audioRecord ?: return
        val codec = audioEncoder ?: return
        val pcmBuf = ByteArray(2048)
        var totalAudioSamples = 0L
        var readErrors = 0
        while (isRecording.get()) {
            val read = rec.read(pcmBuf, 0, pcmBuf.size)
            if (read <= 0) {
                // A dead AudioRecord returns negative instantly; without a cap
                // this turns into a hot 100% CPU spin until stop().
                if (++readErrors > 250) break
                continue
            }
            readErrors = 0
            val inIdx = codec.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val buf = codec.getInputBuffer(inIdx) ?: continue
                buf.clear()
                val len = read.coerceAtMost(buf.remaining())
                buf.put(pcmBuf, 0, len)
                val audioPtsUs = (totalAudioSamples * 1_000_000L) / SAMPLE_RATE.toLong()
                codec.queueInputBuffer(inIdx, 0, len, audioPtsUs, 0)
                totalAudioSamples += (len / 2L) // 16-bit mono PCM = 2 bytes per sample
            }
        }
        // Signal EOS to AAC encoder
        val inIdx = codec.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
            val eosPtsUs = (totalAudioSamples * 1_000_000L) / SAMPLE_RATE.toLong()
            codec.queueInputBuffer(inIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
    }

    private fun drainMuxerLoop(hasAudio: Boolean) {
        val vCodec = videoEncoder ?: return
        val aCodec = audioEncoder
        val vInfo = MediaCodec.BufferInfo()
        val aInfo = MediaCodec.BufferInfo()
        var videoDone = false
        var audioDone = !hasAudio
        var lastVideoPtsUs = -1L
        var lastAudioPtsUs = -1L
        var stoppedIdleLoops = 0

        while (!videoDone || !audioDone) {
            var madeProgress = false

            if (!videoDone) {
                var timeoutUs = 2_000L
                while (!videoDone) {
                    val idx = vCodec.dequeueOutputBuffer(vInfo, timeoutUs)
                    timeoutUs = 0L
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            madeProgress = true
                            synchronized(muxerLock) {
                                if (videoTrackIndex == -1) {
                                    videoTrackIndex = muxer?.addTrack(vCodec.outputFormat) ?: -1
                                    videoConfigReady = true
                                    maybeStartMuxer()
                                }
                            }
                        }
                        idx >= 0 -> {
                            madeProgress = true
                            val buf = vCodec.getOutputBuffer(idx)
                            val isConfig = (vInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                videoConfigReady = true
                                vInfo.size = 0
                            }
                            if (vInfo.size > 0 && buf != null) {
                                synchronized(muxerLock) {
                                    if (muxerStarted && videoTrackIndex >= 0) {
                                        if (lastVideoPtsUs >= 0L && vInfo.presentationTimeUs <= lastVideoPtsUs) {
                                            vInfo.presentationTimeUs = lastVideoPtsUs + 1L
                                        }
                                        lastVideoPtsUs = vInfo.presentationTimeUs
                                        buf.position(vInfo.offset)
                                        buf.limit(vInfo.offset + vInfo.size)
                                        muxer?.writeSampleData(videoTrackIndex, buf, vInfo)
                                    }
                                }
                            }
                            vCodec.releaseOutputBuffer(idx, false)
                            if ((vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                videoDone = true
                            }
                        }
                        else -> break
                    }
                }
            }

            if (!audioDone && aCodec != null) {
                var timeoutUs = 2_000L
                while (!audioDone) {
                    val idx = aCodec.dequeueOutputBuffer(aInfo, timeoutUs)
                    timeoutUs = 0L
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            madeProgress = true
                            synchronized(muxerLock) {
                                if (audioTrackIndex == -1) {
                                    audioTrackIndex = muxer?.addTrack(aCodec.outputFormat) ?: -1
                                    audioConfigReady = true
                                    maybeStartMuxer()
                                }
                            }
                        }
                        idx >= 0 -> {
                            madeProgress = true
                            val buf = aCodec.getOutputBuffer(idx)
                            val isConfig = (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                audioConfigReady = true
                                aInfo.size = 0
                            }
                            if (aInfo.size > 0 && buf != null) {
                                synchronized(muxerLock) {
                                    if (muxerStarted && audioTrackIndex >= 0) {
                                        if (lastAudioPtsUs >= 0L && aInfo.presentationTimeUs <= lastAudioPtsUs) {
                                            aInfo.presentationTimeUs = lastAudioPtsUs + 1L
                                        }
                                        lastAudioPtsUs = aInfo.presentationTimeUs
                                        buf.position(aInfo.offset)
                                        buf.limit(aInfo.offset + aInfo.size)
                                        muxer?.writeSampleData(audioTrackIndex, buf, aInfo)
                                    }
                                }
                            }
                            aCodec.releaseOutputBuffer(idx, false)
                            if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                audioDone = true
                            }
                        }
                        else -> break
                    }
                }
            }

            if (madeProgress) {
                stoppedIdleLoops = 0
            } else if (!isRecording.get() && !muxerStarted && ++stoppedIdleLoops > 50) {
                break
            }
        }
    }

    private fun maybeStartMuxer() {
        if (!muxerStarted && videoConfigReady && audioConfigReady && videoTrackIndex >= 0) {
            muxer?.start()
            muxerStarted = true
        }
    }

    private fun createPendingVideoUri(displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/reelLits")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    }

    private fun finalizePendingUri(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        runCatching { context.contentResolver.update(uri, values, null, null) }
    }

    private fun writeSidecarJson(displayName: String, preset: CinemaLookParams) {
        var uri: Uri? = null
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Files.FileColumns.DISPLAY_NAME, displayName)
                put(MediaStore.Files.FileColumns.MIME_TYPE, "application/json")
                put(MediaStore.Files.FileColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/reelLits")
                put(MediaStore.Files.FileColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            uri = context.contentResolver.insert(collection, values) ?: return
            context.contentResolver.openOutputStream(uri!!)?.use { out ->
                out.write(TemplateStore.toJson(preset).toString(2).toByteArray())
            }
            values.clear()
            values.put(MediaStore.Files.FileColumns.IS_PENDING, 0)
            context.contentResolver.update(uri!!, values, null, null)
        }.onFailure {
            uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
        }
    }

    companion object {
        private const val SAMPLE_RATE = 44_100

        fun computeBitrate(width: Int, height: Int, fps: Int): Int {
            val is4k = maxOf(width, height) >= 3840
            val highFps = fps >= 48
            return when {
                is4k && highFps -> 100_000_000
                is4k -> 70_000_000
                highFps -> 42_000_000
                else -> 28_000_000
            }
        }
    }
}
