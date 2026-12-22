package com.omnilive.app.audio

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

enum class AudioRoute {
    AUTO,       // Prefer Bluetooth (LE Audio / SCO) -> Wired Headset -> Speaker
    BLUETOOTH,
    SPEAKER,
    EARPIECE
}

data class AudioPlayChunk(
    val pcm: ByteArray,
    val sampleRate: Int,
    val runId: String,
    val turnId: String,
    val chunkId: String,
    val requireAck: Boolean
)

interface AudioEngineListener {
    fun onMicPcm16(pcm640: ByteArray, captureSamples: Long)
    fun onChunkPlayed(runId: String, turnId: String, chunkId: String)
    fun onTurnPlaybackCompleted(runId: String, turnId: String)
    fun onTurnPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String)
    fun onAudioRouteChanged(label: String, isBluetooth: Boolean) {}
}

/**
 * Full-duplex native Android audio engine with full Bluetooth voice (HFP SCO & BLE Audio) support:
 * - Capture: 16 kHz mono PCM16 S16LE (20ms / 640 bytes) with hardware AEC/NS/AGC
 * - Routing: Auto-routes mic + speaker to Bluetooth headset (API 31+ setCommunicationDevice /
 *   API 26-30 startBluetoothSco), supports live hot-plug via AudioDeviceCallback & 1-tap toggle.
 * - Playback: synchronous AudioTrack streaming with exact per-chunk ack & instant barge-in flush
 */
