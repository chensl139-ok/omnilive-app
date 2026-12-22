package com.omnilive.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.omnilive.app.audio.AudioEngineListener
import com.omnilive.app.audio.AudioPlayChunk
import com.omnilive.app.audio.NativeAudioEngine
import com.omnilive.app.databinding.ActivityMainBinding
import com.omnilive.app.media.CameraCaptureEngine
import com.omnilive.app.media.ScreenShareEngine
import com.omnilive.app.model.AppConfigStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.ProviderSettings
import com.omnilive.app.model.VoiceItem
import com.omnilive.app.phone.OmniAccessibilityService
import com.omnilive.app.phone.PhoneActionRecord
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.phone.PhoneConfirmRequest
import com.omnilive.app.phone.PhoneControlUiBridge
import com.omnilive.app.providers.LiveAdapterListener
import com.omnilive.app.providers.LiveProviderAdapter
import com.omnilive.app.providers.LiveProviderFactory
import com.omnilive.app.providers.MossLiveAdapter
import com.omnilive.app.providers.NegotiatedVideo
import com.omnilive.app.providers.SessionReadyInfo
import com.omnilive.app.service.LiveForegroundService
import com.omnilive.app.ui.TranscriptAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configStore: AppConfigStore
    private lateinit var audioEngine: NativeAudioEngine
    private lateinit var cameraEngine: CameraCaptureEngine
    private lateinit var screenEngine: ScreenShareEngine
    private lateinit var phoneController: PhoneAgentController
    private val transcriptAdapter = TranscriptAdapter()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val debugLogs = mutableListOf<String>()
    private var mossVoices: List<VoiceItem> = ProviderCatalog.byId("moss_live").defaultVoices

    private var activeAdapter: LiveProviderAdapter? = null
    private var negotiatedVideo: NegotiatedVideo? = null
    private var requirePlaybackAck = false
    private var callState = "idle" // idle | connecting | live | closing
    private var currentOrbState = "idle"
    private var micMuted = false
    private var callStartMs = 0L
    private var activeConfirmRequestId: String? = null
    private var pendingLaunchAction: String? = null // "camera" | "screen" | "hok"
    @Volatile private var activityForeground = false

    private val micPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val audioOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (audioOk) {
            beginLiveCall()
        } else {
            toast("需要麦克风权限才能进行实时语音通话")
        }
    }

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCameraInternal() else toast("未授予摄像头权限")
    }

    private val screenShareLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            startScreenShareInternal(res.resultCode, res.data!!)
        } else {
            toast("已取消屏幕共享授权")
        }
    }

    private val uiTick = object : Runnable {
        override fun run() {
            binding.voiceOrb.setLevels(audioEngine.inputLevel, audioEngine.outputLevel)
            if (callState == "live" && callStartMs > 0L) {
                val sec = ((System.currentTimeMillis() - callStartMs) / 1000).toInt()
                val mm = (sec / 60).toString().padStart(2, '0')
                val ss = (sec % 60).toString().padStart(2, '0')
                val route = binding.btnAudioRoute.text.toString()
                val tag = when {
                    screenEngine.isActive -> "实时屏幕流"
                    cameraEngine.isActive -> "实时镜头流"
                    else -> "全双工语音"
                }
                binding.tvSubMeta.text = "$mm:$ss · $route · $tag"
            }
            mainHandler.postDelayed(this, 60L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configStore = AppConfigStore(this)
        initEngines()
        initViews()
        syncProviderHeader()
        refreshMossVoices(silent = true)
        mainHandler.post(uiTick)
    }

    override fun onResume() {
        super.onResume()
        activityForeground = true
        OmniAccessibilityService.instance?.hideStatusPill()
    }

    override fun onPause() {
        activityForeground = false
        if (callState == "live" && screenEngine.isActive) {
            OmniAccessibilityService.instance?.showStatusPill("👁️ 实时共享屏幕中") {
                runOnUiThread { triggerEmergencyStop() }
            }
        }
        super.onPause()
    }

    private fun initEngines() {
        phoneController = PhoneAgentController(this, configStore, object : PhoneControlUiBridge {
            override fun isActivityForeground(): Boolean = activityForeground

            override fun onConfirmRequested(req: PhoneConfirmRequest) {
                runOnUiThread { showConfirmCard(req) }
            }

            override fun onActionLogged(record: PhoneActionRecord) {
                appendLog("SYS", "phone.${record.toolName}", "${record.status}: ${record.summary}")
                runOnUiThread {
                    val icon = when (record.status) {
                        "done" -> "✓"
                        "denied", "blocked" -> "✕"
                        else -> "!"
                    }
                    showBanner("$icon 手机操控 · ${record.summary}")
                }
            }

            override fun onEmergencyStopTriggered() {
                runOnUiThread { triggerEmergencyStop() }
            }
        })

        audioEngine = NativeAudioEngine(this, object : AudioEngineListener {
            override fun onMicPcm16(pcm640: ByteArray, captureSamples: Long) {
                if (callState == "live") {
                    activeAdapter?.sendAudioPcm16(pcm640)
                }
            }

            override fun onChunkPlayed(runId: String, turnId: String, chunkId: String) {
                activeAdapter?.reportPlaybackChunkCompleted(runId, turnId, chunkId)
            }

            override fun onTurnPlaybackCompleted(runId: String, turnId: String) {
                activeAdapter?.reportPlaybackCompleted(runId, turnId)
            }

            override fun onTurnPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String) {
                activeAdapter?.reportPlaybackStopped(runId, turnId, playedAudioMs, reason)
            }

            override fun onAudioRouteChanged(label: String, isBluetooth: Boolean) {
                appendLog("SYS", "audio.route", "$label (bt=$isBluetooth)")
                runOnUiThread {
                    binding.btnAudioRoute.text = if (isBluetooth) "🎧 $label" else "🔊 $label"
                    binding.btnAudioRoute.setTextColor(
                        if (isBluetooth) Color.parseColor("#6EE7B7") else Color.parseColor("#E2E8F0")
                    )
                }
            }
        })

        cameraEngine = CameraCaptureEngine(
            context = this,
            textureView = binding.cameraPreview,
            getCaptureSamples = { audioEngine.getCaptureSamples() },
            onEncodedFrame = { samples, key, encoded ->
                if (callState == "live") {
                    activeAdapter?.sendVideoEncoded("camera", samples, key, encoded)
                }
            },
            onJpegFrame = { jpegBytes ->
                if (callState == "live") {
                    activeAdapter?.sendVideoJpeg(jpegBytes)
                }
            },
            onStatsChanged = { label, fps ->
                runOnUiThread {
                    val fpsText = if (fps > 0) " · ${fps}fps" else ""
                    binding.videoModeBadge.text = "● $label$fpsText"
                    binding.tvVisionLiveBadge.text = "● 实时视觉$fpsText"
                    binding.tvVisionLiveBadge.visibility = if (cameraEngine.isActive) View.VISIBLE else View.GONE
                }
            }
        )

        screenEngine = ScreenShareEngine(
            context = this,
            getCaptureSamples = { audioEngine.getCaptureSamples() },
            onEncodedFrame = { samples, key, encoded ->
                if (callState == "live") {
                    activeAdapter?.sendVideoEncoded("screen", samples, key, encoded)
                }
            },
            onJpegFrame = { jpeg ->
                if (callState == "live") {
                    activeAdapter?.sendVideoJpeg(jpeg)
                }
            },
            onStopped = {
                runOnUiThread {
                    activeAdapter?.setVideoState("screen", false)
                    binding.voiceOrb.setVisionActive(cameraEngine.isActive)
                    binding.tvVisionLiveBadge.visibility = View.GONE
                    updateControls()
                    toast("屏幕共享已结束")
                }
            },
            onStatsChanged = { label, fps ->
                runOnUiThread {
                    val fpsText = if (fps > 0) " · ${fps}fps" else ""
                    binding.tvVisionLiveBadge.text = "● $label$fpsText"
                    binding.tvVisionLiveBadge.visibility = if (screenEngine.isActive) View.VISIBLE else View.GONE
                }
            }
        )
    }

    private fun initViews() {
        binding.rvTranscripts.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvTranscripts.adapter = transcriptAdapter

        binding.btnCall.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            if (callState == "idle") requestMicAndCall() else hangUp()
        }
        binding.voiceOrb.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            when {
                callState == "idle" -> requestMicAndCall()
                callState == "live" && currentOrbState == "speaking" -> manualInterrupt()
            }
        }
        binding.chipVisionCamera.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (callState == "live") {
                if (!cameraEngine.isActive) toggleCamera()
            } else {
                pendingLaunchAction = "camera"
                requestMicAndCall()
            }
        }
        binding.chipVisionScreen.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (callState == "live") {
                if (!screenEngine.isActive) toggleScreenShare()
            } else {
                pendingLaunchAction = "screen"
                requestMicAndCall()
            }
        }
        binding.chipGameHok.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val prompt = "帮我打开王者荣耀，点开始游戏进入大厅，关掉弹窗，去邮件、活动和战令免费区领每日礼包，注意不要点任何付费充值。"
            if (callState == "live") {
                activeAdapter?.sendText(prompt)
                toast("已派发王者荣耀托管任务")
            } else {
                pendingLaunchAction = "hok"
                requestMicAndCall()
            }
        }
        binding.chipPhoneAgent.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            showPhoneControlSheet()
        }
        binding.btnMic.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleMic()
        }
        binding.btnCamera.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleCamera()
        }
        binding.btnTorch.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val on = cameraEngine.toggleTorch()
            binding.btnTorch.text = if (on) "关补光" else "补光"
            binding.btnTorch.setTextColor(if (on) Color.parseColor("#FDE047") else Color.WHITE)
        }
        binding.btnFlipCamera.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            cameraEngine.switchLens()
            binding.btnTorch.text = "补光"
            binding.btnTorch.setTextColor(Color.WHITE)
        }
        binding.btnSnapshot.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            sendCameraSnapshot()
        }
        binding.btnAudioRoute.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (callState == "live") {
                val label = audioEngine.cycleRoute()
                toast("音频输出已切换：$label")
            }
        }
        binding.btnScreenShare.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleScreenShare()
        }
        binding.btnEmergencyStop.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.REJECT)
            triggerEmergencyStop()
        }
        binding.btnInterrupt.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            manualInterrupt()
        }
        binding.btnKeyboard.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val show = binding.textComposer.visibility != View.VISIBLE
            binding.textComposer.visibility = if (show) View.VISIBLE else View.GONE
            updateControls()
            if (show) binding.etTextInput.requestFocus()
        }
        binding.btnSendText.setOnClickListener { submitTextInput() }
        binding.etTextInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTextInput()
                true
            } else false
        }
        binding.btnProviderPicker.setOnClickListener { showProviderPickerSheet() }
        binding.btnSettings.setOnClickListener { showSettingsSheet(configStore.activeProviderId) }
        binding.btnPhoneControl.setOnClickListener { showPhoneControlSheet() }
        binding.btnDebugLogs.setOnClickListener { showDebugLogsSheet() }

        binding.btnConfirmApprove.setOnClickListener { replyConfirm(true) }
        binding.btnConfirmDeny.setOnClickListener { replyConfirm(false) }
    }

    private fun syncProviderHeader() {
        val spec = ProviderCatalog.byId(configStore.activeProviderId)
        val cfg = configStore.getSettings(spec.id)
        binding.tvProviderName.text = spec.name
        binding.tvModelName.text = cfg.model.ifBlank { spec.vendor }
        binding.providerDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(spec.accentHex)
        }
        binding.voiceOrb.setOrbState(if (callState == "idle") "idle" else "ready", spec.accentHex)
        binding.btnPhoneControl.setTextColor(
            if (configStore.phoneControlEnabled) Color.parseColor("#6EE7B7") else Color.parseColor("#94A3B8")
        )
    }

    private fun requestMicAndCall() {
        val cfg = configStore.getSettings(configStore.activeProviderId)
        if (!cfg.isConfigured()) {
            toast("请先填写 ${ProviderCatalog.byId(cfg.providerId).name} 的 API Key")
            showSettingsSheet(cfg.providerId)
            return
        }
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            micPermLauncher.launch(needed.toTypedArray())
        } else {
            beginLiveCall()
        }
    }

    private fun beginLiveCall() {
        val cfg = configStore.getSettings(configStore.activeProviderId)
        val spec = ProviderCatalog.byId(cfg.providerId)
        callState = "connecting"
        micMuted = false
        negotiatedVideo = null
        requirePlaybackAck = false
        transcriptAdapter.clear()
        binding.emptyCard.visibility = View.VISIBLE
        binding.tvBanner.visibility = View.GONE
        updateControls()
        setStatus("connecting", "正在连接 ${spec.name}...")

        LiveForegroundService.start(this, withScreen = false, status = "${spec.name} 实时通话中")

        val adapter = LiveProviderFactory.create(
            settings = cfg,
            phoneControlEnabled = configStore.phoneControlEnabled,
            listener = object : LiveAdapterListener {
                override fun onSessionReady(info: SessionReadyInfo) {
                    negotiatedVideo = info.negotiatedVideo
                    requirePlaybackAck = info.requirePlaybackAck
                    runOnUiThread {
                        callState = "live"
                        callStartMs = System.currentTimeMillis()
                        runCatching { audioEngine.start(info.outputSampleRate) }
                            .onFailure {
                                toast("启动音频失败: ${it.message}")
                                hangUp()
                                return@runOnUiThread
                            }
                        updateControls()
                        val action = pendingLaunchAction
                        pendingLaunchAction = null
                        when (action) {
                            "camera" -> toggleCamera()
                            "screen" -> toggleScreenShare()
                            "hok" -> mainHandler.postDelayed({
                                if (callState == "live") {
                                    activeAdapter?.sendText("帮我打开王者荣耀，点开始游戏进入大厅，关掉弹窗，去邮件、活动和战令免费区领每日礼包，注意不要点任何付费充值。")
                                }
                            }, 500L)
                        }
                    }
                }

                override fun onStatusChanged(state: String, detail: String) {
                    runOnUiThread {
                        setStatus(state, detail)
                        if (state == "closed" && callState != "idle") {
                            cleanupCallLocally(detail)
                        }
                    }
                }

                override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {
                    if (final && text.isNotBlank()) {
                        Log.i("OmniLive", "TRANSCRIPT [$role]: $text")
                    }
                    runOnUiThread {
                        binding.emptyCard.visibility = View.GONE
                        resizeOrb(if (cameraEngine.isActive) 92 else 124)
                        val count = transcriptAdapter.upsert(key, role, text, mode, final)
                        if (count > 0) binding.rvTranscripts.scrollToPosition(count - 1)
                    }
                }

                override fun onAudioChunk(pcm: ByteArray, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Boolean) {
                    audioEngine.enqueue(AudioPlayChunk(pcm, sampleRate, runId, turnId, chunkId, requireAck))
                }

                override fun onAudioDone(runId: String, turnId: String, requireAck: Boolean) {
                    audioEngine.markAudioDone(runId, turnId, requireAck)
                }

                override fun onAudioStop(runId: String, turnId: String, reason: String, requireAck: Boolean) {
                    audioEngine.stopPlayback(runId, turnId, reason, requireAck)
                }

                override fun onUsageReceipt(audioMs: Long, videoMs: Long, searchCount: Int) {
                    runOnUiThread {
                        val a = String.format(Locale.US, "%.1f", audioMs / 1000.0)
                        val v = String.format(Locale.US, "%.1f", videoMs / 1000.0)
                        showBanner("本次用量回执 · 语音 ${a}s · 视频 ${v}s")
                    }
                }

                override fun onDebugLog(dir: String, event: String, summary: String) {
                    appendLog(dir.uppercase(), event, summary)
                }

                override fun onError(code: String, message: String) {
                    appendLog("ERR", code, message)
                    runOnUiThread { toast("$code: $message") }
                }

                override suspend fun onExecuteTool(toolName: String, args: JSONObject): JSONObject {
                    return phoneController.executeTool(toolName, args)
                }
            }
        )
        activeAdapter = adapter
        adapter.connect()
    }

    private fun hangUp() {
        if (callState == "idle") return
        callState = "closing"
        setStatus("closing", "正在挂断并获取用量回执...")
        updateControls()

        cameraEngine.stop()
        screenEngine.stop()
        binding.cameraStage.visibility = View.GONE
        audioEngine.stop()
        hideConfirmCard()

        val adapter = activeAdapter
        activeAdapter = null
        adapter?.close()

        mainHandler.postDelayed({
            if (callState == "closing") cleanupCallLocally("通话已结束")
        }, 4800L)
    }

    private fun cleanupCallLocally(label: String) {
        callState = "idle"
        callStartMs = 0L
        micMuted = false
        cameraEngine.stop()
        screenEngine.stop()
        audioEngine.stop()
        hideConfirmCard()
        OmniAccessibilityService.instance?.hideStatusPill()
        OmniAccessibilityService.instance?.hideFloatingConfirm()
        LiveForegroundService.stop(this)
        binding.cameraStage.visibility = View.GONE
        binding.textComposer.visibility = View.GONE
        binding.tvVisionLiveBadge.visibility = View.GONE
        binding.voiceOrb.setVisionActive(false)
        binding.emptyCard.visibility = View.VISIBLE
        resizeOrb(186)
        pendingLaunchAction = null
        binding.tvSubMeta.text = "原生直连 · 实时音视频理解 · 离线 OCR 操控"
        setStatus("idle", label.ifBlank { "准备就绪 · 轻点声纹球或下方绿色通话键" })
        updateControls()
    }

    private fun toggleMic() {
        if (callState != "live") return
        micMuted = !micMuted
        audioEngine.setMuted(micMuted)
        activeAdapter?.setMicState(!micMuted)
        updateControls()
        toast(if (micMuted) "麦克风已静音" else "麦克风已开启")
    }

    private fun toggleCamera() {
        if (callState != "live") return
        if (cameraEngine.isActive) {
            cameraEngine.stop()
            binding.cameraStage.visibility = View.GONE
            binding.tvVisionLiveBadge.visibility = View.GONE
            binding.voiceOrb.setVisionActive(false)
            resizeOrb(if (transcriptAdapter.itemCount > 0) 124 else 186)
            activeAdapter?.setVideoState("camera", false)
            updateControls()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        } else {
            startCameraInternal()
        }
    }

    private fun startCameraInternal() {
        if (screenEngine.isActive) {
            screenEngine.stop()
            activeAdapter?.setVideoState("screen", false)
        }
        val neg = negotiatedVideo
        val useStream = neg?.mode == "stream" && !neg.codec.isNullOrBlank()
        val useJpeg = neg?.mode == "jpeg"
        binding.cameraStage.visibility = View.VISIBLE
        binding.emptyCard.visibility = View.GONE
        binding.btnTorch.text = "补光"
        binding.btnTorch.setTextColor(Color.WHITE)
        resizeOrb(92)

        val modeDesc = cameraEngine.start(
            videoCodec = if (useStream) neg?.codec else null,
            maxLongSide = neg?.maxLongSide ?: 640,
            bitrateKbps = neg?.bitrateKbps ?: 600,
            fps = neg?.fps ?: 8,
            enableContinuousJpeg = useJpeg
        )
        val liveVision = cameraEngine.isStreamingVideo || useJpeg
        if (cameraEngine.isStreamingVideo) {
            activeAdapter?.setVideoState("camera", true)
        }
        binding.videoModeBadge.text = "● $modeDesc"
        binding.voiceOrb.setVisionActive(liveVision)
        binding.tvVisionLiveBadge.text = "● $modeDesc"
        binding.tvVisionLiveBadge.visibility = if (liveVision) View.VISIBLE else View.GONE
        updateControls()
        if (cameraEngine.isStreamingVideo) {
            toast("已开启实时摄像头视觉理解，直接对准画面提问即可")
        }
    }

    private fun sendCameraSnapshot() {
        if (!cameraEngine.isActive || callState != "live") return
        val dataUrl = cameraEngine.captureSnapshotDataUrl()
        if (dataUrl == null) {
            toast("摄像头画面尚未就绪")
            return
        }
        activeAdapter?.sendImageSnapshot(dataUrl, "请看我刚拍的画面，简短告诉我你看到了什么。")
        toast("已发送当前画面给 AI")
    }

    private fun toggleScreenShare() {
        if (callState != "live") return
        if (screenEngine.isActive) {
            screenEngine.stop()
            activeAdapter?.setVideoState("screen", false)
            LiveForegroundService.start(this, withScreen = false)
            updateControls()
            toast("已停止共享屏幕")
            return
        }
        if (cameraEngine.isActive) {
            cameraEngine.stop()
            binding.cameraStage.visibility = View.GONE
            activeAdapter?.setVideoState("camera", false)
        }
        // Start foreground service with mediaProjection type before requesting projection on Android 14+
        LiveForegroundService.start(this, withScreen = true, status = "OmniLive 正在共享屏幕与语音对话")
        screenShareLauncher.launch(screenEngine.createConsentIntent())
    }

    private fun startScreenShareInternal(resultCode: Int, data: android.content.Intent) {
        val neg = negotiatedVideo
        runCatching {
            val desc = screenEngine.start(
                resultCode = resultCode,
                data = data,
                videoCodec = neg?.codec,
                maxLongSide = neg?.maxLongSide ?: 720,
                bitrateKbps = neg?.bitrateKbps ?: 600,
                fps = neg?.fps ?: 8
            )
            if (neg?.codec != null) {
                activeAdapter?.setVideoState("screen", true)
            }
            binding.voiceOrb.setVisionActive(true)
            binding.tvVisionLiveBadge.text = "● $desc"
            binding.tvVisionLiveBadge.visibility = View.VISIBLE
            showBanner("👁️ $desc（切到其他 App/游戏自动适配横竖屏）")
            updateControls()
        }.onFailure {
            toast("启动屏幕共享失败: ${it.message}")
            LiveForegroundService.start(this, withScreen = false)
        }
    }

    private fun manualInterrupt() {
        if (callState != "live") return
        audioEngine.stopPlayback(null, null, "user_button", requirePlaybackAck)
        activeAdapter?.cancelResponse()
        setStatus("listening", "已手动打断，请继续说...")
    }

    private fun triggerEmergencyStop() {
        hideConfirmCard()
        OmniAccessibilityService.instance?.hideStatusPill()
        OmniAccessibilityService.instance?.hideFloatingConfirm()
        phoneController.emergencyStop()
        audioEngine.stopPlayback(null, null, "emergency_stop", requirePlaybackAck)
        activeAdapter?.cancelResponse()
        syncProviderHeader()
        toast("已急停：AI 操控手机已暂停")
    }

    private fun submitTextInput() {
        val txt = binding.etTextInput.text.toString().trim()
        if (txt.isEmpty() || callState != "live") return
        binding.etTextInput.setText("")
        activeAdapter?.sendText(txt)
    }

    private fun showConfirmCard(req: PhoneConfirmRequest) {
        activeConfirmRequestId = req.requestId
        binding.tvConfirmSummary.text = req.summary
        binding.tvConfirmArgs.text = req.argsJson
        binding.confirmCard.visibility = View.VISIBLE
    }

    private fun hideConfirmCard() {
        activeConfirmRequestId = null
        binding.confirmCard.visibility = View.GONE
    }

    private fun replyConfirm(approved: Boolean) {
        val id = activeConfirmRequestId ?: return
        hideConfirmCard()
        phoneController.resolveConfirmation(id, approved)
        toast(if (approved) "已允许执行" else "已拒绝本次操作")
    }

    private fun setStatus(state: String, detail: String) {
        currentOrbState = state
        binding.tvStatus.text = detail
        val spec = ProviderCatalog.byId(configStore.activeProviderId)
        binding.voiceOrb.setOrbState(state, spec.accentHex)
    }

    private fun resizeOrb(dp: Int) {
        val px = (dp * resources.displayMetrics.density).toInt()
        val lp = binding.voiceOrb.layoutParams
        if (lp.width != px || lp.height != px) {
            lp.width = px
            lp.height = px
            binding.voiceOrb.layoutParams = lp
        }
    }

    private fun showBanner(text: String) {
        binding.tvBanner.text = text
        binding.tvBanner.visibility = View.VISIBLE
    }

    private fun updateControls() {
        val isIdle = callState == "idle"
        val isLive = callState == "live"
        binding.btnCall.setBackgroundResource(if (isIdle) R.drawable.bg_call_start else R.drawable.bg_call_end)
        binding.btnCall.setCompoundDrawablesWithIntrinsicBounds(
            0,
            if (isIdle) R.drawable.ic_call else R.drawable.ic_call_end,
            0,
            0
        )
        binding.btnCall.text = when (callState) {
            "idle" -> "通话"
            "connecting" -> "连接"
            "closing" -> "挂断"
            else -> "挂断"
        }
        binding.btnCall.setTextColor(if (isIdle) Color.parseColor("#04130B") else Color.WHITE)

        binding.btnMic.isEnabled = isLive
        binding.btnMic.text = if (micMuted) "已静音" else "麦克风"
        binding.btnMic.setCompoundDrawablesWithIntrinsicBounds(
            0,
            if (micMuted) R.drawable.ic_mic_off else R.drawable.ic_mic,
            0,
            0
        )
        binding.btnMic.setBackgroundResource(if (isLive && !micMuted) R.drawable.bg_ctrl_btn_active else R.drawable.bg_ctrl_btn)
        binding.btnMic.alpha = if (isLive) 1f else 0.42f

        binding.btnCamera.isEnabled = isLive
        binding.btnCamera.text = if (cameraEngine.isActive) "关镜头" else "实时视觉"
        binding.btnCamera.setBackgroundResource(if (cameraEngine.isActive) R.drawable.bg_ctrl_btn_active else R.drawable.bg_ctrl_btn)
        binding.btnCamera.alpha = if (isLive) 1f else 0.42f

        binding.btnInterrupt.isEnabled = isLive
        binding.btnInterrupt.alpha = if (isLive) 1f else 0.42f

        val kbOpen = binding.textComposer.visibility == View.VISIBLE
        binding.btnKeyboard.isEnabled = isLive
        binding.btnKeyboard.setBackgroundResource(if (kbOpen && isLive) R.drawable.bg_ctrl_btn_active else R.drawable.bg_ctrl_btn)
        binding.btnKeyboard.alpha = if (isLive) 1f else 0.42f

        binding.liveExtraStrip.visibility = if (isLive) View.VISIBLE else View.GONE
        binding.btnScreenShare.text = if (screenEngine.isActive) "⏹ 停止共享" else "🖥️ 共享屏幕"
        binding.btnScreenShare.setBackgroundResource(if (screenEngine.isActive) R.drawable.bg_vision_pill else R.drawable.bg_pill)
    }

    private fun refreshMossVoices(silent: Boolean) {
        val cfg = configStore.getSettings("moss_live")
        lifecycleScope.launch(Dispatchers.IO) {
            val fetched = MossLiveAdapter.fetchVoices(cfg.apiBaseUrl, cfg.apiKey)
            withContext(Dispatchers.Main) {
                mossVoices = fetched
                if (!silent) toast("已同步 ${fetched.size} 个 MOSS 音色")
            }
        }
    }

    private fun showProviderPickerSheet() {
        val dialog = BottomSheetDialog(this, R.style.OmniBottomSheet)
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 36, 40, 48)
        }
        box.addView(TextView(this).apply {
            text = "选择 Live 实时模型"
            textSize = 17f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 24)
        })

        for (spec in ProviderCatalog.specs) {
            val cfg = configStore.getSettings(spec.id)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(32, 26, 32, 26)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.bottomMargin = 20
                layoutParams = lp
            }
            val statusTag = if (cfg.isConfigured()) "已配置 · 直连" else "待填 Key"
            card.addView(TextView(this).apply {
                text = "${spec.name}   [$statusTag]"
                textSize = 15f
                setTextColor(if (spec.id == configStore.activeProviderId) Color.parseColor("#38BDF8") else Color.WHITE)
            })
            card.addView(TextView(this).apply {
                text = spec.description
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, 8, 0, 0)
            })
            card.setOnClickListener {
                if (callState != "idle") {
                    toast("请先挂断当前通话再切换厂商")
                    return@setOnClickListener
                }
                configStore.activeProviderId = spec.id
                syncProviderHeader()
                dialog.dismiss()
                if (!cfg.isConfigured()) {
                    showSettingsSheet(spec.id)
                } else {
                    toast("已切换到 ${spec.name}")
                }
            }
            box.addView(card)
        }
        scroll.addView(box)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun showSettingsSheet(providerId: String) {
        val spec = ProviderCatalog.byId(providerId)
        val cur = configStore.getSettings(providerId)
        val dialog = BottomSheetDialog(this, R.style.OmniBottomSheet)
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 36, 40, 48)
        }

        fun addLabel(title: String) {
            box.addView(TextView(this).apply {
                text = title
                textSize = 12.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, 18, 0, 6)
            })
        }

        fun addInput(initial: String, hint: String, password: Boolean = false, multiline: Boolean = false): EditText {
            return EditText(this).apply {
                setText(initial)
                this.hint = hint
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                setBackgroundResource(R.drawable.bg_card)
                setPadding(28, 22, 28, 22)
                textSize = 13.5f
                if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                if (multiline) minLines = 3
                box.addView(this)
            }
        }

        box.addView(TextView(this).apply {
            text = "${spec.name} 配置"
            textSize = 17f
            setTextColor(Color.WHITE)
        })

        addLabel(if (providerId == "moss_live") "平台 / API URL" else "WebSocket URL")
        val etUrl = addInput(if (providerId == "moss_live") cur.platformUrl else cur.wsUrl, "https://platform.moss.cn/ 或 wss://...")

        addLabel("API Key")
        val etKey = addInput(cur.apiKey, "sk-...", password = true)

        addLabel("模型")
        val modelChoices = spec.models
        val spModel = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, modelChoices.map { it.second })
            val idx = modelChoices.indexOfFirst { it.first == cur.model }.coerceAtLeast(0)
            setSelection(idx)
            setBackgroundResource(R.drawable.bg_card)
            box.addView(this)
        }
        val etCustomModel = if (providerId == "custom_realtime") {
            addLabel("自定义模型 ID")
            addInput(cur.model, "glm-realtime / step-1o-audio")
        } else null

        addLabel("音色")
        val voiceList = if (providerId == "moss_live") mossVoices else spec.defaultVoices
        val spVoice = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, voiceList.map { it.name })
            val idx = voiceList.indexOfFirst { it.id == cur.voiceId }.coerceAtLeast(0)
            setSelection(idx)
            setBackgroundResource(R.drawable.bg_card)
            box.addView(this)
        }

        addLabel("系统人设 / 指令")
        val etInst = addInput(cur.instructions, "你是自然亲切的实时语音助手...", multiline = true)

        val btnSave = Button(this).apply {
            text = "保存配置"
            setBackgroundColor(Color.parseColor("#38BDF8"))
            setTextColor(Color.parseColor("#070911"))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 32
            layoutParams = lp
            setOnClickListener {
                val urlVal = etUrl.text.toString().trim()
                val keyVal = etKey.text.toString().trim()
                val selectedModel = etCustomModel?.text?.toString()?.trim()?.ifBlank { cur.model }
                    ?: modelChoices.getOrNull(spModel.selectedItemPosition)?.first ?: cur.model
                val selectedVoice = voiceList.getOrNull(spVoice.selectedItemPosition)?.id ?: cur.voiceId
                val updated = if (providerId == "moss_live") {
                    val (p, a, w) = ProviderCatalog.resolveMossEndpoints(urlVal)
                    cur.copy(platformUrl = p, apiBaseUrl = a, wsUrl = w, apiKey = keyVal, model = selectedModel, voiceId = selectedVoice, instructions = etInst.text.toString())
                } else {
                    cur.copy(wsUrl = urlVal, apiKey = keyVal, model = selectedModel, voiceId = selectedVoice, instructions = etInst.text.toString())
                }
                configStore.saveSettings(updated)
                syncProviderHeader()
                if (callState == "live" && providerId == "moss_live" && selectedVoice != cur.voiceId) {
                    activeAdapter?.changeVoice(selectedVoice)
                }
                if (providerId == "moss_live") refreshMossVoices(silent = true)
                toast("配置已保存")
                dialog.dismiss()
            }
        }
        box.addView(btnSave)

        if (providerId == "moss_live") {
            val btnRefresh = Button(this).apply {
                text = "同步账号音色库"
                setBackgroundColor(Color.parseColor("#1E293B"))
                setTextColor(Color.WHITE)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = 14
                layoutParams = lp
                setOnClickListener {
                    refreshMossVoices(silent = false)
                    dialog.dismiss()
                }
            }
            box.addView(btnRefresh)
        }

        scroll.addView(box)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun showPhoneControlSheet() {
        val dialog = BottomSheetDialog(this, R.style.OmniBottomSheet)
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 36, 40, 48)
        }

        val a11yOk = OmniAccessibilityService.isConnected()
        box.addView(TextView(this).apply {
            text = "手机操控 & 无障碍权限中心"
            textSize = 17f
            setTextColor(Color.WHITE)
        })
        box.addView(TextView(this).apply {
            text = "无障碍操控服务状态：${if (a11yOk) "✓ 已开启（支持全局点击/滑动/打字/读屏）" else "✕ 未开启（点击下方按钮前往系统设置开启「OmniLive AI 手机操控服务」）"}"
            textSize = 12.5f
            setTextColor(if (a11yOk) Color.parseColor("#6EE7B7") else Color.parseColor("#FDE68A"))
            setPadding(0, 14, 0, 14)
        })

        box.addView(Button(this).apply {
            text = if (a11yOk) "前往系统无障碍设置" else "一键前往开启无障碍操控权限"
            setBackgroundColor(Color.parseColor("#38BDF8"))
            setTextColor(Color.parseColor("#070911"))
            setOnClickListener { phoneController.openAccessibilitySettings() }
        })

        val toggleBtn = Button(this).apply {
            text = if (configStore.phoneControlEnabled) "当前：允许 AI 语音操控手机（点此暂停）" else "当前：已暂停 AI 操控（点此开启）"
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.WHITE)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = 14
            layoutParams = lp
            setOnClickListener {
                configStore.phoneControlEnabled = !configStore.phoneControlEnabled
                syncProviderHeader()
                dialog.dismiss()
                toast(if (configStore.phoneControlEnabled) "已开启 AI 操控手机" else "已暂停 AI 操控手机")
            }
        }
        box.addView(toggleBtn)

        box.addView(TextView(this).apply {
            text = "安全确认策略（当前：${configStore.safetyMode}）"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 22, 0, 8)
        })

        val modes = listOf("tiered" to "分级确认（推荐）", "confirm_all" to "全部操作需确认", "auto_all" to "全自动免确认")
        for ((key, label) in modes) {
            box.addView(Button(this).apply {
                text = if (configStore.safetyMode == key) "● $label" else label
                setBackgroundColor(if (configStore.safetyMode == key) Color.parseColor("#0E7490") else Color.parseColor("#162038"))
                setTextColor(Color.WHITE)
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = 8
                layoutParams = lp
                setOnClickListener {
                    configStore.safetyMode = key
                    toast("已切换为：$label")
                    dialog.dismiss()
                }
            })
        }

        box.addView(TextView(this).apply {
            text = "最近操控记录"
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 24, 0, 8)
        })
        val logsText = synchronized(phoneController.recentActions) {
            phoneController.recentActions.takeLast(12).reversed().joinToString("\n") {
                "[${it.status}] ${it.summary} ${it.detail}"
            }.ifBlank { "暂无操控记录。通话中可直接说「帮我打开微信」「往下滑一下」「看看屏幕上有什么」。" }
        }
        box.addView(TextView(this).apply {
            text = logsText
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(24, 20, 24, 20)
        })

        scroll.addView(box)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun showDebugLogsSheet() {
        val dialog = BottomSheetDialog(this, R.style.OmniBottomSheet)
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 32, 36, 48)
        }
        box.addView(TextView(this).apply {
            text = "实时协议调试日志"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        })
        val content = synchronized(debugLogs) {
            debugLogs.takeLast(120).joinToString("\n").ifBlank { "暂无日志" }
        }
        box.addView(Button(this).apply {
            text = "复制全部日志"
            setBackgroundColor(Color.parseColor("#1E293B"))
            setTextColor(Color.parseColor("#7DD3FC"))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = 16
            layoutParams = lp
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("OmniLiveLogs", content))
                toast("已复制协议日志到剪贴板")
            }
        })
        box.addView(TextView(this).apply {
            text = content
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundResource(R.drawable.bg_card)
            setPadding(22, 18, 22, 18)
        })
        scroll.addView(box)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun appendLog(dir: String, event: String, summary: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $dir $event: ${summary.take(180)}"
        Log.i("OmniLive", line)
        synchronized(debugLogs) {
            debugLogs.add(line)
            if (debugLogs.size > 200) debugLogs.removeAt(0)
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(uiTick)
        hangUp()
        super.onDestroy()
    }
}
