package com.omnilive.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.omnilive.app.audio.AudioEngineListener
import com.omnilive.app.audio.AudioPlayChunk
import com.omnilive.app.audio.NativeAudioEngine
import com.omnilive.app.core.CallPhase
import com.omnilive.app.core.DesignTokens
import com.omnilive.app.core.OmniCallUiState
import com.omnilive.app.core.OmniViewModel
import com.omnilive.app.core.UiEffect
import com.omnilive.app.databinding.ActivityMainBinding
import com.omnilive.app.media.CameraCaptureEngine
import com.omnilive.app.media.ScreenShareEngine
import com.omnilive.app.model.ConversationHistoryStore
import com.omnilive.app.model.ProviderCatalog
import com.omnilive.app.model.QuickPreset
import com.omnilive.app.model.SavedSession
import com.omnilive.app.model.UserMemoryStore
import com.omnilive.app.phone.OmniAccessibilityService
import com.omnilive.app.phone.PhoneActionRecord
import com.omnilive.app.phone.PhoneAgentController
import com.omnilive.app.phone.PhoneConfirmRequest
import com.omnilive.app.phone.PhoneControlUiBridge
import com.omnilive.app.providers.AgentPromptBuilder
import com.omnilive.app.providers.LiveAdapterListener
import com.omnilive.app.providers.LiveProviderAdapter
import com.omnilive.app.providers.LiveProviderFactory
import com.omnilive.app.providers.NegotiatedVideo
import com.omnilive.app.providers.SessionReadyInfo
import com.omnilive.app.service.LiveForegroundService
import com.omnilive.app.stage.StageBoardDialog
import com.omnilive.app.stage.StagePromptOverlay
import com.omnilive.app.stage.StagePromptRequest
import com.omnilive.app.ui.OmniSheets
import com.omnilive.app.ui.SetupWizardSheet
import com.omnilive.app.ui.TranscriptAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * OmniLive v3.1.0 MainActivity (Clean UDF / MVVM Architecture):
 * - Thin declarative view binder observing OmniViewModel.uiState & OmniViewModel.effects
 * - Hardware engines (NativeAudioEngine, CameraCaptureEngine, ScreenShareEngine, PhoneAgentController)
 *   feed events upward into SessionCoordinator; zero scattered UI boolean flags!
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: OmniViewModel by viewModels()

    private lateinit var audioEngine: NativeAudioEngine
    private lateinit var cameraEngine: CameraCaptureEngine
    private lateinit var screenEngine: ScreenShareEngine
    private lateinit var phoneController: PhoneAgentController
    private lateinit var stageBoardDialog: StageBoardDialog

    private val stagePromptOverlay = StagePromptOverlay()
    private val transcriptAdapter = TranscriptAdapter()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val appleSpringCurve = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private var orbAnimator: ValueAnimator? = null
    private var orbTargetPx: Int = -1
    private var agentPulseAnim: ObjectAnimator? = null
    private var lastLayoutTransitionKey: String = ""

    private var activeAdapter: LiveProviderAdapter? = null
    private var negotiatedVideo: NegotiatedVideo? = null
    private var requirePlaybackAck = false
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

    private val telemetryTick = object : Runnable {
        override fun run() {
            val inLv = audioEngine.inputLevel
            val outLv = audioEngine.outputLevel
            binding.voiceOrb.setLevels(inLv, outLv)
            val st = viewModel.uiState.value
            if (st.isLive && st.callStartMs > 0L) {
                if (!activityForeground) {
                    OmniAccessibilityService.instance?.updateHudAudioLevels(inLv, outLv)
                }
                binding.tvSubMeta.text = st.formatCallTelemetry(System.currentTimeMillis())
            }
            mainHandler.postDelayed(this, 60L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        initHardwareEngines()
        initViewListeners()
        observeUiState()
        renderPresets()
        mainHandler.post(telemetryTick)

        if (SetupWizardSheet.shouldAutoShow(this, viewModel.configStore)) {
            mainHandler.postDelayed({ openSetupWizard() }, 360L)
        } else {
            mainHandler.postDelayed({ handleExternalActionIntent(intent) }, 220L)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleExternalActionIntent(intent)
    }

    private fun handleExternalActionIntent(intent: Intent?) {
        val action = intent?.getStringExtra(EXTRA_AUTO_ACTION)?.trim().orEmpty()
        if (action.isEmpty()) return
        intent?.removeExtra(EXTRA_AUTO_ACTION)
        when (action) {
            ACTION_START_CALL -> if (viewModel.uiState.value.isIdle) requestMicAndCall()
            ACTION_START_VISION -> viewModel.coordinator.dispatchPreset(
                QuickPreset("entry_vision", "📷", "实时视觉", "快捷入口", "camera", "", true)
            )
            ACTION_CLEAR_BG -> viewModel.coordinator.dispatchPreset(
                QuickPreset(
                    "entry_clean",
                    "⚡",
                    "一键清后台",
                    "安全清理后台",
                    "prompt",
                    "帮我一键清理手机后台，保留 OmniLive 和我长期记忆里的白名单应用",
                    true
                )
            )
        }
    }

    @Volatile private var openComposerOnReady = false
    @Volatile private var pendingResumeSession: SavedSession? = null

    override fun onResume() {
        super.onResume()
        activityForeground = true
        OmniAccessibilityService.instance?.hideStatusPill()
        refreshPhoneReadyDot()
    }

    private fun refreshPhoneReadyDot() {
        val a11yOk = OmniAccessibilityService.isConnected()
        val enabled = viewModel.configStore.phoneControlEnabled
        val dotColor = when {
            !enabled -> DesignTokens.TEXT_DIM
            a11yOk -> DesignTokens.EMERALD
            else -> DesignTokens.GOLD_CHAMPAGNE
        }
        binding.phoneReadyDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
    }

    override fun onPause() {
        activityForeground = false
        val st = viewModel.uiState.value
        if (st.isLive && (screenEngine.isActive || viewModel.configStore.phoneControlEnabled)) {
            OmniAccessibilityService.instance?.showStatusPill(
                message = st.hudStatusLabel,
                micMuted = st.micMuted,
                statusDotColor = st.hudStatusDotHex,
                onToggleMic = { toggleMicFromOverlay() },
                onInterrupt = { runOnUiThread { manualInterrupt() } },
                onStartLasso = { runOnUiThread { startScreenLassoFlow() } },
                onEmergencyStop = { runOnUiThread { triggerEmergencyStop() } }
            )
        }
        super.onPause()
    }

    private fun observeUiState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect { renderState(it) } }
                launch { viewModel.effects.collect { handleEffect(it) } }
            }
        }
    }

    /**
     * Pure declarative UI renderer: maps immutable OmniCallUiState -> Activity views.
     */
    private fun renderState(st: OmniCallUiState) {
        // Header & Provider capsule (Minimalist 3-element bar)
        binding.tvProviderName.text = st.providerName
        binding.tvModelName.text = st.modelName
        binding.providerDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(st.providerAccentHex)
        }
        refreshPhoneReadyDot()

        // Minimal editorial status line (sub-meta ONLY shown during active call!)
        binding.tvStatus.text = st.statusText
        binding.tvStatus.setTextColor(if (st.isIdle) DesignTokens.TEXT_MUTED else DesignTokens.TEXT_PLATINUM)
        binding.liveMetaRow.visibility = if (st.isLive) View.VISIBLE else View.GONE
        binding.tvVisionLiveBadge.visibility = if (st.showVisionBadge) View.VISIBLE else View.GONE
        if (st.showVisionBadge) binding.tvVisionLiveBadge.text = st.visionStatsBadge

        // Camera preview & toolbar
        binding.cameraStage.visibility = if (st.isCameraActive) View.VISIBLE else View.GONE
        binding.cameraToolbar.visibility = if (st.isCameraActive) View.VISIBLE else View.GONE
        if (st.isCameraActive && st.visionStatsBadge.isNotBlank()) {
            binding.videoModeBadge.text = st.visionStatsBadge
        }
        binding.btnTorch.text = if (st.cameraTorchOn) "关补光" else "补光"
        binding.btnTorch.setTextColor(if (st.cameraTorchOn) DesignTokens.GOLD_CHAMPAGNE else DesignTokens.TEXT_PLATINUM)

        // Voice Orb & Ambient OLED Atmosphere + silky spring layout transitions
        val effectiveOrbState = if (st.isIdle) "idle" else st.orbState
        binding.ambientAurora.setAtmosphereState(effectiveOrbState, st.visionLiveStreaming)
        binding.voiceOrb.setVisionActive(st.visionLiveStreaming)
        binding.voiceOrb.setOrbState(effectiveOrbState, st.providerAccentHex)

        val transitionKey = "${st.isIdle}|${st.showTranscripts}|${st.textComposerVisible}|${st.showAgentLiveBar}|${st.isCameraActive}"
        if (lastLayoutTransitionKey.isNotEmpty() && lastLayoutTransitionKey != transitionKey) {
            TransitionManager.beginDelayedTransition(
                binding.mainContentRoot,
                AutoTransition().apply {
                    duration = 280L
                    interpolator = appleSpringCurve
                    excludeTarget(binding.voiceOrb, true)
                    excludeTarget(binding.rvTranscripts, true)
                }
            )
        }
        lastLayoutTransitionKey = transitionKey

        val targetTopMargin = DesignTokens.dp(this, if (st.isIdle && !st.showTranscripts) 42 else 4)
        resizeOrb(
            dp = if (st.isLive && st.textComposerVisible && !st.isCameraActive) 76 else st.orbSizeDp,
            topMarginPx = targetTopMargin
        )

        // Mutually exclusive Center Stage (Editorial Bento Launchpad vs Transcript Stream)
        binding.launchpadStage.visibility = if (st.showTranscripts) View.GONE else View.VISIBLE
        binding.transcriptStage.visibility = if (st.showTranscripts) View.VISIBLE else View.GONE
        binding.transcriptTopBar.visibility = if (st.showTranscriptTopBar) View.VISIBLE else View.GONE
        binding.agentLiveBar.visibility = if (st.showAgentLiveBar) View.VISIBLE else View.GONE
        if (st.showAgentLiveBar) {
            val dotColor = when (st.activeAgentStatus) {
                "running" -> DesignTokens.SAPPHIRE
                "done" -> DesignTokens.EMERALD
                "blocked", "denied" -> DesignTokens.GOLD_CHAMPAGNE
                else -> DesignTokens.CRIMSON
            }
            binding.agentLiveDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
            if (st.activeAgentRunning) {
                if (agentPulseAnim?.isRunning != true) {
                    agentPulseAnim = ObjectAnimator.ofPropertyValuesHolder(
                        binding.agentLiveDot,
                        PropertyValuesHolder.ofFloat(View.SCALE_X, 0.82f, 1.38f),
                        PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.82f, 1.38f),
                        PropertyValuesHolder.ofFloat(View.ALPHA, 0.45f, 1.0f)
                    ).apply {
                        duration = 680L
                        repeatCount = ValueAnimator.INFINITE
                        repeatMode = ValueAnimator.REVERSE
                        start()
                    }
                }
            } else {
                agentPulseAnim?.cancel()
                binding.agentLiveDot.scaleX = 1f
                binding.agentLiveDot.scaleY = 1f
                binding.agentLiveDot.alpha = 1f
            }
            val stepNum = st.activeAgentStepCount.coerceAtLeast(1).toString().padStart(2, '0')
            binding.tvAgentLiveStep.text = if (st.activeAgentRunning) "STEP $stepNum · RUN" else "STEP $stepNum"
            binding.tvAgentLiveStep.setTextColor(dotColor)
            binding.tvAgentLiveText.text = st.activeAgentSummary
        } else {
            agentPulseAnim?.cancel()
        }
        transcriptAdapter.submitList(st.transcripts)

        // Stage Board mini-bar & button highlight
        binding.tvStageBoardMiniBar.visibility = if (st.showStageBoardMiniBar) View.VISIBLE else View.GONE
        if (st.showStageBoardMiniBar) {
            binding.tvStageBoardMiniBar.text = "白板：${st.stageBoard.title}（轻点继续展开）"
        }
        binding.btnStageBoard.setBackgroundResource(
            if (st.stageBoard.hasContent() && st.stageBoard.isVisible) R.drawable.bg_vision_pill else R.drawable.bg_pill
        )

        // Banner (suppress redundant phone-action banner when Mission-Control agentLiveBar is already showing!)
        val bannerTxt = st.bannerText.orEmpty()
        val isDuplicateActionBanner = st.showAgentLiveBar &&
            (bannerTxt.startsWith("✓") || bannerTxt.startsWith("⚡") || bannerTxt.startsWith("🛡") || bannerTxt.startsWith("!"))
        binding.tvBanner.visibility = if (bannerTxt.isBlank() || isDuplicateActionBanner) View.GONE else View.VISIBLE
        if (bannerTxt.isNotBlank() && !isDuplicateActionBanner) binding.tvBanner.text = bannerTxt

        // Phone safety confirmation card
        val confirm = st.activeConfirm
        binding.confirmCard.visibility = if (confirm != null) View.VISIBLE else View.GONE
        if (confirm != null) {
            binding.tvConfirmSummary.text = confirm.summary
            binding.tvConfirmArgs.text = confirm.argsJson
        }

        // In-call action strip, live quick commands & text composer (keep transcripts spacious when typing!)
        binding.liveExtraStrip.visibility = if (st.isLive && !st.textComposerVisible) View.VISIBLE else View.GONE
        binding.textComposer.visibility = if (st.isLive && st.textComposerVisible) View.VISIBLE else View.GONE
        binding.liveQuickCommandsStrip.visibility = if (st.isLive && st.textComposerVisible) View.VISIBLE else View.GONE
        binding.btnAudioRoute.text = st.audioRouteLabel
        binding.btnAudioRoute.setTextColor(
            if (st.audioRouteIsBluetooth) DesignTokens.EMERALD else DesignTokens.TEXT_PLATINUM
        )
        binding.btnScreenShare.text = if (st.isScreenShareActive) "停止共享" else "共享屏幕"
        binding.btnScreenShare.setBackgroundResource(if (st.isScreenShareActive) R.drawable.bg_vision_pill else R.drawable.bg_pill)

        // State-Adaptive Bottom Dock: Serene 3-button Idle Bar vs Full 5-control Live Capsule
        binding.idleDock.visibility = if (st.isIdle) View.VISIBLE else View.GONE
        binding.liveDock.visibility = if (st.isIdle) View.GONE else View.VISIBLE

        binding.btnCall.setBackgroundResource(R.drawable.bg_call_end)
        binding.btnCall.setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_call_end, 0, 0)
        binding.btnCall.text = if (st.callPhase == CallPhase.CONNECTING) "取消" else "挂断"
        binding.btnCall.setTextColor(Color.WHITE)

        binding.btnMic.isEnabled = st.isLive
        binding.btnMic.text = if (st.micMuted) "已静音" else "麦克风"
        binding.btnMic.setCompoundDrawablesWithIntrinsicBounds(0, if (st.micMuted) R.drawable.ic_mic_off else R.drawable.ic_mic, 0, 0)
        binding.btnMic.setBackgroundResource(if (st.isLive && !st.micMuted) R.drawable.bg_ctrl_btn_active else R.drawable.bg_ctrl_btn)
        binding.btnMic.alpha = if (st.isLive) 1f else 0.4f

        binding.btnCamera.isEnabled = st.isLive
        binding.btnCamera.text = if (st.isCameraActive) "关镜头" else "实时视觉"
        binding.btnCamera.setBackgroundResource(if (st.isCameraActive) R.drawable.bg_ctrl_btn_active else R.drawable.bg_ctrl_btn)
        binding.btnCamera.alpha = if (st.isLive) 1f else 0.36f

        binding.btnInterrupt.isEnabled = st.isLive
        binding.btnInterrupt.alpha = if (st.isLive) 1f else 0.36f

        binding.btnKeyboard.isEnabled = st.isLive
        binding.btnKeyboard.setBackgroundResource(if (st.textComposerVisible && st.isLive) R.drawable.bg_ctrl_btn_active else R.drawable.bg_ctrl_btn)
        binding.btnKeyboard.alpha = if (st.isLive) 1f else 0.36f
    }

    private fun handleEffect(effect: UiEffect) {
        when (effect) {
            is UiEffect.Toast -> toast(effect.message)
            is UiEffect.ScrollTranscript -> {
                if (effect.position >= 0 && effect.position < transcriptAdapter.itemCount) {
                    binding.rvTranscripts.scrollToPosition(effect.position)
                }
            }
            is UiEffect.StageBoardRender -> stageBoardDialog.showOrUpdate(effect.state, append = effect.append)
            is UiEffect.StageBoardClose -> stageBoardDialog.close()
            is UiEffect.ShowStagePrompt -> stagePromptOverlay.showInApp(this, effect.request, effect.onSelected)
            is UiEffect.DismissStagePrompt -> stagePromptOverlay.dismiss()
            is UiEffect.RequestCallStart -> requestMicAndCall()
            is UiEffect.OpenPhoneControl -> openPhoneControlSheet()
            is UiEffect.SyncFloatingHud -> OmniAccessibilityService.instance?.updateStatusPillState(
                message = effect.label,
                micMuted = effect.micMuted,
                statusDotColor = effect.dotHex
            )
            is UiEffect.SendLiveText -> if (viewModel.uiState.value.isLive) activeAdapter?.sendText(effect.text)
            is UiEffect.TriggerEmergencyStop -> triggerEmergencyStop()
            is UiEffect.DispatchLivePreset -> executeLivePreset(effect.preset)
        }
    }

    private fun initHardwareEngines() {
        stageBoardDialog = StageBoardDialog(
            activity = this,
            onMinimized = { viewModel.coordinator.onStageBoardMinimized() },
            onClosed = { viewModel.coordinator.onStageBoardClosed() }
        )

        phoneController = PhoneAgentController(
            context = this,
            configStore = viewModel.configStore,
            uiBridge = object : PhoneControlUiBridge {
            override fun isActivityForeground(): Boolean = activityForeground
            override fun isMicMuted(): Boolean = viewModel.uiState.value.micMuted
            override fun onConfirmRequested(req: PhoneConfirmRequest) = viewModel.coordinator.showConfirmCard(req)
            override fun onActionLogged(record: PhoneActionRecord) {
                viewModel.appendLog("SYS", "phone.${record.toolName}", "${record.status}: ${record.summary}")
                viewModel.coordinator.onPhoneActionLogged(record)
            }
            override fun onEmergencyStopTriggered() = runOnUiThread { triggerEmergencyStop() }
            override fun onToggleMicFromOverlay(): Boolean = toggleMicFromOverlay()
            override fun onInterruptFromOverlay() = runOnUiThread { manualInterrupt() }
            override fun onStartLassoFromOverlay() = runOnUiThread { startScreenLassoFlow() }
            override fun onStageBoardShow(title: String, markdown: String, mode: String) =
                viewModel.coordinator.onStageBoardShow(title, markdown, mode)
            override fun onStageBoardUpdate(title: String?, markdown: String, append: Boolean) =
                viewModel.coordinator.onStageBoardUpdate(title, markdown, append)
            override fun onStageBoardClose() = viewModel.coordinator.requestStageBoardClose()
            override fun onStagePromptRequested(req: StagePromptRequest, onSelected: (String?) -> Unit) =
                viewModel.coordinator.onStagePromptRequested(req, onSelected)
            },
            memoryStore = viewModel.memoryStore
        )

        audioEngine = NativeAudioEngine(this, object : AudioEngineListener {
            override fun onMicPcm16(pcm640: ByteArray, captureSamples: Long) {
                if (viewModel.uiState.value.isLive) activeAdapter?.sendAudioPcm16(pcm640)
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
                viewModel.appendLog("SYS", "audio.route", "$label (bt=$isBluetooth)")
                viewModel.coordinator.setAudioRoute(label, isBluetooth)
            }
        })

        cameraEngine = CameraCaptureEngine(
            context = this,
            textureView = binding.cameraPreview,
            getCaptureSamples = { audioEngine.getCaptureSamples() },
            onEncodedFrame = { samples, key, encoded ->
                if (viewModel.uiState.value.isLive) activeAdapter?.sendVideoEncoded("camera", samples, key, encoded)
            },
            onJpegFrame = { jpegBytes ->
                if (viewModel.uiState.value.isLive) activeAdapter?.sendVideoJpeg(jpegBytes)
            },
            onStatsChanged = { label, fps ->
                val fpsText = if (fps > 0) " · ${fps}fps" else ""
                viewModel.coordinator.updateVisionBadge("● $label$fpsText")
            }
        )

        screenEngine = ScreenShareEngine(
            context = this,
            getCaptureSamples = { audioEngine.getCaptureSamples() },
            onEncodedFrame = { samples, key, encoded ->
                if (viewModel.uiState.value.isLive) activeAdapter?.sendVideoEncoded("screen", samples, key, encoded)
            },
            onJpegFrame = { jpeg ->
                if (viewModel.uiState.value.isLive) activeAdapter?.sendVideoJpeg(jpeg)
            },
            onStopped = {
                activeAdapter?.setVideoState("screen", false)
                viewModel.coordinator.setScreenShareState(active = false)
                runOnUiThread { toast("屏幕共享已结束") }
            },
            onStatsChanged = { label, fps ->
                val fpsText = if (fps > 0) " · ${fps}fps" else ""
                viewModel.coordinator.updateVisionBadge("● $label$fpsText")
            }
        )
    }

    private fun initViewListeners() {
        binding.rvTranscripts.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvTranscripts.itemAnimator = null
        binding.rvTranscripts.adapter = transcriptAdapter

        binding.btnIdleCall.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            if (viewModel.uiState.value.isIdle) requestMicAndCall()
        }
        binding.btnIdleHistory.setOnClickListener {
            OmniSheets.showHistorySheet(
                activity = this,
                historyStore = viewModel.historyStore,
                onReplaySession = { session -> viewModel.coordinator.replaySession(session) },
                onResumeSession = { session -> resumeSession(session) }
            )
        }
        binding.btnIdleKeyboard.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            openComposerOnReady = true
            if (viewModel.uiState.value.isIdle) requestMicAndCall()
        }
        binding.btnCall.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            if (viewModel.uiState.value.isIdle) requestMicAndCall() else hangUp()
        }
        binding.voiceOrb.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val st = viewModel.uiState.value
            when {
                st.isIdle -> requestMicAndCall()
                st.isLive && st.orbState == "speaking" -> manualInterrupt()
            }
        }
        binding.btnAllPresets.setOnClickListener {
            OmniSheets.showAllPresetsSheet(
                activity = this,
                presetStore = viewModel.presetStore,
                onLaunch = { p -> viewModel.coordinator.dispatchPreset(p) },
                onChanged = { renderPresets() }
            )
        }
        binding.btnBackToLaunchpad.setOnClickListener { viewModel.coordinator.returnToLaunchpad() }
        binding.btnCopyTranscript.setOnClickListener {
            val msgs = viewModel.coordinator.exportSavedMessages()
            if (msgs.isEmpty()) return@setOnClickListener
            val st = viewModel.uiState.value
            val md = ConversationHistoryStore.exportAsMarkdown(
                SavedSession("tmp", st.providerId, st.providerName, st.modelName, System.currentTimeMillis(), 0, st.lastAudioUsageSec, st.lastVideoUsageSec, msgs)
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
            viewModel.coordinator.setCameraTorch(cameraEngine.toggleTorch())
        }
        binding.btnFlipCamera.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            cameraEngine.switchLens()
            viewModel.coordinator.setCameraTorch(false)
        }
        binding.btnSnapshot.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            sendCameraSnapshot()
        }
        binding.btnAudioRoute.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (viewModel.uiState.value.isLive) toast("音频输出已切换：${audioEngine.cycleRoute()}")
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
        binding.tvStageBoardMiniBar.setOnClickListener { stageBoardDialog.reopenIfHasContent() }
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
            val pid = viewModel.configStore.activeProviderId
            val spec = ProviderCatalog.byId(pid)
            val cfg = viewModel.configStore.getSettings(pid)
            val voices = if (pid == "moss_live") viewModel.mossVoices.value else spec.defaultVoices
            OmniSheets.showVoiceQuickPicker(this, pid, cfg.voiceId, voices) { picked ->
                viewModel.configStore.saveSettings(cfg.copy(voiceId = picked.id))
                if (viewModel.uiState.value.isLive && pid == "moss_live") {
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
            if (viewModel.coordinator.toggleTextComposer()) binding.etTextInput.requestFocus()
        }
        binding.btnSendText.setOnClickListener { submitTextInput() }
        binding.etTextInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTextInput(); true
            } else false
        }

        binding.btnProviderPicker.setOnClickListener {
            OmniSheets.showProviderPicker(this, viewModel.configStore, viewModel.uiState.value.callPhase.wireValue) { pid, configured ->
                viewModel.syncProviderFromStore()
                if (!configured) openSettings(pid) else toast("已切换到 ${ProviderCatalog.byId(pid).name}")
            }
        }
        binding.btnSettings.setOnClickListener { openSettings(viewModel.configStore.activeProviderId) }
        binding.btnPhoneControl.setOnClickListener { openPhoneControlSheet() }
        binding.btnConfirmApprove.setOnClickListener { replyConfirm(true) }
        binding.btnConfirmDeny.setOnClickListener { replyConfirm(false) }

        binding.agentLiveBar.background = DesignTokens.glassCard(
            ctx = this,
            radiusDp = 14f,
            strokeColor = DesignTokens.BORDER_ACTIVE_CYAN,
            topColor = 0xEE0F1A30.toInt(),
            bottomColor = 0xF5080D18.toInt()
        )
        binding.btnAgentLiveStop.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.REJECT)
            triggerEmergencyStop()
        }
        initLiveQuickCommandChips()
    }

    private fun initLiveQuickCommandChips() {
        val box = binding.liveQuickCommandsContainer
        box.removeAllViews()
        val commands = listOf(
            "一键清后台" to "帮我一键清理手机后台，保留 OmniLive",
            "杀计算器后台" to "帮我把计算器后台杀掉",
            "查已装应用" to "列出我手机上已安装的常用应用",
            "分析当前屏幕" to "帮我截屏看看当前手机画面并告诉我重点内容",
            "白板讲公式" to "请调用 stage_show_board 用 LaTeX 公式和 Mermaid 流程图讲一下欧拉公式",
            "设置搜蓝牙" to "打开手机设置，在搜索框输入蓝牙并搜索"
        )
        val padH = DesignTokens.dp(this, 11)
        val padV = DesignTokens.dp(this, 5)
        val gap = DesignTokens.dp(this, 6)
        for ((idx, pair) in commands.withIndex()) {
            val (label, prompt) = pair
            val chip = TextView(this).apply {
                text = label
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (idx == 0) DesignTokens.EMERALD else if (idx == 1) DesignTokens.GOLD_CHAMPAGNE else DesignTokens.TEXT_SILVER)
                setPadding(padH, padV, padH, padV)
                background = DesignTokens.glassPill(
                    ctx = this@MainActivity,
                    fillColor = 0xE6101829.toInt(),
                    strokeColor = if (idx == 0) DesignTokens.BORDER_ACTIVE_EMERALD else if (idx == 1) DesignTokens.BORDER_GOLD else DesignTokens.BORDER_HAIRLINE
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) marginStart = gap }
                setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (viewModel.uiState.value.isLive) {
                        activeAdapter?.sendText(prompt)
                        toast("已发指令：$label")
                    }
                }
            }
            box.addView(chip)
        }
    }

    /**
     * Renders the serene Minimalist 2x2 Glass Launchpad (Top 4 cards only, zero English tag noise!).
     */
    private fun renderPresets() {
        val container = binding.presetGridContainer
        container.removeAllViews()
        val presets = viewModel.presetStore.listPresets().take(4)
        val pad = DesignTokens.dp(this, 13)
        val gap = DesignTokens.dp(this, 5)

        var i = 0
        while (i < presets.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { if (i == 0) bottomMargin = DesignTokens.dp(this@MainActivity, 10) }
            }
            for (col in 0 until 2) {
                val p = presets.getOrNull(i + col)
                if (p == null) {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = gap }
                    })
                    continue
                }
                val visual = DesignTokens.presetVisualSpec(p)
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = DesignTokens.glassCard(
                        ctx = this@MainActivity,
                        radiusDp = 18f,
                        strokeColor = DesignTokens.BORDER_HAIRLINE,
                        topColor = 0xE611192B.toInt(),
                        bottomColor = 0xF0080C17.toInt()
                    )
                    setPadding(pad, pad, pad, pad)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (col == 0) marginEnd = gap else marginStart = gap
                    }
                }

                card.addView(
                    DesignTokens.iconSquircle(
                        ctx = this,
                        iconRes = visual.iconRes,
                        tintColor = visual.tintColor,
                        fillColor = visual.badgeFillColor,
                        sizeDp = 30,
                        iconSizeDp = 16
                    )
                )

                card.addView(TextView(this).apply {
                    text = p.title
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(DesignTokens.TEXT_PLATINUM)
                    setPadding(0, DesignTokens.dp(this@MainActivity, 10), 0, 0)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                card.addView(TextView(this).apply {
                    text = p.subtitle.ifBlank { p.promptText.take(18) }
                    textSize = 11f
                    setTextColor(DesignTokens.TEXT_MUTED)
                    setPadding(0, DesignTokens.dp(this@MainActivity, 3), 0, 0)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                card.setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    viewModel.coordinator.dispatchPreset(p)
                }
                card.setOnLongClickListener {
                    OmniSheets.showPresetEditor(this, viewModel.presetStore, p) { renderPresets() }
                    true
                }
                row.addView(card)
            }
            container.addView(row)
            i += 2
        }
    }

    private fun executeLivePreset(preset: QuickPreset) {
        when (preset.actionType) {
            "camera" -> if (!cameraEngine.isActive) toggleCamera()
            "screen" -> if (!screenEngine.isActive) toggleScreenShare()
            "lasso" -> startScreenLassoFlow()
            else -> if (preset.promptText.isNotBlank()) {
                mainHandler.postDelayed({
                    if (viewModel.uiState.value.isLive) {
                        activeAdapter?.sendText(preset.promptText)
                        toast("已派发：${preset.title}")
                    }
                }, 420L)
            }
        }
    }

    private fun openSettings(providerId: String) {
        OmniSheets.showSettings(
            activity = this,
            providerId = providerId,
            configStore = viewModel.configStore,
            mossVoices = viewModel.mossVoices.value,
            onVoicesSynced = { viewModel.updateMossVoices(it) },
            onSaved = { updated, voiceChanged ->
                viewModel.syncProviderFromStore()
                if (viewModel.uiState.value.isLive && providerId == "moss_live" && voiceChanged) {
                    activeAdapter?.changeVoice(updated.voiceId)
                }
                if (providerId == "moss_live") viewModel.refreshMossVoices(silent = true)
                toast("引擎配置已保存")
            },
            onOpenSetupWizard = { openSetupWizard() },
            onOpenHistory = {
                OmniSheets.showHistorySheet(
                    activity = this,
                    historyStore = viewModel.historyStore,
                    onReplaySession = { session -> viewModel.coordinator.replaySession(session) },
                    onResumeSession = { session -> resumeSession(session) }
                )
            },
            onOpenMemory = { openMemorySheet() },
            onOpenLogs = { OmniSheets.showDebugLogs(this, viewModel.debugLogs) }
        )
    }

    private fun openMemorySheet() {
        OmniSheets.showMemorySheet(this, viewModel.memoryStore) {
            AgentPromptBuilder.activeMemoryDigest = viewModel.memoryStore.buildPromptDigest()
        }
    }

    private fun resumeSession(session: SavedSession) {
        if (!viewModel.uiState.value.isIdle) {
            toast("请先挂断当前通话再延续历史会话")
            return
        }
        pendingResumeSession = session
        requestMicAndCall()
    }

    private fun openPhoneControlSheet() {
        OmniSheets.showPhoneControlSheet(
            activity = this,
            configStore = viewModel.configStore,
            phoneController = phoneController,
            onStateChanged = { viewModel.syncProviderFromStore() },
            onOpenSetupWizard = { openSetupWizard() }
        )
    }

    private fun openSetupWizard() {
        SetupWizardSheet.show(
            activity = this,
            configStore = viewModel.configStore,
            phoneController = phoneController,
            onOpenSettings = { openSettings(viewModel.configStore.activeProviderId) },
            onRequestMic = { requestMicAndCall() },
            onVoicesSynced = { viewModel.updateMossVoices(it) }
        )
    }

    private fun requestMicAndCall() {
        val cfg = viewModel.configStore.getSettings(viewModel.configStore.activeProviderId)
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
        val cfg = viewModel.configStore.getSettings(viewModel.configStore.activeProviderId)
        val spec = ProviderCatalog.byId(cfg.providerId)
        val resuming = pendingResumeSession
        pendingResumeSession = null
        AgentPromptBuilder.activeMemoryDigest = viewModel.memoryStore.buildPromptDigest()
        AgentPromptBuilder.activeContinuationDigest = resuming?.let { UserMemoryStore.buildContinuationDigest(it) }.orEmpty()
        negotiatedVideo = null
        requirePlaybackAck = false
        phoneController.resetLoopGuard()
        viewModel.coordinator.beginConnecting(
            providerId = cfg.providerId,
            model = cfg.model,
            phoneControlEnabled = viewModel.configStore.phoneControlEnabled,
            seedSession = resuming
        )
        LiveForegroundService.start(this, withScreen = false, status = "${spec.name} 实时通话中")

        val adapter = LiveProviderFactory.create(
            settings = cfg,
            phoneControlEnabled = viewModel.configStore.phoneControlEnabled,
            listener = object : LiveAdapterListener {
                override fun onSessionReady(info: SessionReadyInfo) {
                    negotiatedVideo = info.negotiatedVideo
                    requirePlaybackAck = info.requirePlaybackAck
                    val isFreshStart = viewModel.coordinator.onSessionReady()
                    if (isFreshStart) {
                        runOnUiThread {
                            runCatching { audioEngine.start(info.outputSampleRate) }
                                .onFailure {
                                    toast("启动音频失败: ${it.message}")
                                    hangUp()
                                }
                            if (openComposerOnReady) {
                                openComposerOnReady = false
                                if (viewModel.coordinator.toggleTextComposer()) binding.etTextInput.requestFocus()
                            }
                        }
                    }
                }

                override fun onStatusChanged(state: String, detail: String) {
                    if (state == "closed" && !viewModel.uiState.value.isIdle) {
                        runOnUiThread { cleanupCallLocally(detail) }
                    } else {
                        viewModel.coordinator.onAdapterStatusChanged(state, detail)
                    }
                }

                override fun onTranscript(role: String, text: String, mode: String, final: Boolean, key: String) {
                    if (final && text.isNotBlank()) Log.i("OmniLive", "TRANSCRIPT [$role]: $text")
                    if (role == "user" && final && text.isNotBlank()) {
                        if (!phoneController.isActivelyControllingPhone()) {
                            phoneController.resetLoopGuard()
                        }
                        viewModel.coordinator.routeVoiceSafetyLoop(
                            userText = text,
                            hasPendingConfirm = phoneController.hasPendingConfirmation(),
                            tryResolveConfirm = { phoneController.tryResolveConfirmationByVoice(it) },
                            hasPendingPrompt = phoneController.hasPendingStagePrompt(),
                            tryResolvePrompt = { phoneController.tryResolveStagePromptByVoice(it) },
                            isControllingPhone = phoneController.isActivelyControllingPhone()
                        )
                    }
                    viewModel.coordinator.onTranscript(role, text, mode, final, key)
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
                    viewModel.coordinator.onUsageReceipt(audioMs, videoMs)
                }
                override fun onDebugLog(dir: String, event: String, summary: String) {
                    viewModel.appendLog(dir, event, summary)
                }
                override fun onError(code: String, message: String) {
                    viewModel.appendLog("ERR", code, message)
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
        if (viewModel.uiState.value.isIdle) return
        viewModel.coordinator.beginClosing()
        cameraEngine.stop()
        screenEngine.stop()
        audioEngine.stop()

        val adapter = activeAdapter
        activeAdapter = null
        adapter?.close()

        mainHandler.postDelayed({
            if (viewModel.uiState.value.callPhase == CallPhase.CLOSING) cleanupCallLocally("通话已结束")
        }, 4200L)
    }

    private fun cleanupCallLocally(label: String) {
        cameraEngine.stop()
        screenEngine.stop()
        audioEngine.stop()
        stagePromptOverlay.dismiss()
        stageBoardDialog.close()
        OmniAccessibilityService.instance?.hideStatusPill()
        OmniAccessibilityService.instance?.hideFloatingConfirm()
        OmniAccessibilityService.instance?.hideFloatingStagePrompt()
        OmniAccessibilityService.instance?.clearScreenAnnotations()
        LiveForegroundService.stop(this)
        viewModel.coordinator.finishLocally(label)
    }

    private fun toggleMicFromOverlay(): Boolean {
        val st = viewModel.uiState.value
        if (!st.isLive) return st.micMuted
        val nextMuted = !st.micMuted
        audioEngine.setMuted(nextMuted)
        activeAdapter?.setMicState(!nextMuted)
        viewModel.coordinator.setMicMuted(nextMuted)
        return nextMuted
    }

    private fun toggleMic() {
        val st = viewModel.uiState.value
        if (!st.isLive) return
        val nextMuted = !st.micMuted
        audioEngine.setMuted(nextMuted)
        activeAdapter?.setMicState(!nextMuted)
        viewModel.coordinator.setMicMuted(nextMuted)
        toast(if (nextMuted) "麦克风已静音" else "麦克风已开启")
    }

    private fun toggleCamera() {
        if (!viewModel.uiState.value.isLive) return
        if (cameraEngine.isActive) {
            cameraEngine.stop()
            activeAdapter?.setVideoState("camera", false)
            viewModel.coordinator.setCameraState(active = false, liveStreaming = false)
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
            viewModel.coordinator.setScreenShareState(active = false)
        }
        val neg = negotiatedVideo
        val useStream = neg?.mode == "stream" && !neg.codec.isNullOrBlank()
        val useJpeg = neg?.mode == "jpeg"
        binding.cameraStage.visibility = View.VISIBLE

        val modeDesc = cameraEngine.start(
            videoCodec = if (useStream) neg?.codec else null,
            maxLongSide = neg?.maxLongSide ?: 640,
            bitrateKbps = neg?.bitrateKbps ?: 600,
            fps = neg?.fps ?: 8,
            enableContinuousJpeg = useJpeg
        )
        val liveVision = cameraEngine.isStreamingVideo || useJpeg
        if (cameraEngine.isStreamingVideo) activeAdapter?.setVideoState("camera", true)
        viewModel.coordinator.setCameraState(active = true, liveStreaming = liveVision, statsBadge = "● $modeDesc", torchOn = false)
        if (cameraEngine.isStreamingVideo) toast("已开启实时摄像头视觉理解，直接对准画面提问即可")
    }

    private fun sendCameraSnapshot() {
        if (!cameraEngine.isActive || !viewModel.uiState.value.isLive) return
        val dataUrl = cameraEngine.captureSnapshotDataUrl() ?: return toast("摄像头画面尚未就绪")
        activeAdapter?.sendImageSnapshot(dataUrl, "请看我刚拍的高清特写画面，简短告诉我你看到了什么。")
        toast("已发送高清特写给 AI")
    }

    private fun openGalleryPicker() {
        if (!viewModel.uiState.value.isLive) return toast("请先发起通话后再发相册图片")
        photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun sendGalleryImage(uri: Uri) {
        if (!viewModel.uiState.value.isLive) return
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
        if (!viewModel.uiState.value.isLive) return
        if (screenEngine.isActive) {
            screenEngine.stop()
            activeAdapter?.setVideoState("screen", false)
            LiveForegroundService.start(this, withScreen = false)
            viewModel.coordinator.setScreenShareState(active = false)
            toast("已停止共享屏幕")
            return
        }
        if (cameraEngine.isActive) {
            cameraEngine.stop()
            activeAdapter?.setVideoState("camera", false)
            viewModel.coordinator.setCameraState(active = false, liveStreaming = false)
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
            viewModel.coordinator.setScreenShareState(active = true, statsBadge = "● $desc")
            viewModel.coordinator.showBanner("$desc · 横竖屏自动平滑适配")
        }.onFailure {
            toast("启动屏幕共享失败: ${it.message}")
            LiveForegroundService.start(this, withScreen = false)
        }
    }

    private fun startScreenLassoFlow() {
        if (!viewModel.uiState.value.isLive) {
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
                        activeAdapter?.sendImageSnapshot(dataUrl, bounds.buildPromptInstruction())
                        viewModel.coordinator.onTranscript(
                            role = "user",
                            text = "[圈画屏幕提问 · 区域 (${(bounds.cx * 100).toInt()}%, ${(bounds.cy * 100).toInt()}%)]",
                            mode = "replace",
                            isFinal = true,
                            key = "u:lasso:${System.currentTimeMillis()}"
                        )
                        runOnUiThread { toast("已将圈选区域发给 AI，直接开口提问即可") }
                    },
                    onCancel = {}
                )
            }
        }
    }

    private fun manualInterrupt() {
        if (!viewModel.uiState.value.isLive) return
        audioEngine.stopPlayback(null, null, "user_button", requirePlaybackAck)
        activeAdapter?.cancelResponse()
        viewModel.coordinator.onAdapterStatusChanged("listening", "已手动打断，请继续说...")
    }

    private fun triggerEmergencyStop() {
        viewModel.coordinator.hideConfirmCard()
        stagePromptOverlay.dismiss()
        OmniAccessibilityService.instance?.hideStatusPill()
        OmniAccessibilityService.instance?.hideFloatingConfirm()
        OmniAccessibilityService.instance?.hideFloatingStagePrompt()
        OmniAccessibilityService.instance?.clearScreenAnnotations()
        phoneController.emergencyStop()
        audioEngine.stopPlayback(null, null, "emergency_stop", requirePlaybackAck)
        activeAdapter?.cancelResponse()
        viewModel.syncProviderFromStore()
        toast("已急停：AI 操控手机已暂停")
    }

    private fun submitTextInput() {
        val txt = binding.etTextInput.text.toString().trim()
        if (txt.isEmpty() || !viewModel.uiState.value.isLive) return
        binding.etTextInput.setText("")
        activeAdapter?.sendText(txt)
    }

    private fun replyConfirm(approved: Boolean) {
        val req = viewModel.uiState.value.activeConfirm ?: return
        viewModel.coordinator.hideConfirmCard()
        phoneController.resolveConfirmation(req.requestId, approved)
        toast(if (approved) "已允许执行" else "已拒绝本次操作")
    }

    private fun resizeOrb(dp: Int, topMarginPx: Int) {
        val targetPx = DesignTokens.dp(this, dp)
        val lp = binding.voiceOrb.layoutParams as? LinearLayout.LayoutParams ?: return
        if (orbTargetPx == targetPx && lp.topMargin == topMarginPx) return
        val startSize = if (lp.width > 0) lp.width else targetPx
        val startTop = lp.topMargin
        orbTargetPx = targetPx
        orbAnimator?.cancel()
        if (startSize == targetPx && startTop == topMarginPx) return
        orbAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380L
            interpolator = appleSpringCurve
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                val curSize = (startSize + (targetPx - startSize) * f).toInt()
                val curTop = (startTop + (topMarginPx - startTop) * f).toInt()
                val curLp = binding.voiceOrb.layoutParams as? LinearLayout.LayoutParams ?: return@addUpdateListener
                curLp.width = curSize
                curLp.height = curSize
                curLp.topMargin = curTop
                binding.voiceOrb.layoutParams = curLp
            }
            start()
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        orbAnimator?.cancel()
        agentPulseAnim?.cancel()
        mainHandler.removeCallbacks(telemetryTick)
        stageBoardDialog.destroy()
        stagePromptOverlay.dismiss()
        hangUp()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_AUTO_ACTION = "com.omnilive.app.EXTRA_AUTO_ACTION"
        const val ACTION_START_CALL = "start_call"
        const val ACTION_CLEAR_BG = "clear_background"
        const val ACTION_START_VISION = "start_vision"
    }
}