class NativeAudioEngine(
    private val context: Context,
    private val listener: AudioEngineListener
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val captureSamples = AtomicLong(0L)

    @Volatile var inputLevel: Float = 0f
        private set
    @Volatile var outputLevel: Float = 0f
        private set
    @Volatile var isSpeaking: Boolean = false
        private set
    @Volatile var preferredRoute: AudioRoute = AudioRoute.AUTO
        private set
    @Volatile var activeRouteLabel: String = "扬声器"
        private set
    @Volatile var isUsingBluetooth: Boolean = false
        private set

    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var recordThread: Thread? = null

    private var track: AudioTrack? = null
    private var trackSampleRate: Int = 0
    private val playQueue = LinkedBlockingQueue<AudioPlayChunk>()
    private var playThread: Thread? = null

    @Volatile private var currentPlayingChunk: AudioPlayChunk? = null
    @Volatile private var currentChunkStartMs: Long = 0L
    @Volatile private var stoppedRunKey: String? = null
    private val doneTurnKeys = mutableSetOf<String>()
    private val lock = Any()

    private var deviceCallback: AudioDeviceCallback? = null
    private var scoReceiver: BroadcastReceiver? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (!running.get()) return@OnAudioFocusChangeListener
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Incoming phone call or another VoIP app took focus -> pause playback safely
                stopPlayback(null, null, "audio_focus_lost", emitAck = false)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                applyAudioRoute()
                applyPreferredDevicesToStreams()
            }
        }
    }

    fun getCaptureSamples(): Long = captureSamples.get()

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        if (isMuted) inputLevel = 0f
    }

    fun hasBluetoothDevice(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return audioManager.availableCommunicationDevices.any {
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        }
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    fun cycleRoute(): String {
        val btAvailable = hasBluetoothDevice()
        preferredRoute = when {
            isUsingBluetooth -> AudioRoute.SPEAKER
            activeRouteLabel.contains("扬声器") && btAvailable -> AudioRoute.BLUETOOTH
            activeRouteLabel.contains("扬声器") -> AudioRoute.EARPIECE
            btAvailable -> AudioRoute.BLUETOOTH
            else -> AudioRoute.SPEAKER
        }
        applyAudioRoute()
        applyPreferredDevicesToStreams()
        return activeRouteLabel
    }

    fun setRoute(route: AudioRoute) {
        preferredRoute = route
        if (running.get()) {
            applyAudioRoute()
            applyPreferredDevicesToStreams()
        }
    }

    @SuppressLint("MissingPermission")
    fun start(outputSampleRate: Int = 48000) {
        if (running.getAndSet(true)) return
        captureSamples.set(0L)
        preferredRoute = AudioRoute.AUTO
        synchronized(lock) {
            doneTurnKeys.clear()
            stoppedRunKey = null
        }

        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            requestAudioFocus()
        }

        registerAudioDeviceCallbacks()
        // Route audio BEFORE starting AudioRecord/AudioTrack so Bluetooth SCO negotiates cleanly
        applyAudioRoute()
        ensureTrack(outputSampleRate)
        startPlaybackThread()
        startCaptureThread()
        // Re-apply preferredDevice bindings onto newly created AudioRecord & AudioTrack
        applyPreferredDevicesToStreams()
    }

    private fun registerAudioDeviceCallbacks() {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (!running.get()) return
                val hasNewBtOrWired = addedDevices.any { isHeadsetType(it.type) }
                if (hasNewBtOrWired && preferredRoute == AudioRoute.AUTO) {
                    applyAudioRoute()
                    applyPreferredDevicesToStreams()
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (!running.get()) return
                val removedBtOrWired = removedDevices.any { isHeadsetType(it.type) }
                if (removedBtOrWired) {
                    if (preferredRoute == AudioRoute.BLUETOOTH && !hasBluetoothDevice()) {
                        preferredRoute = AudioRoute.AUTO
                    }
                    applyAudioRoute()
                    applyPreferredDevicesToStreams()
                }
            }
        }
        deviceCallback = cb
        runCatching { audioManager.registerAudioDeviceCallback(cb, mainHandler) }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val rx = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (!running.get()) return
                    val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ?: -1
                    if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        isUsingBluetooth = true
                        activeRouteLabel = "蓝牙耳机"
                        listener.onAudioRouteChanged(activeRouteLabel, true)
                    } else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED && isUsingBluetooth) {
                        isUsingBluetooth = false
                        if (!hasBluetoothDevice()) {
                            preferredRoute = AudioRoute.AUTO
                            applyAudioRoute()
                        }
                    }
                }
            }
            scoReceiver = rx
            runCatching {
                context.registerReceiver(rx, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            }
        }
    }

    private fun isHeadsetType(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET
        ) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
            return true
        }
        return false
    }

    private fun applyAudioRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applyAudioRouteApi31()
        } else {
            applyAudioRouteLegacy()
        }
        listener.onAudioRouteChanged(activeRouteLabel, isUsingBluetooth)
    }

    @SuppressLint("NewApi")
    private fun applyAudioRouteApi31() {
        val devices = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
        val ble = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        val sco = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val bt = ble ?: sco
        val wired = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        }
        val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
        val earpiece = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }

        val target = when (preferredRoute) {
            AudioRoute.BLUETOOTH -> bt ?: wired ?: speaker ?: earpiece
            AudioRoute.SPEAKER -> speaker ?: earpiece
            AudioRoute.EARPIECE -> earpiece ?: speaker
            AudioRoute.AUTO -> bt ?: wired ?: speaker ?: earpiece
        }

        if (target != null) {
            val ok = runCatching { audioManager.setCommunicationDevice(target) }.getOrDefault(false)
            if (ok) {
                isUsingBluetooth = (target == bt)
                activeRouteLabel = when (target.type) {
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> target.productName?.toString()?.takeIf { it.isNotBlank() }?.let { "蓝牙·$it" } ?: "蓝牙耳机"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> target.productName?.toString()?.takeIf { it.isNotBlank() }?.let { "蓝牙·$it" } ?: "蓝牙耳机"
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "手机听筒"
                    else -> "扬声器"
                }
                return
            }
        }
        // Fallback if setCommunicationDevice rejected or empty list
        isUsingBluetooth = false
        activeRouteLabel = "扬声器"
        @Suppress("DEPRECATION")
        runCatching { audioManager.isSpeakerphoneOn = (preferredRoute != AudioRoute.EARPIECE) }
    }

    @Suppress("DEPRECATION")
    private fun applyAudioRouteLegacy() {
        val btAvailable = hasBluetoothDevice()
        val wantBt = (preferredRoute == AudioRoute.BLUETOOTH) || (preferredRoute == AudioRoute.AUTO && btAvailable)
        if (wantBt && btAvailable) {
            runCatching {
                audioManager.isSpeakerphoneOn = false
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
            }
            isUsingBluetooth = true
            activeRouteLabel = "蓝牙耳机"
        } else if (preferredRoute == AudioRoute.EARPIECE) {
            runCatching {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = false
            }
            isUsingBluetooth = false
            activeRouteLabel = "手机听筒"
        } else {
            runCatching {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = true
            }
            isUsingBluetooth = false
            activeRouteLabel = "扬声器"
        }
    }

    private fun applyPreferredDevicesToStreams() {
        runCatching {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val btInput = inputs.firstOrNull {
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
            val wiredInput = inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            }
            val desiredInput = when {
                isUsingBluetooth -> btInput
                activeRouteLabel == "有线耳机" -> wiredInput
                else -> null // system default built-in mic
            }
            record?.preferredDevice = desiredInput
        }
    }

    private fun ensureTrack(sampleRate: Int) {
        synchronized(lock) {
            if (track != null && trackSampleRate == sampleRate) return
            releaseTrackLocked()
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(sampleRate / 10 * 2)
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val t = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(fmt)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
            t.play()
            track = t
            trackSampleRate = sampleRate
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureThread() {
        val sampleRate = 16000
        val chunkBytes = 640 // 20ms @ 16kHz mono PCM16
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chunkBytes * 8)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("麦克风初始化失败，请确认已授予录音权限")
        }

        val sid = rec.audioSessionId
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sid)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sid)?.apply { enabled = true }
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sid)?.apply { enabled = true }
            }
        }

        record = rec
        applyPreferredDevicesToStreams()
        rec.startRecording()
        recordThread = thread(name = "OmniAudioCapture", priority = Thread.MAX_PRIORITY) {
            val buf = ByteArray(chunkBytes)
            val silence = ByteArray(chunkBytes)
            while (running.get()) {
                val read = rec.read(buf, 0, chunkBytes)
                if (read > 0) {
                    val out = if (muted.get()) silence.copyOf(read) else buf.copyOf(read)
                    val total = captureSamples.addAndGet((read / 2).toLong())
                    inputLevel = if (muted.get()) 0f else PcmResampler.computeRms(out)
                    listener.onMicPcm16(out, total)
                }
            }
        }
    }

    private fun startPlaybackThread() {
        playThread = thread(name = "OmniAudioPlayback", priority = Thread.MAX_PRIORITY) {
            while (running.get()) {
                val chunk = try {
                    playQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break

                val turnKey = "${chunk.runId}|${chunk.turnId}"
                if (stoppedRunKey == turnKey || stoppedRunKey == "*") continue

                ensureTrack(chunk.sampleRate)
                currentPlayingChunk = chunk
                currentChunkStartMs = System.currentTimeMillis()
                isSpeaking = true
                outputLevel = PcmResampler.computeRms(chunk.pcm)

                val t = synchronized(lock) { track }
                var offset = 0
                var interrupted = false
                while (offset < chunk.pcm.size && running.get()) {
                    if (stoppedRunKey == turnKey || stoppedRunKey == "*") {
                        interrupted = true
                        break
                    }
                    val step = minOf(chunk.pcm.size - offset, 1920)
                    val written = t?.write(chunk.pcm, offset, step) ?: break
                    if (written <= 0) break
                    offset += written
                }

                currentPlayingChunk = null
                if (!interrupted && running.get()) {
                    if (chunk.requireAck && chunk.chunkId.isNotEmpty()) {
                        listener.onChunkPlayed(chunk.runId, chunk.turnId, chunk.chunkId)
                    }
                    checkTurnDrained(chunk.runId, chunk.turnId, chunk.requireAck)
                }

                if (playQueue.isEmpty()) {
                    isSpeaking = false
                    outputLevel = 0f
                }
            }
        }
    }

    fun enqueue(chunk: AudioPlayChunk) {
        if (!running.get()) return
        val key = "${chunk.runId}|${chunk.turnId}"
        synchronized(lock) {
            if (stoppedRunKey == "*" || stoppedRunKey == key) {
                stoppedRunKey = null
            }
        }
        playQueue.offer(chunk)
    }

    fun markAudioDone(runId: String, turnId: String, requireAck: Boolean) {
        val key = "$runId|$turnId"
        synchronized(lock) { doneTurnKeys.add(key) }
        checkTurnDrained(runId, turnId, requireAck)
    }

    private fun checkTurnDrained(runId: String, turnId: String, requireAck: Boolean) {
        val key = "$runId|$turnId"
        val shouldComplete = synchronized(lock) {
            if (!doneTurnKeys.contains(key)) return
            val cur = currentPlayingChunk
            val stillCur = cur != null && cur.runId == runId && cur.turnId == turnId
            val stillQueued = playQueue.any { it.runId == runId && it.turnId == turnId }
            if (!stillCur && !stillQueued) {
                doneTurnKeys.remove(key)
                true
            } else false
        }
        if (shouldComplete && requireAck) {
            listener.onTurnPlaybackCompleted(runId, turnId)
        }
    }

    fun stopPlayback(runId: String? = null, turnId: String? = null, reason: String = "interrupted", emitAck: Boolean = true) {
        val cur = currentPlayingChunk
        val playedMs = if (cur != null && (runId == null || cur.runId == runId)) {
            (System.currentTimeMillis() - currentChunkStartMs).coerceAtLeast(0L).toInt()
        } else 0
        val ackRunId = runId ?: cur?.runId ?: ""
        val ackTurnId = turnId ?: cur?.turnId ?: ackRunId
        val key = if (runId != null && turnId != null) "$runId|$turnId" else "*"

        synchronized(lock) {
            stoppedRunKey = key
            if (key == "*") {
                playQueue.clear()
                doneTurnKeys.clear()
            } else {
                playQueue.removeAll { it.runId == runId && it.turnId == turnId }
                doneTurnKeys.remove(key)
            }
            track?.let {
                runCatching {
                    it.pause()
                    it.flush()
                    it.play()
                }
            }
        }
        isSpeaking = false
        outputLevel = 0f

        if (emitAck && ackRunId.isNotEmpty()) {
            listener.onTurnPlaybackStopped(ackRunId, ackTurnId, playedMs, reason)
        }
    }

    private fun releaseTrackLocked() {
        track?.let {
            runCatching {
                it.pause()
                it.flush()
                it.stop()
                it.release()
            }
        }
        track = null
        trackSampleRate = 0
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        playQueue.clear()
        playThread?.interrupt()
        recordThread?.interrupt()

        deviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        deviceCallback = null
        scoReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        scoReceiver = null

        runCatching { aec?.release() }; aec = null
        runCatching { ns?.release() }; ns = null
        runCatching { agc?.release() }; agc = null
        runCatching {
            record?.stop()
            record?.release()
        }
        record = null

        synchronized(lock) {
            releaseTrackLocked()
            doneTurnKeys.clear()
        }

        runCatching {
            abandonAudioFocus()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        }
        inputLevel = 0f
        outputLevel = 0f
        isSpeaking = false
        isUsingBluetooth = false
    }

    private fun requestAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
            .build()
        audioFocusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        audioFocusRequest = null
    }
}
