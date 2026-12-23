package com.omnilive.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.omnilive.app.audio.AudioEngineListener
import com.omnilive.app.audio.AudioPlayChunk
import com.omnilive.app.audio.NativeAudioEngine
import com.omnilive.app.databinding.ActivityMainBinding
import com.omnilive.app.media.CameraCaptureEngine
import com.omnilive.app.media.ScreenShareEngine
import com.omnilive.app.model.AppConfigStore
import com.omnilive.app.model.ConversationHistoryStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.QuickPreset
import com.omnilive.app.model.QuickPresetStore
import com.omnilive.app.model.SavedSession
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
import com.omnilive.app.stage.StageBoardDialog
import com.omnilive.app.stage.StageBoardState
import com.omnilive.app.stage.StagePromptOverlay
import com.omnilive.app.stage.StagePromptRequest
import com.omnilive.app.stage.VoiceIntentParser
import com.omnilive.app.ui.OmniSheets
import com.omnilive.app.ui.SetupWizardSheet
import com.omnilive.app.ui.TranscriptAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configStore: AppConfigStore
    private lateinit var historyStore: ConversationHistoryStore
    private lateinit var presetStore: QuickPresetStore
    private lateinit var audioEngine: NativeAudioEngine
    private lateinit var cameraEngine: CameraCaptureEngine
    private lateinit var screenEngine: ScreenShareEngine
    private lateinit var phoneController: PhoneAgentController
    private lateinit var stageBoardDialog: StageBoardDialog
    private val stagePromptOverlay = StagePromptOverlay()
    private val transcriptAdapter = TranscriptAdapter()
    private var stageBoardState = StageBoardState()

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
    private var currentSessionId = ""
    private var lastAudioUsageSec = 0.0
    private var lastVideoUsageSec = 0.0
    private var showingTranscriptStage = false
    private var activeConfirmRequestId: String? = null
    private var pendingPreset: QuickPreset? = null
    @Volatile private var activityForeground = false

    private val micPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        val audioOk = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (audioOk) beginLiveCall() else toast("需要麦克风权限才能进行实时语音通话")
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

    private val photoPickerLauncher = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) sendGalleryImage(uri)
    }

    private val uiTick = object : Runnable {
        override fun run() {
            val inLv = audioEngine.inputLevel
            val outLv = audioEngine.outputLevel
            binding.voiceOrb.setLevels(inLv, outLv)
            if (callState == "live" && callStartMs > 0L) {
                if (!activityForeground) {
                    OmniAccessibilityService.instance?.updateHudAudioLevels(inLv, outLv)
                }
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
        historyStore = ConversationHistoryStore(this)
        presetStore = QuickPresetStore(this)

        initEngines()
        initViews()
        renderPresets()
        syncProviderHeader()
        renderStageState()
        refreshMossVoices(silent = true)
        mainHandler.post(uiTick)
        if (SetupWizardSheet.shouldAutoShow(this, configStore)) {
            mainHandler.postDelayed({ openSetupWizard() }, 350L)
        }
    }

    override fun onResume() {
        super.onResume()
        activityForeground = true
        OmniAccessibilityService.instance?.hideStatusPill()
    }

    override fun onPause() {
        activityForeground = false
        if (callState == "live" && (screenEngine.isActive || configStore.phoneControlEnabled)) {
            val label = if (screenEngine.isActive) "盯屏中" else "聆听中"
            OmniAccessibilityService.instance?.showStatusPill(
                message = label,
                micMuted = micMuted,
                statusDotColor = Color.parseColor("#10B981"),
                onToggleMic = { toggleMicFromOverlay() },
                onInterrupt = { runOnUiThread { manualInterrupt() } },
                onStartLasso = { runOnUiThread { startScreenLassoFlow() } },
                onEmergencyStop = { runOnUiThread { triggerEmergencyStop() } }
            )
        }
        super.onPause()
    }

    private fun initEngines() {
        stageBoardDialog = StageBoardDialog(
            activity = this,
            onMinimized = {
                stageBoardState = stageBoardState.withMinimized(true)
                updateStageBoardUi()
            },
            onClosed = {
                stageBoardState = stageBoardState.withClosed()
                updateStageBoardUi()
            }
        )

        phoneController = PhoneAgentController(this, configStore, object : PhoneControlUiBridge {
            override fun isActivityForeground(): Boolean = activityForeground
            override fun isMicMuted(): Boolean = micMuted
            override fun onConfirmRequested(req: PhoneConfirmRequest) {
                runOnUiThread { showConfirmCard(req) }
            }
            override fun onActionLogged(record: PhoneActionRecord) {
                appendLog("SYS", "phone.${record.toolName}", "${record.status}: ${record.summary}")
                runOnUiThread {
                    val icon = when (record.status) {
                        "done" -> "✓"
                        "denied", "blocked" -> "🛡️"
                        else -> "!"
                    }
                    showBanner("$icon 手机操控 · ${record.summary}")
                    // Show sleek inline action card directly inside transcript stream
                    showingTranscriptStage = true
                    renderStageState()
                    val count = transcriptAdapter.upsertAction(record.actionId, record.summary, record.status, record.detail)
                    if (count > 0) binding.rvTranscripts.scrollToPosition(count - 1)
                }
            }
            override fun onEmergencyStopTriggered() {
                runOnUiThread { triggerEmergencyStop() }
            }
            override fun onToggleMicFromOverlay(): Boolean = toggleMicFromOverlay()
            override fun onInterruptFromOverlay() {
                runOnUiThread { manualInterrupt() }
            }
            override fun onStartLassoFromOverlay() {
                runOnUiThread { startScreenLassoFlow() }
            }
            override fun onStageBoardShow(title: String, markdown: String, mode: String) {
                runOnUiThread {
                    stageBoardState = stageBoardState.withShow(title, markdown, mode)
                    stageBoardDialog.showOrUpdate(stageBoardState, append = false)
                    updateStageBoardUi()
                }
            }
            override fun onStageBoardUpdate(title: String?, markdown: String, append: Boolean) {
                runOnUiThread {
                    stageBoardState = stageBoardState.withUpdate(title, markdown, append)
                    stageBoardDialog.showOrUpdate(stageBoardState, append = append)
                    updateStageBoardUi()
                }
            }
            override fun onStageBoardClose() {
                runOnUiThread {
                    stageBoardDialog.close()
                }
            }
            override fun onStagePromptRequested(req: StagePromptRequest, onSelected: (String?) -> Unit) {
                runOnUiThread {
                    stagePromptOverlay.showInApp(this@MainActivity, req, onSelected)
                }
            }
        })

        audioEngine = NativeAudioEngine(this, object : AudioEngineListener {
            override fun onMicPcm16(pcm640: ByteArray, captureSamples: Long) {
                if (callState == "live") activeAdapter?.sendAudioPcm16(pcm640)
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
                if (callState == "live") activeAdapter?.sendVideoEncoded("camera", samples, key, encoded)
            },
            onJpegFrame = { jpegBytes ->
                if (callState == "live") activeAdapter?.sendVideoJpeg(jpegBytes)
            },
            onStatsChanged = { label, fps ->
                runOnUiThread {
                    val fpsText = if (fps > 0) " · ${fps}fps" else ""
                    binding.videoModeBadge.text = "● $label$fpsText"
                }
            }
        )

        screenEngine = ScreenShareEngine(
            context = this,
            getCaptureSamples = { audioEngine.getCaptureSamples() },
            onEncodedFrame = { samples, key, encoded ->
                if (callState == "live") activeAdapter?.sendVideoEncoded("screen", samples, key, encoded)
            },
            onJpegFrame = { jpeg ->
                if (callState == "live") activeAdapter?.sendVideoJpeg(jpeg)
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
        binding.rvTranscripts.itemAnimator = null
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
        binding.btnAddPreset.setOnClickListener {
            OmniSheets.showPresetEditor(this, presetStore, null) { renderPresets() }
        }
        binding.btnBackToLaunchpad.setOnClickListener {
            showingTranscriptStage = false
            binding.tvBanner.visibility = View.GONE
            renderStageState()
        }
        binding.btnCopyTranscript.setOnClickListener {
            val msgs = transcriptAdapter.exportMessages()
            if (msgs.isEmpty()) return@setOnClickListener
            val spec = ProviderCatalog.byId(configStore.activeProviderId)
            val cfg = configStore.getSettings(spec.id)
            val md = ConversationHistoryStore.exportAsMarkdown(
                SavedSession("tmp", spec.id, spec.name, cfg.model, System.currentTimeMillis(), 0, lastAudioUsageSec, lastVideoUsageSec, msgs)
            )
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OmniLiveTranscript", md))
            toast("已复制当前对话（Markdown 格式）")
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
            if (callState == "live") toast("音频输出已切换：${audioEngine.cycleRoute()}")
        }
        binding.btnScreenShare.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleScreenShare()
        }
        binding.btnScreenLasso.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            startScreenLassoFlow()
        }
        binding.btnStageBoard.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            stageBoardDialog.reopenIfHasContent()
        }
        binding.tvStageBoardMiniBar.setOnClickListener {
            stageBoardDialog.reopenIfHasContent()
        }
        binding.btnGalleryAsk.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            openGalleryPicker()
        }
        binding.btnPickPhoto.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            openGalleryPicker()
        }
        binding.btnLiveVoice.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val pid = configStore.activeProviderId
            val spec = ProviderCatalog.byId(pid)
            val cfg = configStore.getSettings(pid)
            val voices = if (pid == "moss_live") mossVoices else spec.defaultVoices
            OmniSheets.showVoiceQuickPicker(this, pid, cfg.voiceId, voices) { picked ->
                configStore.saveSettings(cfg.copy(voiceId = picked.id))
                if (callState == "live" && pid == "moss_live") {
                    activeAdapter?.changeVoice(picked.id)
                }
                toast("已切换音色：${picked.name}")
            }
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
                submitTextInput(); true
            } else false
        }

        binding.btnProviderPicker.setOnClickListener {
            OmniSheets.showProviderPicker(this, configStore, callState) { pid, configured ->
                syncProviderHeader()
                if (!configured) openSettings(pid) else toast("已切换到 ${ProviderCatalog.byId(pid).name}")
            }
        }
        binding.btnHistory.setOnClickListener {
            OmniSheets.showHistorySheet(this, historyStore) { session ->
                if (callState != "idle") {
                    toast("请先挂断当前通话再回看历史记录")
                    return@showHistorySheet
                }
                transcriptAdapter.loadMessages(session.messages)
                showingTranscriptStage = true
                renderStageState()
                showBanner("历史会话 · ${session.providerName} · ${session.messages.size} 条记录")
            }
        }
        binding.btnSettings.setOnClickListener { openSettings(configStore.activeProviderId) }
        binding.btnPhoneControl.setOnClickListener {
            OmniSheets.showPhoneControlSheet(
                activity = this,
                configStore = configStore,
                phoneController = phoneController,
                onStateChanged = { syncProviderHeader() },
                onOpenSetupWizard = { openSetupWizard() }
            )
        }
        binding.btnDebugLogs.setOnClickListener { OmniSheets.showDebugLogs(this, debugLogs) }
        binding.btnConfirmApprove.setOnClickListener { replyConfirm(true) }
        binding.btnConfirmDeny.setOnClickListener { replyConfirm(false) }
    }

    private fun openSettings(providerId: String) {
        OmniSheets.showSettings(
            activity = this,
            providerId = providerId,
            configStore = configStore,
            mossVoices = mossVoices,
            onVoicesSynced = { mossVoices = it },
            onSaved = { updated, voiceChanged ->
                syncProviderHeader()
                if (callState == "live" && providerId == "moss_live" && voiceChanged) {
                    activeAdapter?.changeVoice(updated.voiceId)
                }
                if (providerId == "moss_live") refreshMossVoices(silent = true)
                toast("配置已保存")
            }
        )
    }

    private fun renderPresets() {
        val container = binding.presetGridContainer
        container.removeAllViews()
        val presets = presetStore.listPresets()
        val dp = resources.displayMetrics.density
        val pad = (12 * dp).toInt()
        val gap = (5 * dp).toInt()

        var i = 0
        while (i < presets.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (9 * dp).toInt() }
            }
            for (col in 0 until 2) {
                val p = presets.getOrNull(i + col)
                if (p == null) {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = gap }
                    })
                    continue
                }
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_quick_chip)
                    setPadding(pad, pad, pad, pad)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (col == 0) marginEnd = gap else marginStart = gap
                    }
                }
                card.addView(TextView(this).apply {
                    text = "${p.emoji} ${p.title}"
                    textSize = 13f
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    maxLines = 1
                })
                card.addView(TextView(this).apply {
                    text = p.subtitle.ifBlank { p.promptText.take(18) }
                    textSize = 10.5f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(0, (3 * dp).toInt(), 0, 0)
                    maxLines = 1
                })
                card.setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    executePreset(p)
                }
                card.setOnLongClickListener {
                    OmniSheets.showPresetEditor(this, presetStore, p) { renderPresets() }
                    true
                }
                row.addView(card)
            }
            container.addView(row)
            i += 2
        }
    }

    private fun executePreset(p: QuickPreset) {
        when (p.actionType) {
            "phone_sheet" -> OmniSheets.showPhoneControlSheet(
                activity = this,
                configStore = configStore,
                phoneController = phoneController,
                onStateChanged = { syncProviderHeader() },
                onOpenSetupWizard = { openSetupWizard() }
            )
            "camera" -> if (callState == "live") {
                if (!cameraEngine.isActive) toggleCamera()
            } else {
                pendingPreset = p
                requestMicAndCall()
            }
            "screen" -> if (callState == "live") {
                if (!screenEngine.isActive) toggleScreenShare()
            } else {
                pendingPreset = p
                requestMicAndCall()
            }
            "lasso" -> if (callState == "live") {
                startScreenLassoFlow()
            } else {
                pendingPreset = p
                requestMicAndCall()
            }
            else -> if (callState == "live") {
                if (p.promptText.isNotBlank()) {
                    activeAdapter?.sendText(p.promptText)
                    toast("已派发：${p.title}")
                }
            } else {
                pendingPreset = p
                requestMicAndCall()
            }
        }
    }

    /** Single source of truth for Launchpad vs Transcript stage — completely prevents overlap! */
    private fun renderStageState() {
        val showTranscripts = showingTranscriptStage || cameraEngine.isActive
        binding.launchpadStage.visibility = if (showTranscripts) View.GONE else View.VISIBLE
        binding.transcriptStage.visibility = if (showTranscripts) View.VISIBLE else View.GONE
        binding.transcriptTopBar.visibility =
            if (showTranscripts && callState == "idle" && transcriptAdapter.itemCount > 0) View.VISIBLE else View.GONE
        val orbDp = when {
            cameraEngine.isActive -> 88
            showTranscripts -> 118
            else -> 164
        }
        resizeOrb(orbDp)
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
        binding.voiceOrb.setOrbState(if (callState == "idle") "idle" else currentOrbState, spec.accentHex)
        binding.btnPhoneControl.setTextColor(
            if (configStore.phoneControlEnabled) Color.parseColor("#6EE7B7") else Color.parseColor("#94A3B8")
        )
    }

    private fun requestMicAndCall() {
        val cfg = configStore.getSettings(configStore.activeProviderId)
        if (!cfg.isConfigured()) {
            toast("请先填写 ${ProviderCatalog.byId(cfg.providerId).name} 的 API Key")
            openSettings(cfg.providerId)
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
        if (needed.isNotEmpty()) micPermLauncher.launch(needed.toTypedArray()) else beginLiveCall()
    }

    private fun beginLiveCall() {
        val cfg = configStore.getSettings(configStore.activeProviderId)
        val spec = ProviderCatalog.byId(cfg.providerId)
        callState = "connecting"
        micMuted = false
        negotiatedVideo = null
        requirePlaybackAck = false
        currentSessionId = UUID.randomUUID().toString().take(12)
        lastAudioUsageSec = 0.0
        lastVideoUsageSec = 0.0
        transcriptAdapter.clear()
        showingTranscriptStage = false
        binding.tvBanner.visibility = View.GONE
        renderStageState()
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
                        val wasAlreadyLive = (callState == "live")
                        callState = "live"
                        if (!wasAlreadyLive) {
                            callStartMs = System.currentTimeMillis()
                            runCatching { audioEngine.start(info.outputSampleRate) }
                                .onFailure {
                                    toast("启动音频失败: ${it.message}")
                                    hangUp()
                                    return@runOnUiThread
                                }
                        }
                        updateControls()
                        val preset = pendingPreset
                        pendingPreset = null
                        if (preset != null) {
                            when (preset.actionType) {
                                "camera" -> toggleCamera()
                                "screen" -> toggleScreenShare()
                                "lasso" -> startScreenLassoFlow()
                                "prompt" -> if (preset.promptText.isNotBlank()) {
                                    mainHandler.postDelayed({
                                        if (callState == "live") activeAdapter?.sendText(preset.promptText)
                                    }, 450L)
                                }
                            }
                        }
                    }
                }

                override fun onStatusChanged(state: String, detail: String) {
                    runOnUiThread {
                        setStatus(state, detail)
                        val dotColor = when (state) {
                            "listening" -> Color.parseColor("#10B981")
                            "thinking", "reconnecting" -> Color.parseColor("#F59E0B")
                            "speaking" -> Color.parseColor("#818CF8")
                            else -> Color.parseColor("#38BDF8")
                        }
                        val hudLabel = when (state) {
                            "listening" -> if (screenEngine.isActive) "盯屏聆听" else "聆听中"
                            "thinking" -> "思考中"
                            "reconnecting" -> "自动重连中"
                            "speaking" -> "AI 回复中"
                            else -> if (screenEngine.isActive) "盯屏中" else "通话中"
                        }
                        OmniAccessibilityService.instance?.updateStatusPillState(message = hudLabel, statusDotColor = dotColor)
                        if (state == "reconnecting") {
                            showBanner("🔄 $detail")
                        } else if (state == "closed" && callState != "idle") {
                            cleanupCallLocally(detail)
                        }
                    }
                }

                override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {
                    if (final && text.isNotBlank()) Log.i("OmniLive", "TRANSCRIPT [$role]: $text")
                    if (role == "user" && final && text.isNotBlank()) {
                        handleUserVoiceControlLoop(text)
                    }
                    runOnUiThread {
                        showingTranscriptStage = true
                        renderStageState()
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
                    lastAudioUsageSec = audioMs / 1000.0
                    lastVideoUsageSec = videoMs / 1000.0
                    runOnUiThread {
                        persistCurrentSession()
                        val a = String.format(Locale.US, "%.1f", lastAudioUsageSec)
                        val v = String.format(Locale.US, "%.1f", lastVideoUsageSec)
                        showBanner("本次用量回执 · 语音 ${a}s · 视频 ${v}s（已归档至历史）")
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

    private fun persistCurrentSession() {
        val msgs = transcriptAdapter.exportMessages()
        if (msgs.isEmpty() || currentSessionId.isBlank()) return
        val spec = ProviderCatalog.byId(configStore.activeProviderId)
        val cfg = configStore.getSettings(spec.id)
        val durSec = if (callStartMs > 0L) ((System.currentTimeMillis() - callStartMs) / 1000).toInt().coerceAtLeast(1) else 0
        historyStore.saveOrUpdate(
            SavedSession(
                id = currentSessionId,
                providerId = spec.id,
                providerName = spec.name,
                model = cfg.model,
                startedAtMs = if (callStartMs > 0L) callStartMs else System.currentTimeMillis(),
                durationSec = durSec,
                audioUsageSec = lastAudioUsageSec,
                videoUsageSec = lastVideoUsageSec,
                messages = msgs
            )
        )
    }

    private fun hangUp() {
        if (callState == "idle") return
        persistCurrentSession()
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
        }, 4200L)
    }

    private fun cleanupCallLocally(label: String) {
        persistCurrentSession()
        callState = "idle"
        callStartMs = 0L
        micMuted = false
        cameraEngine.stop()
        screenEngine.stop()
        audioEngine.stop()
        hideConfirmCard()
        stagePromptOverlay.dismiss()
        stageBoardDialog.close()
        OmniAccessibilityService.instance?.hideStatusPill()
        OmniAccessibilityService.instance?.hideFloatingConfirm()
        OmniAccessibilityService.instance?.hideFloatingStagePrompt()
        OmniAccessibilityService.instance?.clearScreenAnnotations()
        LiveForegroundService.stop(this)
        binding.cameraStage.visibility = View.GONE
        binding.cameraToolbar.visibility = View.GONE
        binding.textComposer.visibility = View.GONE
        binding.tvVisionLiveBadge.visibility = View.GONE
        binding.tvStageBoardMiniBar.visibility = View.GONE
        binding.voiceOrb.setVisionActive(false)
        pendingPreset = null
        // Keep transcripts cleanly visible if the call had messages (NO overlap with launchpad!)
        showingTranscriptStage = transcriptAdapter.itemCount > 0
        renderStageState()
        binding.tvSubMeta.text = "v3.0 灵动胶囊 · 圈画提问 · AI 交互白板 · 精准操控"
        setStatus("idle", label.ifBlank { "准备就绪 · 轻点声纹球或下方绿色通话键" })
        updateControls()
    }

    private fun toggleMicFromOverlay(): Boolean {
        if (callState != "live") return micMuted
        micMuted = !micMuted
        audioEngine.setMuted(micMuted)
        activeAdapter?.setMicState(!micMuted)
        runOnUiThread { updateControls() }
        return micMuted
    }

    private fun toggleMic() {
        if (callState != "live") return
        micMuted = !micMuted
        audioEngine.setMuted(micMuted)
        activeAdapter?.setMicState(!micMuted)
        OmniAccessibilityService.instance?.updateStatusPillState(micMuted = micMuted)
        updateControls()
        toast(if (micMuted) "麦克风已静音" else "麦克风已开启")
    }

    private fun toggleCamera() {
        if (callState != "live") return
        if (cameraEngine.isActive) {
            cameraEngine.stop()
            binding.cameraStage.visibility = View.GONE
            binding.cameraToolbar.visibility = View.GONE
            binding.tvVisionLiveBadge.visibility = View.GONE
            binding.voiceOrb.setVisionActive(false)
            renderStageState()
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
        binding.cameraToolbar.visibility = View.VISIBLE
        binding.tvVisionLiveBadge.visibility = View.GONE
        binding.btnTorch.text = "补光"
        binding.btnTorch.setTextColor(Color.WHITE)
        renderStageState()

        val modeDesc = cameraEngine.start(
            videoCodec = if (useStream) neg?.codec else null,
            maxLongSide = neg?.maxLongSide ?: 640,
            bitrateKbps = neg?.bitrateKbps ?: 600,
            fps = neg?.fps ?: 8,
            enableContinuousJpeg = useJpeg
        )
        val liveVision = cameraEngine.isStreamingVideo || useJpeg
        if (cameraEngine.isStreamingVideo) activeAdapter?.setVideoState("camera", true)
        binding.videoModeBadge.text = "● $modeDesc"
        binding.voiceOrb.setVisionActive(liveVision)
        updateControls()
        if (cameraEngine.isStreamingVideo) toast("已开启实时摄像头视觉理解，直接对准画面提问即可")
    }

    private fun sendCameraSnapshot() {
        if (!cameraEngine.isActive || callState != "live") return
        val dataUrl = cameraEngine.captureSnapshotDataUrl() ?: return toast("摄像头画面尚未就绪")
        activeAdapter?.sendImageSnapshot(dataUrl, "请看我刚拍的高清特写画面，简短告诉我你看到了什么。")
        toast("已发送高清特写给 AI")
    }

    private fun openGalleryPicker() {
        if (callState != "live") return toast("请先发起通话后再发相册图片")
        photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun sendGalleryImage(uri: Uri) {
        if (callState != "live") return
        val promptDraft = binding.etTextInput.text.toString().trim()
        if (promptDraft.isNotEmpty()) binding.etTextInput.setText("")
        lifecycleScope.launch(Dispatchers.IO) {
            val dataUrl = runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val raw = BitmapFactory.decodeStream(stream) ?: return@use null
                    val longest = maxOf(raw.width, raw.height)
                    val scale = minOf(1f, 1024f / longest.toFloat())
                    val scaled = if (scale < 1f) {
                        Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1), true)
                            .also { raw.recycle() }
                    } else raw
                    val baos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    scaled.recycle()
                    "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                }
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (dataUrl == null) {
                    toast("读取相册图片失败")
                } else {
                    val prompt = promptDraft.ifBlank { "请帮我分析这张图片里的内容，简短清晰地回答我。" }
                    activeAdapter?.sendImageSnapshot(dataUrl, prompt)
                    toast("已发送相册图片给 AI")
                }
            }
        }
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
            if (neg?.codec != null) activeAdapter?.setVideoState("screen", true)
            binding.voiceOrb.setVisionActive(true)
            binding.tvVisionLiveBadge.text = "● $desc"
            binding.tvVisionLiveBadge.visibility = View.VISIBLE
            showBanner("👁️ $desc（切到横屏游戏自动适配 8fps 平滑推流）")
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

    private fun openSetupWizard() {
        SetupWizardSheet.show(
            activity = this,
            configStore = configStore,
            phoneController = phoneController,
            onOpenSettings = { openSettings(configStore.activeProviderId) },
            onRequestMic = { requestMicAndCall() },
            onVoicesSynced = { voices -> mossVoices = voices }
        )
    }

    private fun updateStageBoardUi() {
        val showMini = stageBoardState.hasContent() && stageBoardState.isVisible && stageBoardState.isMinimized
        binding.tvStageBoardMiniBar.visibility = if (showMini) View.VISIBLE else View.GONE
        if (showMini) {
            binding.tvStageBoardMiniBar.text = "📋 白板：${stageBoardState.title}（轻点继续展开）"
        }
        binding.btnStageBoard.setBackgroundResource(
            if (stageBoardState.hasContent() && stageBoardState.isVisible) R.drawable.bg_vision_pill else R.drawable.bg_pill
        )
    }

    /**
     * Mossdive Cross-App Circle-to-Ask (Screen Lasso):
     * Captures a clean native screenshot via AccessibilityService, launches the translucent finger-draw
     * ink overlay over the current screen, then pushes the annotated screenshot + normalized bbox prompt.
     */
    private fun startScreenLassoFlow() {
        if (callState != "live") {
            toast("请先发起通话后再使用圈画提问")
            return
        }
        val svc = OmniAccessibilityService.instance
        if (svc == null) {
            toast("请先开启「OmniLive AI 手机操控服务」无障碍权限以支持跨 App 圈画")
            openSetupWizard()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val bmp = svc.captureCleanBitmap()
            withContext(Dispatchers.Main) {
                if (bmp == null) {
                    toast("暂无法截取当前屏幕，请稍后再试")
                    return@withContext
                }
                svc.startScreenLasso(
                    baseScreenshot = bmp,
                    onComplete = { dataUrl, bounds ->
                        val prompt = bounds.buildPromptInstruction()
                        activeAdapter?.sendImageSnapshot(dataUrl, prompt)
                        runOnUiThread {
                            showingTranscriptStage = true
                            renderStageState()
                            val count = transcriptAdapter.upsert(
                                "u:lasso:${System.currentTimeMillis()}",
                                "user",
                                "✏️ [圈画屏幕提问 · 区域 (${(bounds.cx * 100).toInt()}%, ${(bounds.cy * 100).toInt()}%)]",
                                "replace",
                                true
                            )
                            if (count > 0) binding.rvTranscripts.scrollToPosition(count - 1)
                            toast("已将圈选区域发给 AI，直接开口提问即可")
                        }
                    },
                    onCancel = {}
                )
            }
        }
    }

    /**
     * Hands-free Mossdive voice safety & decision loop:
     * 1. Verbal approve/deny when sensitive phone confirmation card is open
     * 2. Verbal option pick ("选第二个" / option text) when Stage Prompt card is open
     * 3. Urgent voice "停 / 别动 / 急停" halts active AI phone control immediately
     */
    private fun handleUserVoiceControlLoop(userText: String) {
        if (phoneController.hasPendingConfirmation()) {
            val decision = phoneController.tryResolveConfirmationByVoice(userText)
            if (decision != null) {
                runOnUiThread {
                    hideConfirmCard()
                    toast(if (decision) "🎙️ 已口头允许执行" else "🎙️ 已口头拒绝操作")
                }
                return
            }
        }
        if (phoneController.hasPendingStagePrompt()) {
            val picked = phoneController.tryResolveStagePromptByVoice(userText)
            if (picked != null) {
                runOnUiThread {
                    stagePromptOverlay.dismiss()
                    toast(if (picked == "__CANCEL__") "🎙️ 已口头取消卡片" else "🎙️ 已口头选择：$picked")
                }
                return
            }
        }
        if (phoneController.isActivelyControllingPhone() && VoiceIntentParser.parseEmergencyStopIntent(userText)) {
            runOnUiThread {
                triggerEmergencyStop()
                toast("🎙️ 收到口头指令，已立即急停操控")
            }
        }
    }

    private fun triggerEmergencyStop() {
        hideConfirmCard()
        stagePromptOverlay.dismiss()
        OmniAccessibilityService.instance?.hideStatusPill()
        OmniAccessibilityService.instance?.hideFloatingConfirm()
        OmniAccessibilityService.instance?.hideFloatingStagePrompt()
        OmniAccessibilityService.instance?.clearScreenAnnotations()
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
        binding.voiceOrb.setOrbState(if (state == "reconnecting") "connecting" else state, spec.accentHex)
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
        binding.btnCall.setCompoundDrawablesWithIntrinsicBounds(0, if (isIdle) R.drawable.ic_call else R.drawable.ic_call_end, 0, 0)
        binding.btnCall.text = when (callState) {
            "idle" -> "通话"
            "connecting" -> "连接"
            else -> "挂断"
        }
        binding.btnCall.setTextColor(if (isIdle) Color.parseColor("#04130B") else Color.WHITE)

        binding.btnMic.isEnabled = isLive
        binding.btnMic.text = if (micMuted) "已静音" else "麦克风"
        binding.btnMic.setCompoundDrawablesWithIntrinsicBounds(0, if (micMuted) R.drawable.ic_mic_off else R.drawable.ic_mic, 0, 0)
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

    private fun appendLog(dir: String, event: String, summary: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $dir $event: ${summary.take(180)}"
        Log.i("OmniLive", line)
        synchronized(debugLogs) {
            debugLogs.add(line)
            if (debugLogs.size > 240) debugLogs.removeAt(0)
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(uiTick)
        stageBoardDialog.destroy()
        stagePromptOverlay.dismiss()
        hangUp()
        super.onDestroy()
    }
}
